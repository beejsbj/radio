"""Attachments Burooj sends with a message (T-223): what is accepted, where it is kept, and for how long.

Self-contained on purpose: this module imports nothing from Hermes Agent and nothing else from the
plugin, so the HTTP surface and the adapter can each take it in with a few lines.

What is accepted: photos (JPEG, PNG, WebP, GIF), PDFs, and plain text files, up to ``MAX_ATTACHMENTS``
to a message and ``MAX_ATTACHMENT_BYTES`` each. A file is typed by its **bytes**, never by the type
or name the client declares: a file picker often says ``application/octet-stream``, and a file that
claims to be a photo and isn't one is refused. Anything else is refused with ``unsupported_type``.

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
RETENTION_DAYS = 30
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


def _image_type(data: bytes) -> Optional[str]:
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    return None


def classify(name: str, data: bytes) -> str:
    """The type of ``data``, from its bytes; raises :class:`UnsupportedType` for anything not offered."""
    image = _image_type(data)
    if image:
        return image
    if data and b"%PDF-" in data[:1024]:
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
                 own_root: bool = True):
        self.root = Path(root)
        self.own_root = own_root  # False for a configured folder: its own mode is left as it is
        self.retention_days = retention_days
        self.max_bytes = max_bytes
        self.max_count = max_count
        self.max_total_bytes = max_total_bytes
        self._new_id = new_id or (lambda: "a_" + secrets.token_hex(8))
        self._clock = clock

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
        self._ensure_root()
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
        if not ID_PATTERN.match(attachment_id or ""):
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
            try:
                at = float(json.loads(note_path.read_text("utf-8")).get("at"))
            except (OSError, ValueError, TypeError, AttributeError):
                try:
                    at = note_path.stat().st_mtime
                except OSError:
                    continue
            if at > cutoff:
                continue
            for path in (self.root / note_path.stem, note_path):
                try:
                    path.unlink()
                except FileNotFoundError:
                    pass
                except OSError:
                    logger.warning("cockpit: could not remove an expired upload")
            removed += 1
        if removed:
            logger.info("cockpit: removed %d expired upload(s)", removed)
        return removed

    # Disk ------------------------------------------------------------------------------------------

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
