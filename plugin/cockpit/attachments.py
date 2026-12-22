"""Attachments Burooj sends with a message (T-223): what is accepted, where it is kept, and for how long.

Self-contained on purpose: this module imports nothing from Hermes Agent and nothing else from the
plugin, so the HTTP surface and the adapter can each take it in with a few lines.

What is accepted: photos (JPEG, PNG, WebP, GIF), PDFs, and plain text files, up to ``MAX_ATTACHMENTS``
to a message and ``MAX_ATTACHMENT_BYTES`` each. A file is typed by its **bytes**, never by the type
or name the client declares: a file picker often says ``application/octet-stream``, and a file that
claims to be a photo and isn't one is refused. Anything else is refused with ``unsupported_type``.
What "is one" means (T-251): an image has a real header with dimensions (a PNG's IHDR, a JPEG's start-of-frame, a
GIF's screen descriptor, a WebP chunk), a PDF starts with its header and ends with ``%%EOF``, and anything else is
text only if it is valid UTF-8. That is a check that the file is what it says, not a scan: bytes after an image's
end are not looked at, and nothing here opens, decodes or unpacks a file.

Where it is kept: ``<root>/<id>`` (the bytes) and ``<root>/<id>.json`` (its name, type, size and the
bot it was sent to), the directory owner-only and the files ``0600``. The file's name is never part
of any path or log line: the id is random and the name lives only in the note and in the message's
history row. A file is deleted ``RETENTION_DAYS`` after it was uploaded. The plugin also hands each
file to Hermes Agent's own media cache so the bot can see it; that copy follows Hermes Agent's own rules.
"""

from __future__ import annotations

import hashlib
import json
import logging
import os
import re
import secrets
import stat
import threading
import time
import unicodedata
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Optional

from . import private

logger = logging.getLogger(__name__)

MAX_ATTACHMENTS = 5
MAX_ATTACHMENT_BYTES = 20 * 1024 * 1024
MAX_UPLOAD_BYTES = 40 * 1024 * 1024
MAX_DISK_BYTES = 2 * 1024 * 1024 * 1024  # all uploads kept at once (T-251); expiry frees room
RETENTION_DAYS = 30
# A save writes the bytes, then the note, in a few milliseconds. A file with no partner older than this is what a
# crash left behind (T-251), and the next sweep removes it.
ORPHAN_GRACE_SECONDS = 3600
ID_PATTERN = re.compile(r"^a_[0-9a-f]{12,32}$")
MAX_NAME_LENGTH = 255

# Plain files: any valid UTF-8 text, typed by extension (the bytes decide that it is text at all).
_TEXT_TYPES = {
    ".txt": "text/plain", ".md": "text/markdown", ".markdown": "text/markdown", ".csv": "text/csv",
    ".tsv": "text/tab-separated-values", ".json": "application/json", ".xml": "application/xml",
    ".yaml": "application/yaml", ".yml": "application/yaml", ".toml": "application/toml",
}
IMAGE_TYPES = ("image/jpeg", "image/png", "image/gif", "image/webp")


class UploadError(Exception):
    """An upload the backend refuses. ``status`` and ``code`` are the contract's; ``message`` is for a person."""

    status = 400
    code = "bad_request"

    def __init__(self, message: str):
        super().__init__(message)
        self.message = message


class AttachmentTooLarge(UploadError):
    status = 413
    code = "attachment_too_large"


class UnsupportedType(UploadError):
    status = 415
    code = "unsupported_type"


class BadUpload(UploadError):
    status = 400
    code = "bad_request"


class StorageFull(UploadError):
    """The folder of kept uploads is at its cap. 413, not 507: a 5xx is retried for ever by the phone, and what frees
    room is a file's 30 days running out, so this is told to Burooj plainly instead."""

    status = 413
    code = "storage_full"


def human_size(n: int) -> str:
    if n < 1024:
        return f"{n} bytes"
    if n < 1024 * 1024:
        return f"{n / 1024:.0f} KB"
    return f"{n / (1024 * 1024):g} MB"


@dataclass(frozen=True)
class Upload:
    """One file as it arrived: the client's name and declared type are only labels."""

    name: str
    declared_type: str
    data: bytes

    @property
    def sha256(self) -> str:
        return hashlib.sha256(self.data).hexdigest()


@dataclass(frozen=True)
class Stored:
    """A kept attachment. ``path`` is the bytes on disk; ``name`` is for display only."""

    id: str
    name: str
    type: str
    size: int
    sha256: str
    path: Path

    def public(self) -> dict[str, Any]:
        return {"id": self.id, "name": self.name, "type": self.type, "size": self.size, "sha256": self.sha256}


def clean_name(name: object) -> str:
    """A display name: no directories, no control or format characters, at most 255 characters."""
    if not isinstance(name, str):
        return ""
    base = name.replace("\\", "/").rsplit("/", 1)[-1]
    base = "".join(ch for ch in base if unicodedata.category(ch) not in {"Cc", "Cf"}).strip()
    if base in {"", ".", ".."}:
        return ""
    if len(base) > MAX_NAME_LENGTH:
        stem, dot, ext = base.rpartition(".")
        keep = f"{dot}{ext}" if stem and len(ext) <= 16 else ""
        base = base[: MAX_NAME_LENGTH - len(keep)] + keep
    return base


def _le(data: bytes, start: int, n: int) -> int:
    return int.from_bytes(data[start:start + n], "little")


def _jpeg_ok(data: bytes) -> bool:
    """Segments are walked to the start-of-frame, which must come before the scan and name a size."""
    i = 2
    while i + 4 <= len(data):
        if data[i] != 0xFF:
            return False
        while i < len(data) and data[i] == 0xFF:  # fill bytes
            i += 1
        if i >= len(data):  # fill bytes to the very end: no marker follows them
            return False
        marker = data[i]
        i += 1
        if marker in (0x01, 0xD8) or 0xD0 <= marker <= 0xD7:
            continue
        if marker in (0xD9, 0xDA) or i + 2 > len(data):  # end of image, or the scan, with no frame header before it
            return False
        length = int.from_bytes(data[i:i + 2], "big")
        if length < 2:
            return False
        if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):
            return length >= 8 and i + 7 <= len(data) and int.from_bytes(data[i + 3:i + 5], "big") > 0 \
                and int.from_bytes(data[i + 5:i + 7], "big") > 0
        i += length
    return False


def _png_ok(data: bytes) -> bool:
    return (len(data) >= 33 and data[12:16] == b"IHDR" and int.from_bytes(data[8:12], "big") == 13
            and 0 < int.from_bytes(data[16:20], "big") < 2**31 and 0 < int.from_bytes(data[20:24], "big") < 2**31)


def _gif_ok(data: bytes) -> bool:
    return len(data) >= 10 and _le(data, 6, 2) > 0 and _le(data, 8, 2) > 0


def _webp_ok(data: bytes) -> bool:
    if len(data) < 30 or data[8:12] != b"WEBP":
        return False
    kind = data[12:16]
    if kind == b"VP8X":  # the canvas: 24-bit width and height, each less one
        return True
    if kind == b"VP8L":  # lossless: a signature byte, then 14-bit width and height, each less one
        return data[20] == 0x2F
    if kind == b"VP8 ":  # lossy key frame: start code, then 14-bit width and height
        return data[23:26] == b"\x9d\x01\x2a" and _le(data, 26, 2) & 0x3FFF > 0 and _le(data, 28, 2) & 0x3FFF > 0
    return False


def _image_type(data: bytes) -> Optional[str]:
    try:
        return _image_type_unguarded(data)
    except Exception:  # a check that raises would be a 500, which the phone retries for ever: a file it can't read is not a photo
        logger.warning("cockpit: an image header check failed on an upload; it was refused as not a photo")
        return None


def _image_type_unguarded(data: bytes) -> Optional[str]:
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg" if _jpeg_ok(data) else None
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png" if _png_ok(data) else None
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif" if _gif_ok(data) else None
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp" if _webp_ok(data) else None
    return None


def classify(name: str, data: bytes) -> str:
    """The type of ``data``, from its bytes; raises :class:`UnsupportedType` for anything not offered."""
    image = _image_type(data)
    if image:
        return image
    if data.startswith(b"%PDF-") and b"%%EOF" in data[-1024:]:
        return "application/pdf"
    if data and b"\x00" not in data:
        try:
            data.decode("utf-8")
        except UnicodeDecodeError:
            pass
        else:
            return _TEXT_TYPES.get(os.path.splitext(name)[1].lower(), "text/plain")
    raise UnsupportedType(
        "Radio can send photos (JPEG, PNG, WebP or GIF), PDFs and plain text files. That file is none of those.")


class AttachmentStore:
    def __init__(self, root: Path, *, retention_days: int = RETENTION_DAYS, max_bytes: int = MAX_ATTACHMENT_BYTES,
                 max_count: int = MAX_ATTACHMENTS, max_total_bytes: int = MAX_UPLOAD_BYTES,
                 new_id: Optional[Callable[[], str]] = None, clock: Callable[[], float] = time.time,
                 own_root: bool = True, max_disk_bytes: int = MAX_DISK_BYTES):
        self.root = Path(root)
        self.own_root = own_root  # False for a configured folder: its own mode is left as it is
        self.retention_days = retention_days
        self.max_bytes = max_bytes
        self.max_count = max_count
        self.max_total_bytes = max_total_bytes
        self.max_disk_bytes = max_disk_bytes
        self._new_id = new_id or (lambda: "a_" + secrets.token_hex(8))
        self._clock = clock
        self._room = threading.Lock()  # the cap's check and the writes that follow it are one step

    # Checking --------------------------------------------------------------------------------------

    def too_large(self) -> AttachmentTooLarge:
        return AttachmentTooLarge(
            f"Each attachment can be up to {human_size(self.max_bytes)}, "
            f"and a message up to {human_size(self.max_total_bytes)} in all.")

    def too_many(self) -> BadUpload:
        return BadUpload(f"A message can carry up to {self.max_count} attachments.")

    def check(self, uploads: list[Upload]) -> list[str]:
        """The type of each upload, or the first reason one is refused. Nothing is written."""
        if len(uploads) > self.max_count:
            raise self.too_many()
        if sum(len(u.data) for u in uploads) > self.max_total_bytes or any(len(u.data) > self.max_bytes for u in uploads):
            raise self.too_large()
        return [classify(u.name, u.data) for u in uploads]

    # Keeping ---------------------------------------------------------------------------------------

    def save(self, bot: str, uploads: list[Upload], types: list[str]) -> list[Stored]:
        """Blocking. Writes each file and its note, owner-only; on any failure removes what it wrote."""
        with self._room:  # the cap's check and the writes after it are one step, or two uploads could both take the last room
            return self._save(bot, uploads, types)

    def _save(self, bot: str, uploads: list[Upload], types: list[str]) -> list[Stored]:
        self._ensure_root()
        if self._disk_used() + sum(len(u.data) for u in uploads) > self.max_disk_bytes:
            logger.warning("cockpit: the uploads folder is at its cap; an upload was refused")
            raise StorageFull("The server's folder for attachments is full, so this can't be sent right now. "
                              "Try again later.")
        stored: list[Stored] = []
        try:
            for upload, type_ in zip(uploads, types):
                attachment_id = self._new_id()
                path = self.root / attachment_id
                name = clean_name(upload.name) or "attachment"
                item = Stored(attachment_id, name, type_, len(upload.data), upload.sha256, path)
                self._write_private(path, upload.data)
                stored.append(item)
                note = {"id": item.id, "bot": bot, "name": name, "type": type_, "size": item.size,
                        "sha256": item.sha256, "at": self._clock()}
                self._write_private(self._note(attachment_id), json.dumps(note).encode("utf-8"))
        except BaseException:
            self.discard(stored)
            raise
        return stored

    def discard(self, stored: list[Stored]) -> None:
        for item in stored:
            for path in (item.path, self._note(item.id)):
                try:
                    path.unlink()
                except FileNotFoundError:
                    pass
                except OSError:
                    logger.warning("cockpit: could not remove an upload that was never delivered")

    def find(self, bot: str, attachment_id: str) -> Optional[tuple[Path, dict[str, Any]]]:
        """The bytes and note of ``attachment_id`` when it was sent to ``bot`` and is still kept."""
        if not ID_PATTERN.fullmatch(attachment_id or ""):
            return None
        try:
            note = json.loads(self._note(attachment_id).read_text("utf-8"))
        except (OSError, ValueError):
            return None
        path = self.root / attachment_id
        if not isinstance(note, dict) or note.get("bot") != bot or not path.is_file():
            return None
        return path, note

    def purge(self, now: Optional[float] = None) -> int:
        """Blocking. Deletes every attachment older than the retention period; returns how many."""
        if not self.root.is_dir():
            return 0
        now = self._clock() if now is None else now
        cutoff = now - self.retention_days * 86400
        removed = 0
        for note_path in self.root.glob("a_*.json"):
            attachment_id = note_path.stem
            if not ID_PATTERN.fullmatch(attachment_id) or not self._is_regular_file(note_path):
                continue
            try:
                at = float(json.loads(note_path.read_text("utf-8")).get("at"))
            except (OSError, ValueError, TypeError, AttributeError):
                try:
                    at = note_path.stat().st_mtime
                except OSError:
                    continue
            if at > cutoff:
                continue
            for path in (self.root / attachment_id, note_path):
                if not self._is_regular_file(path):
                    continue
                try:
                    path.unlink()
                except FileNotFoundError:
                    pass
                except OSError:
                    logger.warning("cockpit: could not remove an expired upload")
            removed += 1
        removed += self._purge_orphans(now)
        if removed:
            logger.info("cockpit: removed %d expired or partial upload(s)", removed)
        return removed

    def _purge_orphans(self, now: float) -> int:
        """Removes what a crash left (T-251): bytes with no note, or a note with no bytes, once older than the grace."""
        removed = 0
        for path in self.root.glob("a_*"):
            stem = path.stem if path.suffix == ".json" else path.name
            if not ID_PATTERN.fullmatch(stem) or not self._is_regular_file(path):
                continue
            partner = (self.root / stem) if path.suffix == ".json" else self._note(stem)
            if partner.exists() or partner.is_symlink():
                continue
            try:
                if now - path.lstat().st_mtime < ORPHAN_GRACE_SECONDS:
                    continue
                path.unlink()
                removed += 1
            except FileNotFoundError:
                pass
            except OSError:
                logger.warning("cockpit: could not remove a partial upload")
        return removed

    @staticmethod
    def _is_regular_file(path: Path) -> bool:
        try:
            return stat.S_ISREG(path.lstat().st_mode)
        except OSError:
            return False

    # Disk ------------------------------------------------------------------------------------------

    def _disk_used(self) -> int:
        total = 0
        for path in self.root.iterdir():
            if path.suffix == ".json" and ID_PATTERN.fullmatch(path.stem):
                continue  # the note exemption applies only to attachment metadata
            try:
                entry = path.lstat()
            except OSError:
                continue
            if stat.S_ISREG(entry.st_mode):
                total += entry.st_size
        return total

    def _note(self, attachment_id: str) -> Path:
        return self.root / f"{attachment_id}.json"

    def _ensure_root(self) -> None:
        private.make_dir(self.root)
        if self.own_root:
            private.tighten_dir(self.root)

    @staticmethod
    def _write_private(path: Path, data: bytes) -> None:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
