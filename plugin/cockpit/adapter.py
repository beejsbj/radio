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
plus ``hermes_cli.profiles.profiles_to_serve`` for the bot list (see the shortcut note there), and,
for Bot Chat (T-268), the gateway client internals ``botchat_link.py`` names and pins.
"""

from __future__ import annotations

import ast
import asyncio
import json
import logging
import re
import secrets
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Optional

from aiohttp import web

from gateway.config import Platform, PlatformConfig
from gateway.platforms.base import BasePlatformAdapter, ExecApprovalPrompt, SendResult
from gateway.platforms.event import MessageEvent, MessageType, ProcessingOutcome

from . import contract, feedback, judge, live, voices
from .attachments import AttachmentStore, RETENTION_DAYS, Stored, UnsupportedType
from .botchat import BotChats
from .botchat_link import HermesBotChatLink
from .history import MessageLog
from .hub import EventHub
from .keys import DeviceKeyStore
from .ntfy import NtfyPublisher, NtfyToken, PushNotifier
from .push import PushRegistry
from . import private
from .replyform import ReplyForms
from .spoken_style import channel_prompt_for
from .server import (BadAnswer, BotNotRouted, CardClosed, NotAccepted, NotPermitted, StopUnavailable, UnknownBot,
                     UnknownCard, UnknownTurn, create_app)
from .turn_ledger import FINISHED, RUNNING, TurnLedger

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


def _is_toolset_row(value: Any) -> bool:
    """Whether Hermes Agent reads ``value`` as a saved toolset list: a list, or a string holding a list
    literal (older ``hermes config set`` builds stored one that way). Everything else is no row."""
    if isinstance(value, list):
        return True
    if isinstance(value, str) and value.strip().startswith("["):
        try:
            return isinstance(ast.literal_eval(value.strip()), list)
        except Exception:
            return False
    return False


def mirrored_toolsets(profile: Optional[str]) -> Optional[list[str]]:
    """The toolsets ``profile`` has on its Telegram platform, as Hermes Agent resolves them, or None
    when the profile gives the ``cockpit`` platform a ``platform_toolsets`` row of its own.

    Hermes Agent grants tools per platform. A plugin platform nobody configured falls back to the
    composite ``hermes-cockpit``, and that composite is only visible from the scope that loaded the
    plugin (the default profile): from a named bot's scope it resolves to nothing, so the bot kept
    only its MCP servers and the plugin's own tools (no terminal, files, web, memory...).
    Resolving the Telegram selection and handing back the names it expands to gives the same tools
    on both, follows each profile's config on every turn, and covers a profile made tomorrow.
    A profile that wants Radio to differ adds ``platform_toolsets.cockpit`` and this steps aside (a
    ``cockpit:`` row with no value is "no row", as Hermes Agent reads it).
    When Telegram's selection includes no MCP server, ``no_mcp`` is added to the answer so Radio does not
    fall through to every enabled server.
    """
    # shortcut: tools.toolsets._get_platform_tools, tools.toolsets.enabled_mcp_server_names and
    # hermes_cli.config_effective are not on Hermes Agent's published plugin API list. _get_platform_tools
    # is the resolver the gateway itself calls for each turn (gateway/run_turn.py), so parity here is parity
    # there. Move to a ctx method when Hermes Agent publishes one. The row check below repeats the rule of
    # hermes_cli.toolset_validation.parse_platform_toolsets_value, so a renamed helper in tools.toolsets
    # can't take a profile's own row down with it.
    from hermes_cli.config_effective import load_user_config_effective
    from hermes_cli.profiles import get_profile_dir

    home = get_profile_dir(profile or "default")
    config = load_user_config_effective(Path(home) / "config.yaml")
    rows = config.get("platform_toolsets")
    # The bot configured Radio itself only if Hermes Agent would read its ``cockpit`` row as a list. Anything
    # else (null, ``{}``, a number, text that isn't a list) is "no row" to Hermes Agent, which then gives the
    # platform default: more tools than Telegram's row may have (T-245).
    if isinstance(rows, dict) and _is_toolset_row(rows.get(PLATFORM_NAME)):
        return None
    from tools.toolsets import _get_platform_tools, enabled_mcp_server_names

    toolsets = sorted(_get_platform_tools(config, MIRRORED_PLATFORM))
    # Hermes Agent's answer lists the MCP servers Telegram gets by name and drops the ``no_mcp`` sentinel.
    # Handed back as a row, a list naming no server means "every enabled server", so a Telegram row with
    # ``no_mcp``, or one naming only switched-off servers, would give Radio MCP tools Telegram never has.
    # When Telegram gets no MCP server, say so with the sentinel (T-245).
    if not set(toolsets) & enabled_mcp_server_names(config):
        toolsets.append("no_mcp")
    return toolsets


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


@dataclass(frozen=True)
class DestinationResult:
    """An independent observer supplies the request and its canonical report, never model output."""
    bot_id: str
    turn_id: str
    client_message_id: str
    request: str
    report: str


@dataclass
class _Card:
    """An approval or question shown in a bot's conversation, until it is answered or closes."""
    kind: str  # "approval" or "question"
    bot: str
    session_key: str
    gate_id: Optional[str]  # the approval gate's request_id, or the clarify registry's clarify_id
    choices: tuple[str, ...]
    open: bool = True
    answer: Any = None  # the choice, the answer, or a multi-select question's list of answers
    multi: bool = False  # a question that takes several of its choices at once


# What the gateway says when an approval wait ends without our answer (approval/gateway_wait.py's
# settle reasons), as the contract's card outcomes.
_SETTLE_OUTCOMES = {"resolved": "answered", "timeout": "expired"}


@dataclass(repr=False)
class _QueuedFinal:
    opener: MessageEvent
    session_key: str
    turn_id: str
    text: str
    metadata: dict[str, Any]


@dataclass(repr=False)
class _DirectFollowUp:
    turn_id: str
    pending: MessageEvent
    session_key: str
    task: Optional[asyncio.Task]
    generation: Optional[int]
    signalled: frozenset[str]


class CockpitAdapter(BasePlatformAdapter):
    supports_code_blocks = True
    # The gateway tells an adapter whose typing indicator can show text what tool is running
    # (``set_status_text``: a phrase when a tool starts, None when it finishes). Radio turns that into
    # its "working" line. Plugin hooks can't do it: they are scoped to a profile, and this plugin is
    # loaded in the default profile, while Otto's tools run in Otto's.
    supports_status_text = True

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
        # The judge chain (T-215): off unless ``judge_chain`` names its providers.
        self.judge, judge_problems = judge.from_config(extra.get("judge_chain"), extra.get("judge_timeout"),
                                                       extra.get("judge_allow_training_provider", False))
        for problem in judge_problems:
            logger.warning("cockpit: ignoring part of the judge's configuration: %s", problem)
        logger.info("cockpit: the judge chain is %s",
                    ", ".join(self.judge.names) if self.judge.on else "off; the phone's rules judge every line")
        allow = list(extra.get("allow_from") or [])
        if RADIO_USER_ID not in allow:
            allow.append(RADIO_USER_ID)
        extra["allow_from"] = allow
        # The log behind history pages and idempotent sends lives beside the device keys.
        history_path = Path(extra["history_store"]) if extra.get("history_store") else _default_history_store()
        self.hub = EventHub(log=MessageLog(history_path))
        self.keys = DeviceKeyStore(Path(extra["device_store"]) if extra.get("device_store") else _default_device_store())
        # T-257: the data folder holds Burooj's conversations and keys, and Hermes Agent makes it with the umask.
        # Only that folder: a configured ``device_store`` can sit anywhere, and its folder is not ours to change.
        if not extra.get("device_store"):
            try:
                private.tighten_dir(self.keys.path.parent)
            except OSError as exc:
                logger.warning("cockpit: could not make the data folder private: %s", exc.strerror)
        else:
            logger.info("cockpit: a device_store is configured, so its folder is left as it is (not made private)")
        # What Burooj attaches to a message (T-223), beside the device keys, deleted after its retention period.
        self.attachments = AttachmentStore(
            Path(extra["upload_store"]) if extra.get("upload_store") else self.keys.path.parent / "uploads",
            retention_days=int(extra.get("attachment_days") or RETENTION_DAYS), own_root=not extra.get("upload_store"))
        if extra.get("upload_store"):
            logger.info("cockpit: an upload_store is configured, so its folder keeps its own mode (files in it are 600)")
        self._purge_task: Optional[asyncio.Task] = None
        # Radio builds the updater offers (plugin/publish-app.sh fills it), beside the device keys.
        self.app_dir = Path(extra["app_dir"]) if extra.get("app_dir") else self.keys.path.parent / "app"
        # The feedback intake (T-214), beside the device keys: Burooj's words, so mode 600 and a retention limit.
        retention, retention_problems = feedback.retention_from_config(extra.get("feedback_retention_days"))
        for problem in retention_problems:
            logger.warning("cockpit: ignoring part of the feedback configuration: %s", problem)
        self.feedback = feedback.FeedbackStore(
            Path(extra["feedback_store"]) if extra.get("feedback_store") else self.keys.path.parent / "feedback",
            retention_days=retention, own_root=not extra.get("feedback_store"))
        if extra.get("feedback_store"):
            logger.info("cockpit: a feedback_store is configured, so its folder keeps its own mode (files in it are 600)")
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
        # Live mode (T-225): off until its key is configured (live.py); the persona is one setting.
        live_settings, live_problems = live.from_config(extra.get("live"))
        for problem in live_problems:
            logger.warning("cockpit: %s", problem)
        self.live = live.Live(live_settings)
        self._web_runner: Optional[web.AppRunner] = None
        # Per bot: the messages of the current turn that may still be edited, by id -> text.
        self._mirror_failing: set[str] = set()
        self._open_messages: dict[str, dict[str, str]] = {}
        self._turn_ids: dict[str, str] = {}
        # Keep ownership through final edits. Only an explicit matching reply
        # anchor can identify an answer for a verified result.
        self._anchored: dict[str, dict[str, bool]] = {}
        self._last_final_edit: dict[str, tuple[str, str]] = {}
        # No destination observer is installed. A trusted integration must supply
        # a local lookup keyed by the Radio turn. No model, metadata or HTTP setter.
        self.result_for_turn: Optional[Callable[[str], Optional[DestinationResult]]] = None
        self._idle_held: set[str] = set()  # T-301: bots whose idle status a stop in progress holds back
        self._turn_ledger = TurnLedger()  # T-301: which turn runs for each bot, and which are done
        # T-320: per bot, the event of the running turn; the event that opened the chain of turns it belongs to (its
        # own completion hook comes last, after every reply); and the outcome the running follow-up's hook reported.
        self._turn_events: dict[str, MessageEvent] = {}
        self._chain_openers: dict[str, MessageEvent] = {}
        self._deferred_outcomes: dict[str, str] = {}
        self._queued_finals: dict[asyncio.Task, _QueuedFinal] = {}
        self._direct_streams: dict[str, set[str]] = {}
        self._direct_follow_ups: dict[str, _DirectFollowUp] = {}
        # T-224: which turn answers a voice message, so its replies are marked as voice replies.
        self._reply_forms = ReplyForms()
        self._working: set[str] = set()
        # The event loop the hub publishes on; the gateway calls some hooks from the agent's thread.
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        # Per bot: tool lines started and not yet finished, oldest first.
        self._open_tools: dict[str, list[str]] = {}
        # Approval and question cards by their contract id. Memory only: a gateway restart ends the
        # runs that were waiting on them too.
        # shortcut: cards live only in memory and in the stream's 500-event replay buffer, not in
        # history.db, so a restart forgets them (their runs end with it) and a phone offline past the
        # buffer never sees one. Upgrade when Radio must show cards from a history page (T-229
        # scroll-back), and before a push notification may announce a card (T-221): a phone woken by
        # one must be able to fetch the card it names, even after the buffer has moved on.
        self._cards: dict[str, _Card] = {}
        # Each bot's Bot Chat, as one more conversation (T-268, ADR 0006). Hidden when this Hermes Agent lacks
        # what the link uses.
        self._bot_chat_link = HermesBotChatLink(self._homes_by_bot)
        self._bot_chats: Optional[BotChats] = None

    @property
    def bot_chats(self) -> BotChats:
        """The Bot Chat conversations, published on this adapter's hub."""
        if self._bot_chats is None or self._bot_chats.hub is not self.hub:
            self._bot_chats = BotChats(self._bot_chat_link, self.hub, self.list_bots)
        return self._bot_chats

    async def _homes_by_bot(self) -> dict[str, Path]:
        return {_bot_id_for_profile(profile): Path(home) for profile, home in await self._served()}

    # Lifecycle -------------------------------------------------------------------------------

    async def connect(self, *, is_reconnect: bool = False) -> bool:
        self._loop = asyncio.get_running_loop()
        app = create_app(self, self.keys, self.hub, push=self.push if self._ntfy_base_url else None,
                         ntfy_base_url=self._ntfy_base_url, app_dir=self.app_dir, attachments=self.attachments,
                         judge=self.judge, feedback=self.feedback, live=self.live)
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
        self._purge_task = asyncio.create_task(self._purge_uploads_forever())
        self._mark_connected()
        return True

    PURGE_EVERY_SECONDS = 6 * 3600

    async def _purge_uploads_forever(self) -> None:
        """Deletes uploads past their retention period: once now, then every few hours."""
        while True:
            try:
                await asyncio.to_thread(self.attachments.purge)
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.warning("cockpit: could not purge expired uploads", exc_info=True)
            await asyncio.sleep(self.PURGE_EVERY_SECONDS)

    async def disconnect(self) -> None:
        if self._purge_task is not None:
            self._purge_task.cancel()
            self._purge_task = None
        # Stop serving first, so no request is mid-way when the log closes (it finishes its queued writes).
        if self._web_runner is not None:
            await self._web_runner.cleanup()
            self._web_runner = None
        if self._bot_chats is not None:
            await self._bot_chats.close()  # the watchers, cancelled and waited for before the loop goes
        if self.notifier is not None:
            await self.notifier.close()
        await asyncio.to_thread(self.hub.log.close)
        self._mark_disconnected()

    # Tools -----------------------------------------------------------------------------------

    def toolsets_for_source(self, source) -> Optional[list[str]]:
        """Hermes Agent asks every adapter, per turn, for a toolset list that replaces
        ``platform_toolsets.<platform>``. Radio answers with the bot's Telegram toolsets. If that cannot be
        worked out the turn runs with no tools at all, and the log says why. The platform default is not a
        safe fallback: on the default profile it adds tools Telegram's row may not have (the ``kanban_*``
        tools, and everything when the Telegram row is narrower than the default), and Radio must never
        give a bot more than Telegram does (T-245)."""
        profile = getattr(source, "profile", None)
        bot = _bot_id_for_profile(profile or "default")
        try:
            toolsets = mirrored_toolsets(profile)
        except Exception:
            # Most likely cause: a Hermes Agent update renamed a private helper, and then every bot on Radio
            # has no tools. ERROR, not WARNING, and GET /cockpit/v0 lists the bots it is happening to.
            logger.error("cockpit: could not mirror the %s toolsets for profile %r; this turn has no tools",
                         MIRRORED_PLATFORM, profile, exc_info=True)
            self._mirror_failing.add(bot)
            return []
        self._mirror_failing.discard(bot)
        return toolsets

    def tools_mirror_failing(self) -> list[str]:
        """Bots whose latest turn could not work out their Telegram tools, so ran with none (T-245)."""
        return sorted(self._mirror_failing)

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

    async def bot_summary(self, bot_id: str) -> dict[str, Any]:
        """What the bot's Hermes Agent memory holds, read-only and capped (T-225, ``live.read_summary``)."""
        home = (await self._homes_by_bot()).get(bot_id)
        if home is None:
            raise UnknownBot(bot_id)
        return await asyncio.to_thread(live.read_summary, home)

    async def _served(self) -> list[tuple[str, Path]]:
        offload = getattr(self.gateway_runner, "_run_in_executor_with_context", None)
        if callable(offload):
            return await offload(self._served_profiles)
        return await asyncio.to_thread(self._served_profiles)

    async def send_text(self, bot_id: str, text: str, client_message_id: str,
                        kind: str = contract.DEFAULT_MESSAGE_KIND,
                        attachments: Optional[list[Stored]] = None) -> dict[str, Any]:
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
        from .voice_guard import decline, is_voice_command  # T-260: Hermes Agent's /voice never reaches the gateway
        if is_voice_command(text):
            return await decline(self, bot_id, text, client_message_id, kind, attachments)
        # A voice turn, and a voice message (T-224), is a voice message holding only its transcript: no
        # media, so the gateway has nothing to transcribe, and its VOICE type is the marker spoken-style
        # and the auxiliary.voice_chat route read. T-297: the same turn carries the spoken style as its
        # channel prompt (T-360: plain spoken form, length matched to the conversation), so every bot answers in it,
        # whatever plugins its profile has.
        #
        # Spoken words are the person's literal text, never a gateway control (T-218): Hermes Agent would otherwise
        # take a bare "yes" or "always" as /approve while an approval blocks, and the next message as the answer to
        # an open question. A call may have started on a locked phone, with anyone near the microphone, so a spoken
        # answer reaches a card only through the card routes.
        #
        # While one of the bot's cards waits, a spoken line goes in as text instead. In interrupt mode the busy
        # gateway interrupts a run for a voice message, and an interrupted approval wait returns deny
        # (approval/gateway_wait.py); text it steers into the running turn, or queues, and the card stays open.
        # shortcut: reads this adapter's own cards, not the gate, so a card whose close never reached it keeps the
        # bot's spoken lines as text until a restart; read the gate instead if that ever shows up.
        spoken = kind in contract.SPOKEN_KINDS
        event = MessageEvent(
            text=text,
            message_type=MessageType.VOICE if spoken and not self._card_waits(bot_id) else MessageType.TEXT,
            source=source,
            message_id=client_message_id,
            user_id=RADIO_USER_ID,
            user_name=RADIO_USER_NAME,
            channel_prompt=channel_prompt_for(kind),
            allow_gateway_control=not spoken,
        )
        if attachments:
            await self._attach(event, attachments)
        # Noted before the gateway has the message: its busy handling awaits, and the turn this message
        # starts can begin (on_processing_start reads this) before handle_message returns.
        self._reply_forms.note(client_message_id, kind)
        try:
            await self.handle_message(event)
        except BaseException:
            self._reply_forms.forget(client_message_id)
            raise
        # handle_message returns once the gateway has taken the message (and started its turn in
        # the background), or having dropped it. Only a message it took is echoed and logged: a
        # row for a dropped one would make every retry answer "already have it".
        #
        # A bot that is busy takes a message another way too (T-267): in interrupt mode the gateway's
        # busy-session handler admits the message (``_bot_loop_admitted``) and redirects the running turn
        # onto it, and nothing marks the event accepted. Read as "dropped", that answered 503 "send it
        # again", and each retry redirected Otto's work once more. A message the gateway admitted has been
        # acted on, so it counts as taken; one it turned away before admitting it (not an authorized
        # user, the bot-loop budget) does not, and its retry gets another try. Admitted is not the same as
        # acted on, though: while the gateway drains for a restart, interrupt mode drops the message with a
        # "restarting" notice after admitting it. That one is not taken: a 503 is a few notices while Radio
        # retries until the restart is over, and "accepted" would lose the message for good.
        # A message the drain kept (queued for after the restart, which marks it accepted) is taken (T-276).
        # Known and left alone: a full busy queue (32 waiting) also drops an admitted message; a muted bot
        # drops one on purpose, and is answered accepted.
        # T-276 accepts this unresolved delivery risk for this slice (T-382, ADR 0004). If a drain
        # starts after the busy handler redirects a turn but before handle_message returns, the flag
        # below can yield a 503 even after redirection. A retry can deliver the message to the bot
        # again, while Radio records only the accepted send in history. A message the drain actually
        # drops has the same markers and needs the 503 so Radio retries it.
        # shortcut: reads two private markers of Hermes Agent's event; a test pins that the busy handler
        # still sets the second, and the day Hermes Agent marks redirects accepted this can go.
        draining = getattr(self.gateway_runner, "_draining", False) is True
        taken = (getattr(event, "_gateway_accepted", False) is True
                 or (getattr(event, "_bot_loop_admitted", False) is True and not draining))
        if not taken:
            self._reply_forms.forget(client_message_id)
            logger.warning("cockpit: the gateway did not take a message for bot %s", bot_id)
            raise NotAccepted(bot_id)
        echo: dict[str, Any] = {
            "message_id": client_message_id,
            "client_message_id": client_message_id,
            "text": text,
            "kind": kind,
        }
        receipt = {"client_message_id": client_message_id, "message_id": client_message_id}
        if attachments:
            echo["attachments"] = receipt["attachments"] = [a.public() for a in attachments]
        self.hub.publish(bot_id, contract.MESSAGE_USER, echo)
        return receipt

    # Attachments go to the bot the way Hermes Agent's other platforms hand it media (Telegram's
    # photo and document handlers): each file is cached by the gateway's own media cache, and the event
    # carries the cached paths, their types and the message type, so an image reaches the bot as an
    # image its vision tools see, and a document as a file with a note saying where it is.
    INLINE_TEXT_LIMIT = 100 * 1024

    async def _attach(self, event: MessageEvent, attachments: list[Stored]) -> None:
        from gateway.platforms.base import cache_media_bytes_async
        urls: list[str] = []
        types: list[str] = []
        names: list[str] = []
        inlined: list[Optional[bool]] = []
        inlined_text: list[str] = []
        any_image = False
        for item in attachments:
            data = await asyncio.to_thread(item.path.read_bytes)
            try:
                cached = await cache_media_bytes_async(data, filename=item.name, mime_type=item.type)
            except Exception:
                # No file name or content in the log: only that a file could not be cached.
                logger.warning("cockpit: Hermes Agent could not cache an attachment", exc_info=False)
                cached = None
            if cached is None:
                raise UnsupportedType("Hermes Agent could not read that file.")
            text_like = item.type.startswith("text/") or item.type in ("application/json", "application/xml",
                                                                      "application/yaml", "application/toml")
            urls.append(cached.path)
            # Hermes Agent's note to the bot ("its content is included below", "not inlined here, read
            # it yourself") is written for text/* types, and it calls any other document a binary format.
            # A JSON or YAML file is text, so the gateway is told so, and the note matches what the bot gets.
            types.append("text/plain" if text_like and not cached.media_type.startswith("text/") else cached.media_type)
            names.append(item.name)
            any_image = any_image or cached.kind == "image"
            # A small text file is also put into the message, as Telegram does, so the bot reads it
            # without a tool call. It goes after Burooj's own words, so a leading /command still leads.
            if text_like and item.size <= self.INLINE_TEXT_LIMIT:
                display = re.sub(r"[^\w.\- ]", "_", item.name)
                # The text is a file's, not Burooj's, so it is fenced. The closing line is random for each
                # upload and named in the opening line, so a file can't end itself early and go on in his voice.
                closing = f"[End of {display} #{secrets.token_hex(4)}]"
                inlined_text.append(f'[Content of {display} (ends at the line "{closing}")]:\n'
                                    f"{data.decode('utf-8', errors='replace').rstrip()}\n{closing}")
                inlined.append(True)
            else:
                inlined.append(False)
        event.media_urls = urls
        event.media_types = types
        event.media_filenames = names
        event.media_text_inlined = inlined
        event.message_type = MessageType.PHOTO if any_image else MessageType.DOCUMENT
        if inlined_text:
            event.text = "\n\n".join(part for part in [event.text, *inlined_text] if part)

    # Gateway -> contract events ----------------------------------------------------------------

    def _turn_id(self, bot_id: str) -> Optional[str]:
        return self._turn_ids.get(bot_id)

    def _reply_kind(self, bot_id: str) -> dict[str, str]:
        """``{"kind": "voice_reply"}`` while the turn answers a voice message, else nothing: a reply to
        typed text carries no kind, so it reads as text everywhere (stream, history, push)."""
        kind = self._reply_forms.reply_kind(bot_id)
        return {"kind": kind} if kind else {}

    def _publish_text(self, bot_id: str, message_id: str, text: str, previous: Optional[str], *,
                      bound: bool = True) -> None:
        data = {"message_id": message_id, "turn_id": self._turn_id(bot_id) if bound else None,
                "role": "assistant", "text": text}
        if bound:
            data.update(self._reply_kind(bot_id))
        if previous is None:
            self.hub.publish(bot_id, contract.MESSAGE_COMPLETED, data)
        else:
            data["delta"] = contract.appended_suffix(previous, text)
            self.hub.publish(bot_id, contract.MESSAGE_DELTA, data)

    def _queued_final_id(self, bot_id: str, opener: MessageEvent, session_key: str,
                         reply_to: Optional[str]) -> Optional[str]:
        # T-320: Hermes Agent keys the last reply's delivery ledger to the follow-up, but
        # routes the outer send to the opener. Only the active chain can reconcile those ids.
        running = self._turn_events.get(bot_id)
        turn_id = self._turn_id(bot_id)
        if (not turn_id or not session_key or self._chain_openers.get(bot_id) is not opener
                or not reply_to or reply_to != opener.message_id or getattr(opener, "internal", False)
                or getattr(opener, "reply_anchor_override", None) is not None
                or running is None or not running.message_id or running.message_id == reply_to
                or getattr(running, "internal", False) or getattr(running, "reply_anchor_override", None) is not None
                or getattr(opener, "ledger_message_id", None) != running.message_id
                or self._deferred_outcomes.get(bot_id) != "success"
                or self._turn_ledger.lookup(bot_id, turn_id) != (RUNNING, session_key)
                or self._turn_session_key(opener) != session_key):
            return None
        return turn_id

    async def send_final_ledgered(self, event: MessageEvent, session_key: str, text_content: str,
                                  metadata: dict[str, Any], *, reply_to: Optional[str],
                                  is_ephemeral_response: bool = False) -> tuple[SendResult, BasePlatformAdapter]:
        # Use a fresh metadata object as the per-send identity. Nothing private travels in it.
        # A copied dict, another task or a changed payload gets only the usual anchor checks.
        task = asyncio.current_task()
        turn_id = self._queued_final_id(str(event.source.chat_id), event, session_key, reply_to)
        scoped = False
        if (turn_id and task is not None and task not in self._queued_finals and not is_ephemeral_response
                and metadata and metadata.get("notify") is True and "reply_to_message_id" not in metadata):
            scoped = True
            metadata = dict(metadata)
            self._queued_finals[task] = _QueuedFinal(event, session_key, turn_id, text_content, metadata)
        try:
            return await super().send_final_ledgered(event, session_key, text_content, metadata,
                                                     reply_to=reply_to, is_ephemeral_response=is_ephemeral_response)
        finally:
            if scoped and task is not None:
                self._queued_finals.pop(task, None)

    def _direct_turn(self, bot_id: str) -> bool:
        event = self._turn_events.get(bot_id)
        return bool(event and event.message_id and not event.internal and event.message_type == MessageType.VOICE
                    and not event.allow_gateway_control and not self._reply_forms.reply_kind(bot_id))

    async def send(self, chat_id: str, content: str, reply_to: Optional[str] = None,
                   metadata: Optional[dict[str, Any]] = None) -> SendResult:
        bot_id = str(chat_id)
        message_id = "m_" + uuid.uuid4().hex[:16]
        text = content or ""
        event = self._turn_events.get(bot_id)
        meta = metadata or {}
        # Cron and advisory sends use the same adapter as replies. A chat ID
        # alone is not an attribution, even while this bot is working.
        anchors = [a for a in (reply_to, meta.get("reply_to_message_id")) if a is not None]
        task = asyncio.current_task()
        pending = self._queued_finals.get(task) if task is not None else None
        inferred = False
        matching = event is not None and all(a == event.message_id for a in anchors)
        if task is not None and pending is not None and metadata is pending.metadata and content == pending.text:
            # Recheck ownership after the ledger's awaits. A notice sent alongside the final,
            # another pending message or a replaced turn cannot inherit this attribution.
            self._queued_finals.pop(task)
            matching = inferred = (
                "reply_to_message_id" not in meta and meta.get("notify") is True
                and self._queued_final_id(bot_id, pending.opener, pending.session_key, reply_to) == pending.turn_id
            )
        bound = (matching and "job_id" not in meta and not meta.get("_interim_send")
                 and not meta.get("non_conversational"))
        self._publish_text(bot_id, message_id, text, "", bound=bound)
        if bound:
            self._open_messages[bot_id][message_id] = text
            # Ledger attribution permits playback only. It is not an explicit reply to the follow-up.
            self._anchored[bot_id][message_id] = bool(anchors) and not inferred
            # The stream consumer marks both editable previews and one-frame segments.
            # A single frame may be a tool preamble, a draft or the whole answer.
            if (meta.get("reply_to_message_id") and (meta.get("expect_edits") is True or meta.get("notify") is True)
                    and self._direct_turn(bot_id)):
                self._direct_streams.setdefault(bot_id, set()).add(message_id)
        else:
            self._publish_text(bot_id, message_id, text, None, bound=False)
        return SendResult(success=True, message_id=message_id)

    async def edit_message(self, chat_id: str, message_id: str, content: str, *,
                           finalize: bool = False) -> SendResult:
        bot_id = str(chat_id)
        open_messages = self._open_messages.get(bot_id, {})
        bound = message_id in self._anchored.get(bot_id, {})
        text = content or ""
        # The gateway can seal the same frame twice.
        # Keep a changed final or an intervening revision, even for the same message.
        if bound and finalize and self._last_final_edit.get(bot_id) == (message_id, text):
            return SendResult(success=True, message_id=message_id)
        if bound and finalize:
            self._last_final_edit[bot_id] = (message_id, text)
        else:
            self._last_final_edit.pop(bot_id, None)
        self._publish_text(bot_id, message_id, text, open_messages.get(message_id, ""), bound=bound)
        # A stream edit can finalize on interruption too. Keep these rows in
        # send order until the turn boundary, including edits to an earlier segment.
        if not bound or (finalize and message_id not in self._direct_streams.get(bot_id, ())):
            open_messages.pop(message_id, None)
            self._publish_text(bot_id, message_id, text, None, bound=bound)
        else:
            open_messages[message_id] = text
        return SendResult(success=True, message_id=message_id)

    async def delete_message(self, chat_id: str, message_id: str) -> bool:
        bot_id = str(chat_id)
        self._open_messages.get(bot_id, {}).pop(message_id, None)
        self._anchored.get(bot_id, {}).pop(message_id, None)
        self._direct_streams.get(bot_id, set()).discard(message_id)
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
        if bot_id in self._idle_held:
            return  # a stop is signalling this bot: it says idle itself, only if the stop took effect
        if bot_id in self._working:
            self._working.discard(bot_id)
            self.hub.publish(bot_id, contract.STATUS, {"state": "idle", "turn_id": self._turn_id(bot_id)})

    async def on_processing_start(self, event: MessageEvent) -> None:
        self._loop = self._loop or asyncio.get_running_loop()
        bot_id = str(event.source.chat_id)
        previous = self._turn_events.get(bot_id)
        if previous is None:
            self._chain_openers[bot_id] = event
        elif not self._is_running_turn(bot_id, event):
            # T-320: a follow-up Hermes Agent ran inside the previous turn's task (its hooks fire here, after the
            # previous turn's reply was delivered and before this turn's run). That turn ends now, under its own id.
            # Normally the hook is still to come. Only a hook already seen for this turn can certify it.
            self._end_turn(bot_id, previous, self._deferred_outcomes.pop(bot_id, None), follow_up=event)
        turn_id = "t_" + uuid.uuid4().hex[:16]
        self._turn_ids[bot_id] = turn_id
        self._anchored[bot_id] = {}
        self._turn_ledger.start(bot_id, turn_id, self._turn_session_key(event))
        self._turn_events[bot_id] = event
        self._reply_forms.start(bot_id, event.message_id)
        self._open_messages[bot_id] = {}
        self.hub.publish(bot_id, contract.TURN_STARTED, {
            "turn_id": turn_id, "client_message_id": event.message_id})

    async def on_processing_complete(self, event: MessageEvent, outcome: ProcessingOutcome) -> None:
        bot_id = str(event.source.chat_id)
        value = getattr(outcome, "value", str(outcome))
        opener = self._chain_openers.get(bot_id)
        if opener is not None and self._same_event(event, opener):
            # T-320: the hook of the event that opened the chain comes last. Every reply has been sent by now,
            # including the last turn's, which Hermes Agent's outer loop sends after that turn's own hook. The turn
            # still running (the last follow-up, or the opener itself) ends here, under its own id.
            del self._chain_openers[bot_id]
            deferred = self._deferred_outcomes.pop(bot_id, None)
            running = self._turn_events.get(bot_id)
            if running is not None:
                # An outer success cannot certify a follow-up whose own completion hook never arrived.
                self._end_turn(bot_id, running, value if self._same_event(running, opener) else deferred)
        elif self._is_running_turn(bot_id, event):
            # A follow-up's own hook: its reply is still to come from the outer loop, so only note how it ended.
            self._deferred_outcomes[bot_id] = value
        # else: an earlier turn of the chain, already ended when the next turn started: nothing to add.

    @staticmethod
    def _same_event(a: MessageEvent, b: MessageEvent) -> bool:
        """Hermes Agent passes one event object to a turn's start and completion hooks; the client message id is the
        fallback for a copy of it."""
        return a is b or (a.message_id is not None and a.message_id == b.message_id)

    def _is_running_turn(self, bot_id: str, event: MessageEvent) -> bool:
        """Is ``event`` the one whose turn is running for this bot?"""
        running = self._turn_events.get(bot_id)
        return running is not None and self._same_event(running, event)

    def _verified_result(self, bot_id: str, turn_id: str, event: MessageEvent) -> dict[str, int]:
        # Look up a destination observation without ever passing the claimed
        # outcome to the observer. An edit gets a new sequence, even with the same ID.
        if self.result_for_turn is None or not event.message_id:
            return {}
        try:
            observed = self.result_for_turn(turn_id)
        except Exception:
            return {}
        if not isinstance(observed, DestinationResult) or not isinstance(observed.report, str) or not observed.report.strip():
            return {}
        if (observed.bot_id, observed.turn_id, observed.client_message_id, observed.request) != (
                bot_id, turn_id, event.message_id, event.text):
            return {}
        for row in reversed(self.hub.replay(bot_id)):
            data = row["data"]
            if row["type"] == contract.MESSAGE_COMPLETED and data.get("turn_id") == turn_id:
                if self._anchored[bot_id].get(data["message_id"]) and data["text"] == observed.report:
                    return {"verified_result_seq": row["seq"]}
                break
        return {}

    def _end_turn(self, bot_id: str, event: MessageEvent, outcome: Optional[str], *,
                  follow_up: Optional[MessageEvent] = None) -> None:
        streams = self._direct_streams.pop(bot_id, set())
        queued = self._direct_follow_ups.pop(bot_id, None)
        # A still-pending boundary means the gateway skipped the earlier response.
        # Close its previews in chat but give them no playable turn id.
        if queued and queued.turn_id == self._turn_id(bot_id) and queued.pending is follow_up:
            detached = streams | queued.signalled
        else:
            detached = set()
        for message_id, text in list(self._open_messages.get(bot_id, {}).items()):
            self._publish_text(bot_id, message_id, text, None, bound=message_id not in detached)
        self._open_messages[bot_id] = {}
        # A tool line nobody finished (the run was stopped mid-tool) ends with its turn.
        while self._open_tools.get(bot_id):
            self._finish_tool(bot_id)
        self._set_idle(bot_id)
        # An ID-less follow-up can speak under this turn's id without starting a new turn.
        # The dequeue retired the original run. Even its own hook cannot attribute those words.
        turn_id = self._turn_ids[bot_id]
        owner = self._turn_ledger.lookup(bot_id, turn_id)
        confirmed = outcome is not None and owner is not None and owner[0] == RUNNING and bool(owner[1])
        self.hub.publish(bot_id, contract.TURN_COMPLETED, {
            "turn_id": turn_id,
            "client_message_id": event.message_id,
            # Keep the v0 reply boundary for older Direct clients. Hand-offs need positive evidence.
            "outcome": "success" if outcome is None else outcome,
            "outcome_confirmed": confirmed,
            **(self._verified_result(bot_id, turn_id, event) if confirmed and outcome == "success" else {}),
        })
        self._anchored.pop(bot_id, None)
        self._last_final_edit.pop(bot_id, None)
        self._turn_ids.pop(bot_id, None)
        self._turn_events.pop(bot_id, None)
        self._turn_ledger.finish(bot_id)
        self._reply_forms.end(bot_id)

    # Stopping one turn (T-301) -----------------------------------------------------------------

    def _turn_session_key(self, event: MessageEvent) -> Optional[str]:
        """The gateway session key this event's turn runs under, the one Hermes Agent's adapter calls take.
        shortcut: ``_event_session_key`` is a protected method of the public base class, not on Hermes
        Agent's published plugin list, because the list offers no way to build the key. A test pins that it
        exists and names the session the gateway guards; when it moves, stopping answers 503
        ``stop_unavailable`` (logged once) and hand-off outcomes stay unconfirmed. Move to the published way when
        Hermes Agent adds one."""
        try:
            return self._event_session_key(event)
        except Exception:
            if not getattr(self, "_warned_session_key", False):
                self._warned_session_key = True
                logger.warning("cockpit: cannot work out a turn's session key; stopping a turn is unavailable",
                               exc_info=True)
            return None

    def get_pending_message(self, session_key: str) -> Optional[MessageEvent]:
        """Hermes Agent's runner takes a queued follow-up here when the turn before it ends, then runs it inside
        the same processing task (``gateway/run_turn.py``): no new hook call is guaranteed (a follow-up with no
        message id, such as a wake, gets none). Whatever takes the slot, the turn that was running is over, so a
        stop for its id must never reach what runs next (T-301)."""
        pending = super().get_pending_message(session_key)
        if pending is not None:
            # A busy worker can be interrupted without the adapter's signal.
            # Match the Direct owner before retiring the session for stops.
            if (session_key and isinstance(pending, MessageEvent)
                    and pending.source is not None and pending.message_id and not pending.internal):
                bot_id = str(pending.source.chat_id)
                turn_id = self._turn_id(bot_id)
                if (turn_id and self._direct_turn(bot_id) and not self._same_event(self._turn_events[bot_id], pending)
                        and self._turn_ledger.lookup(bot_id, turn_id) == (RUNNING, session_key)
                        and self._turn_session_key(pending) == session_key):
                    opened = self._open_messages.get(bot_id, {}) if self.has_pending_interrupt(session_key) else ()
                    opener = self._chain_openers.get(bot_id)
                    generation = getattr(opener, "_hermes_run_generation", None)
                    self._direct_follow_ups[bot_id] = _DirectFollowUp(
                        turn_id, pending, session_key, asyncio.current_task(), generation, frozenset(opened))
            self._turn_ledger.retire_session(session_key)
        return pending

    def pop_post_delivery_callback(self, session_key: str, *, generation: Optional[int] = None) -> Optional[Callable]:
        """Observe the first response path without changing the gateway's callback or claiming success.

        shortcut: Hermes Agent 750c82d8 pops this slot on the dequeue task after handling the earlier
        reply, even when the whole reply already streamed. It skips that step on interruption. Use a
        direct worker-outcome hook instead if the gateway offers one. Other pops are not evidence.
        """
        callback = super().pop_post_delivery_callback(session_key, generation=generation)
        for bot_id, queued in self._direct_follow_ups.items():
            if (queued.session_key == session_key and queued.turn_id == self._turn_id(bot_id)
                    and type(generation) is int and type(queued.generation) is int and queued.generation == generation
                    and queued.task is not None and queued.task is asyncio.current_task()):
                del self._direct_follow_ups[bot_id]
                break
        return callback

    async def stop_turn(self, bot_id: str, turn_id: str) -> dict[str, Any]:
        """Stop turn ``turn_id`` of ``bot_id`` and nothing else. The only thing done is Hermes Agent's own
        per-session interrupt signal (``interrupt_session_activity``): the gateway's turn watches for it
        and interrupts its agent, the way a barge-in on a voice call does. It is the soft interrupt, not
        ``/stop``: the session's subagents, background processes, queued messages and other bots are not
        touched, and nothing is cancelled."""
        bots = {b["id"] for b in await self.list_bots()}
        if bot_id not in bots:
            raise UnknownBot(bot_id)
        known = self._turn_ledger.lookup(bot_id, turn_id)
        if known is None:
            raise UnknownTurn(turn_id)
        state, session_key = known
        if state == FINISHED:
            return {"turn_id": turn_id, "result": "already_finished"}
        if not session_key:
            raise StopUnavailable(turn_id)
        # No await between the lookup above and the signal below sets the guard, so the turn named is the
        # one signalled: a turn that ended in the meantime has no guard, and the next one is another id.
        # The base call also stops the typing indicator, which would publish "idle" even when nothing was
        # signalled: hold idle back while it runs, and say it only if the stop took effect.
        # Assumes interrupt_session_activity never suspends (its chain to this plugin's stop_typing is
        # synchronous today): then no completion can land while idle is held back. If a Hermes Agent update adds
        # a real await there, a turn that ends in this window would lose its idle.
        self._idle_held.add(bot_id)
        try:
            await self.interrupt_session_activity(session_key, bot_id)
        finally:
            self._idle_held.discard(bot_id)
        if self._turn_ledger.lookup(bot_id, turn_id) != (RUNNING, session_key):
            return {"turn_id": turn_id, "result": "already_finished"}  # it ended while the signal went out
        if not self.has_pending_interrupt(session_key):
            raise StopUnavailable(turn_id)  # the gateway held no guard for that session: nothing was signalled
        self._set_idle(bot_id)
        logger.info("cockpit: asked bot %s to stop turn %s", bot_id, turn_id)
        return {"turn_id": turn_id, "result": "stopping"}

    # Tool lines (T-222) -----------------------------------------------------------------------

    def _on_loop(self, fn: Callable[..., None], *args: Any) -> None:
        """Run ``fn`` on the hub's event loop: at once when already on it, else handed over from the
        calling thread (the agent's worker), in call order."""
        try:
            running = asyncio.get_running_loop()
        except RuntimeError:
            running = None
        loop = self._loop
        if loop is None or running is loop:
            fn(*args)
        elif not loop.is_closed():
            loop.call_soon_threadsafe(fn, *args)

    def set_status_text(self, chat_id: str, text: Optional[str]) -> None:
        """The gateway's live status: ``text`` (such as "is running ls…", meant to follow the bot's
        name) when a tool starts, None when it finishes. Called from the agent's worker thread."""
        super().set_status_text(chat_id, text)
        self._on_loop(self._tool_status, str(chat_id), text)

    def _tool_status(self, bot_id: str, text: Optional[str]) -> None:
        if text:
            tool_id = "tool_" + uuid.uuid4().hex[:16]
            self._open_tools.setdefault(bot_id, []).append(tool_id)
            self.hub.publish(bot_id, contract.TOOL_STARTED, {
                "tool_id": tool_id, "turn_id": self._turn_id(bot_id), "label": text})
        elif self._open_tools.get(bot_id):
            # The gateway's "finished" names no tool: parallel tools finish oldest first here.
            self._finish_tool(bot_id)

    def _finish_tool(self, bot_id: str) -> None:
        tool_id = self._open_tools[bot_id].pop(0)
        self.hub.publish(bot_id, contract.TOOL_COMPLETED, {"tool_id": tool_id, "turn_id": self._turn_id(bot_id)})

    # Approval and question cards (T-222) -------------------------------------------------------

    def _card_run(self, bot_id: str) -> dict[str, Any]:
        """Do not lend the outer hook's IDs to a wake after the run retires."""
        turn_id = self._turn_id(bot_id)
        owner = self._turn_ledger.lookup(bot_id, turn_id) if turn_id else None
        if not owner or owner[0] != RUNNING or not owner[1]:
            return {"turn_id": None}
        event = self._turn_events.get(bot_id)
        if event and event.message_id:
            return {"turn_id": turn_id, "client_message_id": event.message_id}
        return {"turn_id": turn_id}

    async def _send_exec_approval_prompt(self, prompt: ExecApprovalPrompt) -> SendResult:
        """The gateway's dangerous-command approval, as a card on the bot's stream. The base class
        built the text and the choices; a tap comes back through ``answer_approval``."""
        bot_id = str(prompt.chat_id)
        approval_id = "a_" + uuid.uuid4().hex[:16]
        self._cards[approval_id] = _Card("approval", bot_id, prompt.session_key, prompt.request_id,
                                         tuple(prompt.choices))
        self.hub.publish(bot_id, contract.APPROVAL_REQUESTED, {
            "approval_id": approval_id,
            **self._card_run(bot_id),
            "text": prompt.text,
            "command": prompt.command,
            "description": prompt.description,
            "choices": [{"choice": choice, "label": label, "style": style} for label, choice, style in prompt.actions],
        })
        if prompt.request_id:
            try:
                from approval.gate import observe_gateway_settle
                # Runs once on the agent's thread when the wait ends by any path, so the card closes
                # even when nobody taps it.
                observe_gateway_settle(prompt.session_key, prompt.request_id,
                                       lambda reason: self._on_loop(self._approval_settled, approval_id, reason))
            except Exception:
                logger.debug("cockpit: cannot observe approval %s", approval_id, exc_info=True)
        return SendResult(success=True, message_id=approval_id)

    def _approval_settled(self, approval_id: str, reason: str) -> None:
        card = self._cards.get(approval_id)
        if card is None or not card.open:
            return
        card.open = False
        self.hub.publish(card.bot, contract.APPROVAL_RESOLVED, {
            "approval_id": approval_id, "choice": None,
            "outcome": _SETTLE_OUTCOMES.get(reason, "withdrawn")})

    async def answer_approval(self, bot_id: str, approval_id: str, choice: str) -> dict[str, Any]:
        card = self._card(bot_id, approval_id, "approval")
        if choice not in card.choices:
            raise BadAnswer(choice)
        if not card.open:
            if card.answer == choice:
                return {"approval_id": approval_id, "choice": choice, "duplicate": True}
            raise CardClosed(approval_id)
        from approval.gate import resolve_gateway_approval_card
        # The card's own request only, with Radio's user as the one answering, so the gate's checks
        # (Deny-only until the whole command was shown, who may answer) apply as they do to any card.
        resolved = resolve_gateway_approval_card(card.session_key, choice, card.gate_id,
                                                 actor_id=RADIO_USER_ID, extra=self.config.extra)
        if not resolved and self._approval_pending(card):
            # Still waiting, so the gate refused Radio (a profile that narrows approvals.approvers),
            # not an expiry: the card stays open for an answer the gate allows.
            raise NotPermitted(approval_id)
        card.open = False
        if not resolved:
            self.hub.publish(bot_id, contract.APPROVAL_RESOLVED, {
                "approval_id": approval_id, "choice": None, "outcome": "expired"})
            raise CardClosed(approval_id)
        card.answer = choice
        self.hub.publish(bot_id, contract.APPROVAL_RESOLVED, {
            "approval_id": approval_id, "choice": choice, "outcome": "answered"})
        return {"approval_id": approval_id, "choice": choice}

    def _card_waits(self, bot_id: str) -> bool:
        """An approval or question of this bot's is still open, so its run is blocked on it."""
        return any(card.open and card.bot == bot_id for card in self._cards.values())

    @staticmethod
    def _approval_pending(card: _Card) -> bool:
        try:
            from approval.gate import list_gateway_approvals
            return any(a.get("request_id") == card.gate_id for a in list_gateway_approvals(card.session_key))
        except Exception:
            logger.debug("cockpit: cannot read pending approvals", exc_info=True)
            return False

    async def send_clarify(self, chat_id: str, question: str, choices: Optional[list], clarify_id: str,
                           session_key: str, metadata: Optional[dict[str, Any]] = None) -> SendResult:
        """The ``clarify`` tool's question, as a card with its choices unanswered. Open-ended (no
        choices): Burooj's next message answers it, as the gateway already arranges."""
        bot_id = str(chat_id)
        question_id = "q_" + uuid.uuid4().hex[:16]
        multi = False
        try:
            from approval.clarify_gateway import get_pending
            multi = bool(getattr(get_pending(clarify_id), "multi_select", False))
        except Exception:
            pass
        labels = tuple(str(c) for c in (choices or []))
        self._cards[question_id] = _Card("question", bot_id, session_key, clarify_id, labels, multi=multi and bool(labels))
        self.hub.publish(bot_id, contract.QUESTION_ASKED, {
            "question_id": question_id, **self._card_run(bot_id), "text": question,
            "choices": list(labels), "multi_select": multi})
        return SendResult(success=True, message_id=question_id)

    async def retire_clarify_card(self, clarify_id: str, notice: Optional[str] = None) -> None:
        """The gateway ended a question without a tap (timeout, session reset, typed prose)."""
        for question_id, card in self._cards.items():
            if card.kind == "question" and card.gate_id == clarify_id and card.open:
                card.open = False
                self.hub.publish(card.bot, contract.QUESTION_ANSWERED, {
                    "question_id": question_id, "answer": None, "outcome": "expired"})

    async def answer_question(self, bot_id: str, question_id: str, answer: Any) -> dict[str, Any]:
        """``answer`` is one string, or for a multi-select question a list of its choices."""
        card = self._card(bot_id, question_id, "question")
        if card.multi != isinstance(answer, list):
            raise BadAnswer(answer)
        if card.multi:
            answer = list(dict.fromkeys(answer))  # each choice once, in the order tapped
            if any(a not in card.choices for a in answer):
                raise BadAnswer(answer)
        elif card.choices and answer not in card.choices:
            raise BadAnswer(answer)
        said = {"answers": answer, "answer": ", ".join(answer)} if card.multi else {"answer": answer}
        if not card.open:
            if card.answer == answer:
                return {"question_id": question_id, **said, "duplicate": True}
            raise CardClosed(question_id)
        from approval.clarify_gateway import resolve_gateway_clarify
        card.open = False
        # Hermes Agent's clarify tool reads a multi-select answer as a JSON array of the labels.
        response = json.dumps(answer, ensure_ascii=False) if card.multi else answer
        if not resolve_gateway_clarify(card.gate_id, response):
            self.hub.publish(bot_id, contract.QUESTION_ANSWERED, {
                "question_id": question_id, "answer": None, "outcome": "expired"})
            raise CardClosed(question_id)
        card.answer = answer
        self.hub.publish(bot_id, contract.QUESTION_ANSWERED, {"question_id": question_id, **said, "outcome": "answered"})
        return {"question_id": question_id, **said}

    def _card(self, bot_id: str, card_id: str, kind: str) -> _Card:
        card = self._cards.get(card_id)
        if card is None or card.bot != bot_id or card.kind != kind:
            raise UnknownCard(card_id)
        return card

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
        # Radio draws its own working line from live status, so tool-progress messages would show each
        # tool twice. A turn routed to a profile reads that profile's config, where nothing overrides
        # this; the default profile's display.tool_progress outranks it, so install.sh also sets
        # display.platforms.cockpit.tool_progress there.
        display_overrides={"tool_progress": "off"},
        allow_update_command=False,
        platform_hint=PLATFORM_HINT,
    )
