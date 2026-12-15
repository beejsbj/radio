"""Publishing to ntfy, and deciding what is worth a push (T-221).

A push is a small JSON body, encrypted to the device (RFC 8291, see webpush.py), posted to its
UnifiedPush endpoint on Burooj's own ntfy server. The ntfy app on the phone hands the body to
Radio, whose connector library decrypts it, and Radio draws the notification itself (with the bot's
face and a reply box), so the body carries data, not display text. ntfy, Cloudflare and the backups
of ntfy's cache only ever hold ciphertext.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
from collections import OrderedDict
from typing import Any, Callable, Mapping, Optional, Sequence
from urllib.parse import urlsplit

import aiohttp

from . import contract, webpush
from .push import PushRegistry, Registration

logger = logging.getLogger(__name__)

# What fits in one push after encryption (UnifiedPush: 4096 bytes of message, 3993 of cleartext).
MAX_PLAINTEXT = webpush.MAX_PLAINTEXT
TOKEN_ENV = "COCKPIT_NTFY_TOKEN"
DEFAULT_BWS = ("/home/admin/.local/bin/bjs-bws", "secret", "get")


class NtfyToken:
    """The token the plugin publishes with, found when it is needed and held in memory only.

    It is never in the repository or the plugin's config. Either the gateway's environment has it
    (``COCKPIT_NTFY_TOKEN``), or the plugin asks Bitwarden for that one secret by id
    (``ntfy_token_secret_id`` in the platform's config; the id is not a secret).
    """

    def __init__(self, env: Optional[Mapping[str, str]] = None, secret_id: Optional[str] = None,
                 command: Sequence[str] = DEFAULT_BWS, *, env_name: str = TOKEN_ENV, label: str = "ntfy token"):
        # ``env_name`` and ``label`` let another secret be found the same way (T-225: the live voice's key).
        self._env = os.environ if env is None else env
        self._env_name = env_name
        self._label = label
        self._secret_id = secret_id
        self._command = list(command)
        self._cached: Optional[str] = None

    async def get(self, *, refresh: bool = False) -> Optional[str]:
        if self._cached and not refresh:
            return self._cached
        token = (self._env.get(self._env_name) or "").strip() or None
        if token is None and self._secret_id:
            token = await self._from_bitwarden()
        self._cached = token
        return token

    async def _from_bitwarden(self) -> Optional[str]:
        try:
            process = await asyncio.create_subprocess_exec(
                *self._command, str(self._secret_id), "-o", "json",
                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
            stdout, _ = await asyncio.wait_for(process.communicate(), timeout=30)
            if process.returncode != 0:
                logger.warning("cockpit: reading the %s from Bitwarden failed (exit %s)", self._label, process.returncode)
                return None
            value = json.loads(stdout).get("value")
            return str(value).strip() or None if value else None
        except (OSError, ValueError, asyncio.TimeoutError):
            logger.warning("cockpit: reading the %s from Bitwarden failed", self._label)
            return None


OK, GONE, FAILED = "ok", "gone", "failed"


class NtfyPublisher:
    """Posts one encrypted push to one endpoint. A rejected token is fetched again once; a blip
    (connection error, 5xx, 429) is retried after a short wait; ``gone`` (404, 410) says the topic no
    longer exists. Anything else is logged and dropped, because a push is a convenience and the
    event stream is the record."""

    def __init__(self, base_url: str, token: NtfyToken, *, timeout: float = 10.0,
                 retry_delays: Sequence[float] = (1.0, 4.0)):
        self.base_url = base_url.rstrip("/")
        self._token = token
        self._timeout = aiohttp.ClientTimeout(total=timeout)
        self._retry_delays = tuple(retry_delays)
        self._warned_no_token = False

    async def publish(self, endpoint: str, body: bytes) -> str:
        refresh = False
        delays = list(self._retry_delays)
        while True:
            token = await self._token.get(refresh=refresh)
            if not token:
                if not self._warned_no_token:
                    logger.warning("cockpit: no ntfy token available, so no push is published")
                    self._warned_no_token = True
                return FAILED
            self._warned_no_token = False
            status = await self._post(endpoint, body, token)
            if status is not None and 200 <= status < 300:
                return OK
            if status in (404, 410):
                return GONE
            if status == 401 and not refresh:
                refresh = True  # the token may have been rotated since it was read
                continue
            if (status is None or status >= 500 or status == 429) and delays:
                await asyncio.sleep(delays.pop(0))
                continue
            if status is not None:
                logger.warning("cockpit: ntfy answered %s to a push for %s", status, _topic(endpoint))
            return FAILED

    async def _post(self, endpoint: str, body: bytes, token: str) -> Optional[int]:
        # One short-lived session per push: pushes are rare, and nothing is left open to close.
        try:
            async with aiohttp.ClientSession(timeout=self._timeout) as session:
                async with session.post(endpoint, data=body, headers={
                        "Authorization": f"Bearer {token}", "Content-Type": "application/octet-stream",
                        "Content-Encoding": "aes128gcm", "TTL": "86400"}) as response:
                    await response.read()
                    return response.status
        except (aiohttp.ClientError, asyncio.TimeoutError, OSError) as exc:
            logger.warning("cockpit: could not reach ntfy for a push to %s: %s", _topic(endpoint), type(exc).__name__)
            return None

    async def close(self) -> None:
        return None


def _topic(endpoint: str) -> str:
    """The endpoint without its topic, for logs: the topic is what keeps a device's pushes private."""
    parts = urlsplit(endpoint)
    return f"{parts.scheme}://{parts.netloc}/up…"


def encode_payload(base: dict[str, Any], text: str) -> bytes:
    """The JSON of a reply push, at most ``MAX_PLAINTEXT`` bytes *as sent*: JSON escaping adds to
    the length of quotes, backslashes and newlines, so the text is shortened until the encoded
    result fits, never cut before it is escaped. A reply that does not fit is sent as a preview
    marked ``truncated``, with its message id, and the app fetches the rest when it can."""
    def dumps(payload: dict[str, Any]) -> bytes:
        return json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode("utf-8")

    whole = dumps({**base, "text": text})
    if len(whole) <= MAX_PLAINTEXT:
        return whole

    def preview(n: int) -> bytes:
        return dumps({**base, "text": text[:n].rstrip() + "…", "truncated": True})

    low, high = 0, len(text)  # the longest prefix that fits (longer prefixes never encode shorter)
    while low < high:
        mid = (low + high + 1) // 2
        if len(preview(mid)) <= MAX_PLAINTEXT:
            low = mid
        else:
            high = mid - 1
    return preview(low)


class PushNotifier:
    """Hub listener: when a bot finishes a reply, publish it, encrypted, to every active device that registered."""

    def __init__(self, registry: PushRegistry, publisher: NtfyPublisher, is_active: Callable[[str, Optional[str]], bool], *,
                 remember: int = 1000):
        self._registry = registry
        self._publisher = publisher
        self._is_active = is_active
        self._seen: "OrderedDict[tuple[str, str], None]" = OrderedDict()
        self._remember = remember
        self._tasks: set[asyncio.Task] = set()
        self._warned_keyless: set[str] = set()

    def on_event(self, event: dict[str, Any]) -> None:
        """Called by the hub for every event, on the event loop; it must not block or raise."""
        if event.get("type") != contract.MESSAGE_COMPLETED:
            return
        data = event.get("data") or {}
        text = str(data.get("text") or "")
        if data.get("role") != "assistant" or not text.strip():
            return
        key = (str(event.get("bot")), str(data.get("message_id")))
        if key in self._seen:
            return
        self._seen[key] = None
        while len(self._seen) > self._remember:
            self._seen.popitem(last=False)
        targets = self._targets()
        if not targets:
            return
        base: dict[str, Any] = {"v": 0, "kind": "reply", "bot": event["bot"], "message_id": data.get("message_id"),
                                "at": event.get("at")}
        if data.get("kind") == contract.VOICE_REPLY:
            # T-224: with the app closed the phone has only this push to go on, so it says the reply
            # answers a voice message (to be played, not only shown). Left out of every other reply.
            base["voice"] = True
        plaintext = encode_payload(base, text.strip())
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return  # not on the gateway's loop (a test publishing directly): nothing to deliver on
        for device_id, registration in targets:
            task = loop.create_task(self._deliver(device_id, registration, plaintext))
            self._tasks.add(task)
            task.add_done_callback(self._tasks.discard)

    def _targets(self) -> list[tuple[str, Registration]]:
        """The devices to push to: key still active, and registered with the keys a push is encrypted to."""
        targets = []
        for device_id, registration in self._registry.endpoints():
            if not (registration.p256dh and registration.auth):
                if device_id not in self._warned_keyless:
                    self._warned_keyless.add(device_id)
                    logger.warning("cockpit: device %s registered for pushes with no encryption keys; "
                                   "it gets none until Radio registers again", device_id)
                continue
            if not self._is_active(device_id, registration.key_sha256):
                # The key that made this registration is revoked (or the registration predates keys
                # being recorded): it stops the API, so it stops the content too, and it is gone, so
                # a new key issued under the same device id does not inherit the old phone's topic.
                if self._registry.unregister_endpoint(device_id, registration.endpoint):
                    logger.info("cockpit: device %s's push registration was made by a key that is no longer active; dropped", device_id)
                continue
            targets.append((device_id, registration))
        return targets

    async def _deliver(self, device_id: str, registration: Registration, plaintext: bytes) -> None:
        try:
            body = webpush.encrypt(plaintext, registration.p256dh, registration.auth)
            if await self._publisher.publish(registration.endpoint, body) == GONE:
                if self._registry.unregister_endpoint(device_id, registration.endpoint):
                    logger.info("cockpit: ntfy says device %s's topic is gone; its push registration is dropped", device_id)
        except Exception:  # a push must never take the gateway down
            logger.exception("cockpit: publishing a push failed")

    async def drain(self) -> None:
        """Wait for the pushes in flight (tests, and a clean shutdown)."""
        while self._tasks:
            await asyncio.gather(*list(self._tasks), return_exceptions=True)

    async def close(self) -> None:
        await self.drain()
        await self._publisher.close()
