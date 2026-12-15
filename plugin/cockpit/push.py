"""Who gets pushed: each device's own ntfy topic (T-221).

Radio registers through UnifiedPush: the ntfy app on the phone hands Radio an endpoint of the
form ``https://<ntfy server>/up<random>``, and Radio sends it here. The topic name is made by the
ntfy app, at random, for each registration, so nobody can guess it. One endpoint per device, with
the public keys the connector library made for it, which the plugin encrypts every push to.

The plugin will post to whatever address a device sends it, so :func:`validate_endpoint` only
accepts an address on the ntfy server the plugin is configured for.
"""

from __future__ import annotations

import json
import os
import re
import tempfile
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Optional
from urllib.parse import parse_qsl, urlsplit

from . import private

# ntfy's own UnifiedPush topics are ``up`` plus 12 random characters; anything much shorter
# was not made by it.
_TOPIC = re.compile(r"^/up[A-Za-z0-9_-]{8,64}$")


class InvalidEndpoint(ValueError):
    pass


def validate_endpoint(endpoint: object, base_url: str) -> str:
    """``endpoint`` if it is a UnifiedPush topic on the ntfy server at ``base_url``, else raise
    InvalidEndpoint. ntfy's own ``?up=1`` flag is kept; any other query or a fragment is refused."""
    if not isinstance(endpoint, str) or not endpoint or len(endpoint) > 512:
        raise InvalidEndpoint("endpoint must be a URL")
    # URL parsers quietly drop tabs and newlines; what is stored must be exactly what is posted.
    if any(ord(ch) <= 0x20 or ord(ch) == 0x7F for ch in endpoint):
        raise InvalidEndpoint("endpoint must be a plain URL")
    try:
        url = urlsplit(endpoint)
        base = urlsplit(base_url)
        port, base_port = url.port, base.port
    except ValueError as exc:
        raise InvalidEndpoint("endpoint is not a valid URL") from exc
    if url.scheme != base.scheme or url.hostname != base.hostname or port != base_port:
        raise InvalidEndpoint("endpoint is not on the ntfy server this backend publishes to")
    if "@" in url.netloc or url.fragment:  # any userinfo, even an empty one
        raise InvalidEndpoint("endpoint must not carry credentials or a fragment")
    if not _TOPIC.fullmatch(url.path):
        raise InvalidEndpoint("endpoint is not a UnifiedPush topic")
    if url.query and parse_qsl(url.query, keep_blank_values=True) != [("up", "1")]:
        raise InvalidEndpoint("endpoint has a query other than up=1")
    return endpoint


@dataclass(frozen=True)
class Registration:
    """One device's push address, and the public keys its pushes are encrypted to (RFC 8291).
    ``p256dh`` and ``auth`` are None for a registration made before pushes were encrypted: it gets
    nothing until the app registers again."""

    endpoint: str
    p256dh: Optional[str] = None
    auth: Optional[str] = None
    # The hash of the device key that made the registration. Pushes go out only while THAT key is
    # active: a replacement key issued under the same device id is another phone, and does not
    # inherit the old one's topic. None for a registration made before this was recorded: it gets
    # nothing until the app registers again.
    key_sha256: Optional[str] = None


class PushRegistry:
    """A JSON file of device -> registration, owner-only. The topics are what keeps a stranger from
    publishing to a device, so the file is as private as the device keys."""

    def __init__(self, path: Path):
        self.path = Path(path)
        self._data: Optional[dict[str, Registration]] = None
        self._stamp: Optional[tuple[int, int]] = None

    def _load(self) -> dict[str, Registration]:
        try:
            st = self.path.stat()
        except FileNotFoundError:
            self._data, self._stamp = {}, None
            return self._data
        stamp = (st.st_mtime_ns, st.st_size)
        if self._data is None or stamp != self._stamp:
            loaded: dict[str, Registration] = {}
            for device, value in json.loads(self.path.read_text("utf-8")).get("devices", {}).items():
                if isinstance(value, str):  # the first version stored just the endpoint
                    loaded[str(device)] = Registration(value)
                elif isinstance(value, dict) and isinstance(value.get("endpoint"), str):
                    # A hash that is not a string (a hand edit, a bad write) is as good as none: that
                    # registration gets nothing, and cannot take the others down with a TypeError.
                    key_sha256 = value.get("key_sha256")
                    loaded[str(device)] = Registration(
                        value["endpoint"], value.get("p256dh"), value.get("auth"),
                        key_sha256 if isinstance(key_sha256, str) else None)
            self._data, self._stamp = loaded, stamp
        return self._data

    def _save(self, data: dict[str, Registration]) -> None:
        private.make_dir(self.path.parent)
        fd, tmp = tempfile.mkstemp(dir=self.path.parent, prefix=".push-")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                json.dump({"devices": {d: asdict(r) for d, r in data.items()}}, handle, indent=2, sort_keys=True)
                handle.write("\n")
            os.chmod(tmp, 0o600)
            os.replace(tmp, self.path)
        except BaseException:
            Path(tmp).unlink(missing_ok=True)
            raise
        self._data, self._stamp = dict(data), None

    def register(self, device_id: str, endpoint: str, p256dh: str, auth: str, key_sha256: str) -> None:
        data = dict(self._load())
        data[device_id] = Registration(endpoint, p256dh, auth, key_sha256)
        self._save(data)

    def unregister(self, device_id: str) -> bool:
        data = dict(self._load())
        if device_id not in data:
            return False
        del data[device_id]
        self._save(data)
        return True

    def unregister_endpoint(self, device_id: str, endpoint: str) -> bool:
        """Forget ``device_id`` only if it still has ``endpoint``: a device that registered a new one meanwhile keeps it."""
        current = self._load().get(device_id)
        return current is not None and current.endpoint == endpoint and self.unregister(device_id)

    def endpoints(self) -> list[tuple[str, Registration]]:
        return sorted(self._load().items())
