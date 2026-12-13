"""The ``cockpit`` platform adapter: Cockpit Radio's door into Hermes Agent.

One adapter, run by the default profile's gateway, serves every bot profile the gateway serves.
Each inbound message names its bot and uses the bot's id as its chat id. Hermes Agent's own
``gateway.profile_routes`` (one route per bot: platform ``cockpit``, ``chat_id`` = bot id,
``profile`` = bot id; written by plugin/sync-routes.sh) send that chat to the bot's profile. The
gateway's session authority accepts a profile only from such a route, so the adapter never stamps
one itself: it checks that the route exists and refuses the message (503 ``bot_not_routed``)
when it does not. The default profile (bot ``hermes``) needs no route. Replies come back through
the ordinary adapter calls (``send``, ``edit_message``, the processing hooks) and are published
as contract events on the bot's stream.

No Hermes Agent core file is changed. Imports from Hermes Agent are limited to the platform
adapter surface (``gateway.platforms.base``, ``gateway.platforms.event``, ``gateway.config``)
plus ``hermes_cli.profiles.profiles_to_serve`` for the bot list (see the shortcut note there).
"""

from __future__ import annotations

import asyncio
import logging
import uuid
from pathlib import Path
from typing import Any, Optional

from aiohttp import web

from gateway.config import Platform, PlatformConfig
from gateway.platforms.base import BasePlatformAdapter, SendResult
from gateway.platforms.event import MessageEvent, MessageType, ProcessingOutcome

from . import contract, voices
from .history import MessageLog
from .hub import EventHub
from .keys import DeviceKeyStore
from .ntfy import NtfyPublisher, NtfyToken, PushNotifier
from .push import PushRegistry
from .server import BotNotRouted, NotAccepted, UnknownBot, create_app

logger = logging.getLogger(__name__)

PLATFORM_NAME = "cockpit"
# Radio gives a bot the tools its Telegram chat has (T-236): same bot, same memory, same tools.
MIRRORED_PLATFORM = "telegram"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 8643
DEFAULT_BOT = "otto"
# Radio has one user. The device key is the real gate; this id is what the gateway's own
# allowlist sees, and the adapter adds it to ``extra.allow_from`` itself.
RADIO_USER_ID = "burooj"
RADIO_USER_NAME = "Burooj"

PLATFORM_HINT = (
    "Burooj is writing to you from Cockpit Radio, his Android app. "
    "Replies render as Markdown."
)


def _default_device_store() -> Path:
    try:
        from plugins.plugin_storage import plugin_data_dir
        return plugin_data_dir(PLATFORM_NAME) / "devices.json"
    except Exception:
        from hermes_constants import get_hermes_home
        return Path(get_hermes_home()) / "plugin-data" / PLATFORM_NAME / "devices.json"


def _default_history_store() -> Path:
    return _default_device_store().with_name("history.db")


def mirrored_toolsets(profile: Optional[str]) -> Optional[list[str]]:
    """The toolsets ``profile`` has on its Telegram platform, as Hermes Agent resolves them, or None
    when the profile gives the ``cockpit`` platform a ``platform_toolsets`` row of its own.

    Hermes Agent grants tools per platform. A plugin platform nobody configured falls back to the
    composite ``hermes-cockpit``, and that composite is only visible from the scope that loaded the
    plugin (the default profile): from a named bot's scope it resolves to nothing, so the bot kept
    only its MCP servers and the plugin's own tools (no terminal, files, web, memory...).
    Resolving the Telegram selection and handing back the names it expands to gives the same tools
    on both, follows each profile's config on every turn, and covers a profile made tomorrow.
    A profile that wants Radio to differ adds ``platform_toolsets.cockpit`` and this steps aside.
    """
    # shortcut: tools.toolsets._get_platform_tools and hermes_cli.config_effective are not on Hermes
    # Agent's published plugin API list. It is the resolver the gateway itself calls for each turn
    # (gateway/run_turn.py), so parity here is parity there. Move to a ctx method when Hermes Agent
    # publishes one.
    from hermes_cli.config_effective import load_user_config_effective
    from hermes_cli.profiles import get_profile_dir
    from tools.toolsets import _get_platform_tools

    home = get_profile_dir(profile or "default")
    config = load_user_config_effective(Path(home) / "config.yaml")
    rows = config.get("platform_toolsets")
    if isinstance(rows, dict) and PLATFORM_NAME in rows:
        return None
    return sorted(_get_platform_tools(config, MIRRORED_PLATFORM))


def _bot_id_for_profile(profile: str) -> str:
    return contract.DEFAULT_PROFILE_BOT_ID if profile == "default" else profile


def _read_profile_meta(home: Path) -> dict[str, Any]:
    try:
        import yaml
        raw = yaml.safe_load((Path(home) / "profile.yaml").read_text("utf-8")) or {}
        return raw if isinstance(raw, dict) else {}
    except FileNotFoundError:
        return {}
    except Exception:
        logger.debug("cockpit: unreadable profile.yaml under %s", home, exc_info=True)
        return {}


FACE_FILE = Path("assets") / "avatar.png"


def bot_from_profile(profile: str, home: Path, default_bot: str,
                     configured_voices: Optional[dict[str, dict[str, str]]] = None) -> dict[str, Any]:
    meta = _read_profile_meta(home)
    bot_id = _bot_id_for_profile(profile)
    ui = ((meta.get("ui_meta") or {}).get("hermes-bots") or {}) if isinstance(meta.get("ui_meta"), dict) else {}
    name = str(meta.get("display_name") or "").strip() or bot_id.replace("-", " ").title()
    return contract.bot(
        bot_id,
        name,
        description=(str(meta["description"]).strip() or None) if meta.get("description") else None,
        color=str(ui["color"]) if isinstance(ui, dict) and ui.get("color") else None,
        face_url=f"{contract.BASE_PATH}/bots/{bot_id}/face" if (Path(home) / FACE_FILE).is_file() else None,
        is_default=bot_id == default_bot,
        voice=voices.voice_for(bot_id, configured_voices),
    )


class CockpitAdapter(BasePlatformAdapter):
    supports_code_blocks = True

    def __init__(self, config: PlatformConfig):
        super().__init__(config, Platform(PLATFORM_NAME))
        if config.extra is None:
            config.extra = {}
        extra = config.extra
        self._host = str(extra.get("host") or DEFAULT_HOST)
        self._port = int(extra.get("port") or DEFAULT_PORT)
        self._default_bot = str(extra.get("default_bot") or DEFAULT_BOT)
        configured = voices.parse_config(extra.get("voices"))
        for problem in configured.problems:
            logger.warning("cockpit: ignoring a voice in the plugin's configuration: %s", problem)
        self._voices = configured.voices
        allow = list(extra.get("allow_from") or [])
        if RADIO_USER_ID not in allow:
            allow.append(RADIO_USER_ID)
        extra["allow_from"] = allow
        # The log behind history pages and idempotent sends lives beside the device keys.
        history_path = Path(extra["history_store"]) if extra.get("history_store") else _default_history_store()
        self.hub = EventHub(log=MessageLog(history_path))
        self.keys = DeviceKeyStore(Path(extra["device_store"]) if extra.get("device_store") else _default_device_store())
        # Pushes through ntfy (T-221): off unless the platform's config names the ntfy server.
        self._ntfy_base_url = str(extra["ntfy_base_url"]).rstrip("/") if extra.get("ntfy_base_url") else None
        self.push = PushRegistry(_default_device_store().with_name("push.json") if not extra.get("device_store")
                                 else Path(extra["device_store"]).with_name("push.json"))
        self.notifier: Optional[PushNotifier] = None
        if self._ntfy_base_url:
            token = NtfyToken(secret_id=extra.get("ntfy_token_secret_id"))
            self.notifier = PushNotifier(
                self.push, NtfyPublisher(self._ntfy_base_url, token),
                is_active=self.keys.key_active)
            self.hub.add_listener(self.notifier.on_event)
        self._web_runner: Optional[web.AppRunner] = None
        # Per bot: the messages of the current turn that may still be edited, by id -> text.
        self._open_messages: dict[str, dict[str, str]] = {}
        self._turn_ids: dict[str, str] = {}
        self._working: set[str] = set()

    # Lifecycle -------------------------------------------------------------------------------

    async def connect(self, *, is_reconnect: bool = False) -> bool:
        app = create_app(self, self.keys, self.hub, push=self.push if self._ntfy_base_url else None,
                         ntfy_base_url=self._ntfy_base_url)
        self._web_runner = web.AppRunner(app, access_log=None)
        await self._web_runner.setup()
        try:
            site = web.TCPSite(self._web_runner, self._host, self._port)
            await site.start()
        except OSError as exc:
            logger.error("cockpit: cannot listen on %s:%s: %s", self._host, self._port, exc)
            await self._web_runner.cleanup()
            self._web_runner = None
            return False
        logger.info("cockpit: contract %s listening on %s:%s", contract.CONTRACT_VERSION, self._host, self._port)
        self._mark_connected()
        return True

    async def disconnect(self) -> None:
        # Stop serving first, so no request is mid-way when the log closes (it finishes its queued writes).
        if self._web_runner is not None:
            await self._web_runner.cleanup()
            self._web_runner = None
        if self.notifier is not None:
            await self.notifier.close()
        await asyncio.to_thread(self.hub.log.close)
        self._mark_disconnected()

    # Tools -----------------------------------------------------------------------------------

    def toolsets_for_source(self, source) -> Optional[list[str]]:
        """Hermes Agent asks every adapter, per turn, for a toolset list that replaces
        ``platform_toolsets.<platform>``. Radio answers with the bot's Telegram toolsets. If that cannot be
        worked out the turn runs with the platform default (fewer tools, never more) and the log says why."""
        try:
            return mirrored_toolsets(getattr(source, "profile", None))
        except Exception:
            logger.warning("cockpit: could not mirror the %s toolsets for profile %r; using the platform default",
                           MIRRORED_PLATFORM, getattr(source, "profile", None), exc_info=True)
            return None

    # Bridge: what the HTTP surface asks of Hermes Agent ----------------------------------------

    def _served_profiles(self) -> list[tuple[str, Path]]:
        # shortcut: hermes_cli.profiles is not on Hermes Agent's published plugin API list, but
        # profiles_to_serve is the gateway's own answer to "which profiles do I serve". Move to a
        # ctx method when Hermes Agent publishes one.
        from hermes_cli.profiles import profiles_to_serve
        runner_config = getattr(self.gateway_runner, "config", None)
        multiplex = bool(getattr(runner_config, "multiplex_profiles", False))
        return list(profiles_to_serve(multiplex=multiplex))

    def _read_bots(self) -> list[dict[str, Any]]:
        """Blocking: walks the profile directories and reads each profile.yaml."""
        bots = [bot_from_profile(name, home, self._default_bot, self._voices) for name, home in self._served_profiles()]
        return sorted(bots, key=lambda b: b["name"].lower())

    async def list_bots(self) -> list[dict[str, Any]]:
        # The gateway's event loop runs every live bot, so the file I/O goes to a worker thread,
        # as the gateway does for its own profiles_to_serve calls (gateway/run.py).
        offload = getattr(self.gateway_runner, "_run_in_executor_with_context", None)
        if callable(offload):
            return await offload(self._read_bots)
        return await asyncio.to_thread(self._read_bots)

    async def face(self, bot_id: str) -> Optional[tuple[bytes, str]]:
        """The bot's face (its profile's ``assets/avatar.png``), or None when it has none."""
        for profile, home in await self._served():
            if _bot_id_for_profile(profile) == bot_id:
                path = Path(home) / FACE_FILE
                try:
                    return await asyncio.to_thread(path.read_bytes), "image/png"
                except OSError:
                    return None
        return None

    async def _served(self) -> list[tuple[str, Path]]:
        offload = getattr(self.gateway_runner, "_run_in_executor_with_context", None)
        if callable(offload):
            return await offload(self._served_profiles)
        return await asyncio.to_thread(self._served_profiles)

    async def send_text(self, bot_id: str, text: str, client_message_id: str,
                        kind: str = contract.DEFAULT_MESSAGE_KIND) -> dict[str, Any]:
        bots = {b["id"]: b for b in await self.list_bots()}
        if bot_id not in bots:
            raise UnknownBot(bot_id)
        source = self.build_source(
            chat_id=bot_id,
            chat_name=bots[bot_id]["name"],
            chat_type="dm",
            user_id=RADIO_USER_ID,
            user_name=RADIO_USER_NAME,
        )
        # build_source applied gateway.profile_routes. The turn must run in the bot's own profile
        # (the default profile is the gateway's own); anything else is a missing route.
        expected = None if bot_id == contract.DEFAULT_PROFILE_BOT_ID else bot_id
        if (source.profile or None) != expected or getattr(source, "profile_route_rejected", False):
            logger.warning("cockpit: bot %s has no profile route for the cockpit platform", bot_id)
            raise BotNotRouted(bot_id)
        # A voice turn is a voice message holding only its transcript: no media, so the gateway has
        # nothing to transcribe, and its VOICE type is the marker spoken-style and the
        # auxiliary.voice_chat route read.
        event = MessageEvent(
            text=text,
            message_type=MessageType.VOICE if kind == "voice_turn" else MessageType.TEXT,
            source=source,
            message_id=client_message_id,
            user_id=RADIO_USER_ID,
            user_name=RADIO_USER_NAME,
        )
        await self.handle_message(event)
        # handle_message returns once the gateway has taken the message (and started its turn in
        # the background), or having dropped it. Only a message it took is echoed and logged: a
        # row for a dropped one would make every retry answer "already have it".
        if getattr(event, "_gateway_accepted", False) is not True:
            logger.warning("cockpit: the gateway did not take a message for bot %s", bot_id)
            raise NotAccepted(bot_id)
        self.hub.publish(bot_id, contract.MESSAGE_USER, {
            "message_id": client_message_id,
            "client_message_id": client_message_id,
            "text": text,
            "kind": kind,
        })
        return {"client_message_id": client_message_id, "message_id": client_message_id}

    # Gateway -> contract events ----------------------------------------------------------------

    def _turn_id(self, bot_id: str) -> Optional[str]:
        return self._turn_ids.get(bot_id)

    def _publish_text(self, bot_id: str, message_id: str, text: str, previous: str) -> None:
        self.hub.publish(bot_id, contract.MESSAGE_DELTA, {
            "message_id": message_id,
            "turn_id": self._turn_id(bot_id),
            "role": "assistant",
            "text": text,
            "delta": contract.appended_suffix(previous, text),
        })

    def _complete(self, bot_id: str, message_id: str, text: str) -> None:
        self.hub.publish(bot_id, contract.MESSAGE_COMPLETED, {
            "message_id": message_id,
            "turn_id": self._turn_id(bot_id),
            "role": "assistant",
            "text": text,
        })

    async def send(self, chat_id: str, content: str, reply_to: Optional[str] = None,
                   metadata: Optional[dict[str, Any]] = None) -> SendResult:
        bot_id = str(chat_id)
        message_id = "m_" + uuid.uuid4().hex[:16]
        text = content or ""
        self._publish_text(bot_id, message_id, text, "")
        if bot_id in self._turn_ids:
            self._open_messages.setdefault(bot_id, {})[message_id] = text
        else:
            # Outside a turn (a scheduled delivery, a late notice): nothing will edit it.
            self._complete(bot_id, message_id, text)
        return SendResult(success=True, message_id=message_id)

    async def edit_message(self, chat_id: str, message_id: str, content: str, *,
                           finalize: bool = False) -> SendResult:
        bot_id = str(chat_id)
        open_messages = self._open_messages.setdefault(bot_id, {})
        previous = open_messages.get(message_id, "")
        text = content or ""
        self._publish_text(bot_id, message_id, text, previous)
        if finalize:
            open_messages.pop(message_id, None)
            self._complete(bot_id, message_id, text)
        else:
            open_messages[message_id] = text
        return SendResult(success=True, message_id=message_id)

    async def delete_message(self, chat_id: str, message_id: str) -> bool:
        bot_id = str(chat_id)
        self._open_messages.get(bot_id, {}).pop(message_id, None)
        self.hub.publish(bot_id, contract.MESSAGE_DELETED, {
            "message_id": message_id, "turn_id": self._turn_id(bot_id)})
        return True

    async def send_typing(self, chat_id: str, metadata=None) -> None:
        bot_id = str(chat_id)
        if bot_id not in self._working:
            self._working.add(bot_id)
            self.hub.publish(bot_id, contract.STATUS, {"state": "working", "turn_id": self._turn_id(bot_id)})

    async def stop_typing(self, chat_id: str) -> None:
        self._set_idle(str(chat_id))

    def _set_idle(self, bot_id: str) -> None:
        if bot_id in self._working:
            self._working.discard(bot_id)
            self.hub.publish(bot_id, contract.STATUS, {"state": "idle", "turn_id": self._turn_id(bot_id)})

    async def on_processing_start(self, event: MessageEvent) -> None:
        bot_id = str(event.source.chat_id)
        turn_id = "t_" + uuid.uuid4().hex[:16]
        self._turn_ids[bot_id] = turn_id
        self._open_messages[bot_id] = {}
        self.hub.publish(bot_id, contract.TURN_STARTED, {
            "turn_id": turn_id, "client_message_id": event.message_id})

    async def on_processing_complete(self, event: MessageEvent, outcome: ProcessingOutcome) -> None:
        bot_id = str(event.source.chat_id)
        for message_id, text in list(self._open_messages.get(bot_id, {}).items()):
            self._complete(bot_id, message_id, text)
        self._open_messages[bot_id] = {}
        self._set_idle(bot_id)
        self.hub.publish(bot_id, contract.TURN_COMPLETED, {
            "turn_id": self._turn_id(bot_id),
            "client_message_id": event.message_id,
            "outcome": getattr(outcome, "value", str(outcome)),
        })
        self._turn_ids.pop(bot_id, None)

    def _should_auto_tts_for_chat(self, chat_id: str) -> bool:
        """Never: Radio speaks replies on the phone, in each bot's own voice (spec: Direct mode).
        Without this, a voice turn on a gateway with ``voice.auto_tts`` set would also make the
        server synthesize (and pay for) audio nobody hears."""
        return False

    async def get_chat_info(self, chat_id: str) -> dict[str, Any]:
        return {"name": str(chat_id), "type": "dm", "chat_id": str(chat_id)}


def check_requirements() -> bool:
    try:
        import aiohttp  # noqa: F401
    except ImportError:
        return False
    return True


def is_connected(config: Any) -> bool:
    return bool((getattr(config, "extra", None) or {}).get("host"))


def register(ctx) -> None:
    ctx.register_platform(
        name=PLATFORM_NAME,
        label="Cockpit Radio",
        adapter_factory=lambda cfg: CockpitAdapter(cfg),
        check_fn=check_requirements,
        is_connected=is_connected,
        install_hint="aiohttp ships with Hermes Agent",
        emoji="📻",
        display_tier="high",
        allow_update_command=False,
        platform_hint=PLATFORM_HINT,
    )
