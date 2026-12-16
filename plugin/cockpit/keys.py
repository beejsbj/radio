"""Device keys: one key per device, issued and revoked on bjslab.

The store keeps only a SHA-256 hash of each key (keys are 256-bit random, so a plain hash is
enough), never the key itself. The key lives in Bitwarden and in the phone's Android keystore.
The store is re-read whenever its file changes, so a revocation takes effect on the next request
without a gateway restart.

Command line (on bjslab, from the installed plugin directory):

    python3 -m cockpit.keys --store PATH list
    python3 -m cockpit.keys --store PATH issue DEVICE_ID --key-file FILE   # writes the key to FILE (0600)
    python3 -m cockpit.keys --store PATH revoke DEVICE_ID

``issue`` never prints the key.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import re
import secrets
import sys
import tempfile
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

from . import private
from .contract import now_iso

KEY_PREFIX = "cpr_"
_DEVICE_ID_RE = re.compile(r"^[a-z0-9][a-z0-9-]{0,62}$")


def hash_key(key: str) -> str:
    return hashlib.sha256(key.encode("utf-8")).hexdigest()


def new_key() -> str:
    return KEY_PREFIX + secrets.token_urlsafe(32)


@dataclass(frozen=True)
class Device:
    device_id: str
    key_sha256: str
    created_at: str
    revoked_at: Optional[str] = None

    @property
    def active(self) -> bool:
        return self.revoked_at is None


class DeviceKeyStore:
    """A JSON file of devices. Safe to share between the gateway (reads) and the CLI (writes)."""

    def __init__(self, path: Path):
        self.path = Path(path)
        self._lock = threading.Lock()
        self._stamp: Optional[tuple[int, int]] = None
        self._devices: list[Device] = []

    # Reading ---------------------------------------------------------------------------------

    def _stat_stamp(self) -> Optional[tuple[int, int]]:
        try:
            st = self.path.stat()
        except FileNotFoundError:
            return None
        return (st.st_mtime_ns, st.st_size)

    def devices(self) -> list[Device]:
        with self._lock:
            stamp = self._stat_stamp()
            if stamp != self._stamp:
                self._devices = self._load() if stamp is not None else []
                self._stamp = stamp
            return list(self._devices)

    def _load(self) -> list[Device]:
        raw = json.loads(self.path.read_text("utf-8") or "{}")
        return [
            Device(
                device_id=str(d["device_id"]),
                key_sha256=str(d["key_sha256"]),
                created_at=str(d.get("created_at") or ""),
                revoked_at=d.get("revoked_at"),
            )
            for d in raw.get("devices", [])
        ]

    def verify(self, presented: Optional[str]) -> Optional[Device]:
        """The active device whose key is ``presented``, else None. Constant-time per device."""
        if not presented or not presented.startswith(KEY_PREFIX):
            return None
        digest = hash_key(presented)
        match: Optional[Device] = None
        for device in self.devices():
            if hmac.compare_digest(device.key_sha256, digest) and device.active:
                match = device
        return match

    def key_active(self, device_id: str, key_sha256: Optional[str]) -> bool:
        """Whether the key with this hash, issued to ``device_id``, is still active. Not whether the
        device id has *some* active key: a replacement key under the same id is a different phone."""
        if not key_sha256:
            return False
        return any(d.device_id == device_id and d.active and hmac.compare_digest(d.key_sha256, key_sha256)
                   for d in self.devices())

    # Writing ---------------------------------------------------------------------------------

    def _save(self, devices: list[Device]) -> None:
        private.make_dir(self.path.parent)
        body = json.dumps(
            {"devices": [d.__dict__ for d in devices]}, indent=2, sort_keys=True
        )
        fd, tmp = tempfile.mkstemp(dir=self.path.parent, prefix=".devices-", suffix=".json")
        try:
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                fh.write(body + "\n")
            os.replace(tmp, self.path)
        except BaseException:
            Path(tmp).unlink(missing_ok=True)
            raise

    def issue(self, device_id: str) -> str:
        """Create a key for ``device_id`` and return it. A device's earlier key is revoked."""
        if not _DEVICE_ID_RE.fullmatch(device_id):
            raise ValueError("device id must be lowercase letters, digits and dashes")
        key = new_key()
        stamp = now_iso()
        devices = [
            Device(d.device_id, d.key_sha256, d.created_at, d.revoked_at or stamp)
            if d.device_id == device_id else d
            for d in self.devices()
        ]
        devices.append(Device(device_id=device_id, key_sha256=hash_key(key), created_at=stamp))
        self._save(devices)
        return key

    def revoke(self, device_id: str) -> int:
        """Revoke every active key of ``device_id``; the number revoked."""
        stamp = now_iso()
        count = 0
        devices = []
        for d in self.devices():
            if d.device_id == device_id and d.active:
                d = Device(d.device_id, d.key_sha256, d.created_at, stamp)
                count += 1
            devices.append(d)
        if count:
            self._save(devices)
        return count


def _write_secret_file(path: Path, value: str) -> None:
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as fh:
        fh.write(value)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(prog="cockpit.keys", description="Cockpit Radio device keys")
    parser.add_argument("--store", required=True, type=Path, help="path to devices.json")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("list")
    p_issue = sub.add_parser("issue")
    p_issue.add_argument("device_id")
    p_issue.add_argument("--key-file", required=True, type=Path,
                         help="new file (0600) the key is written to; never printed")
    p_revoke = sub.add_parser("revoke")
    p_revoke.add_argument("device_id")
    args = parser.parse_args(argv)

    store = DeviceKeyStore(args.store)
    if args.command == "list":
        for d in store.devices():
            state = "active" if d.active else f"revoked {d.revoked_at}"
            print(f"{d.device_id}\t{d.created_at}\t{state}")
        return 0
    if args.command == "issue":
        if args.key_file.exists():
            print(f"{args.key_file} already exists; refusing to overwrite", file=sys.stderr)
            return 2
        key = store.issue(args.device_id)
        _write_secret_file(args.key_file, key)
        print(f"issued a key for {args.device_id}; written to {args.key_file}")
        return 0
    if args.command == "revoke":
        n = store.revoke(args.device_id)
        print(f"revoked {n} key(s) for {args.device_id}")
        return 0 if n else 1
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
