"""The newest Radio build, as the plugin serves it to the app's updater (T-235).

A directory (``<plugin data>/app/``) holds ``latest.json`` and the APK it describes
(``radio-<version_code>-<sha256 prefix>.apk``: the checksum is in the name, so a rebuild with the same
version code is a different file and replacing the build is one atomic swap of ``latest.json``). ``publish`` fills it; the server reads it. This module imports
nothing from Hermes Agent or aiohttp, so the publish step runs from a plain checkout.

Command line (plugin/publish-app.sh wraps this and reads the version out of the APK):

    python3 -m cockpit.appbuild [--dir DIR] publish --apk FILE --version-code N --version-name NAME \
        --sha SHA --summary TEXT [--force]
    python3 -m cockpit.appbuild [--dir DIR] show
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile
from pathlib import Path
from typing import Any, Callable, Optional

from . import private
from .contract import CONTRACT_VERSION, now_iso

LATEST = "latest.json"
_SHA_RE = re.compile(r"^[0-9a-f]{40}$")
_CHUNK = 1 << 20


class PublishError(ValueError):
    """The build can't be published; the message says why, in words for the person running it."""


def default_dir() -> Path:
    return Path.home() / ".hermes" / "plugin-data" / "cockpit" / "app"


def apk_name(version_code: int, sha256: str) -> str:
    return f"radio-{int(version_code)}-{sha256[:16]}.apk"


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        while chunk := fh.read(_CHUNK):
            digest.update(chunk)
    return digest.hexdigest()


def read_latest(directory: Optional[Path]) -> Optional[dict[str, Any]]:
    """The published metadata, or None when nothing is published or it can't be read."""
    if directory is None:
        return None
    try:
        data = json.loads((Path(directory) / LATEST).read_text("utf-8"))
    except (FileNotFoundError, ValueError, OSError):
        return None
    return data if isinstance(data, dict) else None


def servable(directory: Optional[Path]) -> Optional[tuple[dict[str, Any], Path]]:
    """The metadata and the APK path, only when the APK is there and is the size the metadata says.
    A publish that was interrupted, or a file changed by hand, is therefore never offered."""
    latest = read_latest(directory)
    if latest is None or directory is None:
        return None
    try:
        apk = Path(directory) / apk_name(int(latest["version_code"]), str(latest["sha256"]))
        if apk.stat().st_size != int(latest["size"]):
            return None
    except (KeyError, TypeError, ValueError, OSError):
        return None
    return latest, apk


def _write_atomic(path: Path, text: str) -> None:
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(text)
        os.chmod(tmp, private.FILE_MODE)
        os.replace(tmp, path)
    except BaseException:
        Path(tmp).unlink(missing_ok=True)
        raise


def publish(directory: Path, apk: Path, *, version_code: int, version_name: str, sha: str, summary: str,
            force: bool = False, clock: Callable[[], str] = now_iso) -> dict[str, Any]:
    """Make ``apk`` the build the plugin serves. The APK is copied in under a name that carries its checksum
    and the metadata replaced last, atomically: a request sees either the old build, whole, or the new one,
    whole, even when the new build has the same version code as the old."""
    directory, apk = Path(directory), Path(apk)
    if not apk.is_file():
        raise PublishError(f"{apk} is not a file")
    if version_code < 1:
        raise PublishError("the version code must be a positive number")
    if not _SHA_RE.fullmatch(sha):
        raise PublishError("the SHA must be a full 40-character git commit id, in lower case")
    if sha[:7] not in version_name:
        raise PublishError(f"the version name {version_name!r} does not carry the commit's short SHA ({sha[:7]}); "
                           "the APK was built from another commit")
    summary = " ".join(summary.split())
    if not summary:
        raise PublishError("a one-line summary is required")
    earlier = read_latest(directory)
    if earlier is not None and not force:
        try:
            current = int(earlier["version_code"])
        except (KeyError, TypeError, ValueError):
            current = 0
        if version_code < current:
            raise PublishError(f"version {version_code} is older than the published {current}; "
                               "phones would never be offered it. Use --force to roll back on purpose")
    private.make_dir(directory)
    digest = sha256_of(apk)
    target = directory / apk_name(version_code, digest)
    staging = directory / f".{target.name}.part"
    shutil.copyfile(apk, staging)
    private.tighten_file(staging)
    if sha256_of(staging) != digest:
        staging.unlink(missing_ok=True)
        raise PublishError(f"{apk} changed while it was being copied; publish it again")
    os.replace(staging, target)
    latest = {
        "contract": CONTRACT_VERSION,
        "version_code": version_code,
        "version_name": version_name,
        "sha": sha,
        "sha256": digest,
        "size": target.stat().st_size,
        "summary": summary,
        "published_at": clock(),
    }
    _write_atomic(directory / LATEST, json.dumps(latest, indent=2) + "\n")
    # Only the published build is kept. A phone mid-download keeps its open file; it checks sha256 anyway.
    for old in [*directory.glob("radio-*.apk"), *directory.glob(".radio-*.apk.part")]:
        if old != target:
            old.unlink(missing_ok=True)
    return latest


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(prog="cockpit.appbuild", description="The build Radio's updater is offered")
    parser.add_argument("--dir", type=Path, default=default_dir(), help="where builds are kept (default: the plugin's data directory)")
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("publish")
    p.add_argument("--apk", required=True, type=Path)
    p.add_argument("--version-code", required=True, type=int)
    p.add_argument("--version-name", required=True)
    p.add_argument("--sha", required=True)
    p.add_argument("--summary", required=True)
    p.add_argument("--force", action="store_true", help="publish a version older than the current one")
    sub.add_parser("show")
    args = parser.parse_args(argv)
    if args.command == "show":
        latest = read_latest(args.dir)
        if latest is None:
            print(f"nothing published in {args.dir}")
            return 1
        print(json.dumps(latest, indent=2))
        return 0
    try:
        latest = publish(args.dir, args.apk, version_code=args.version_code, version_name=args.version_name,
                         sha=args.sha, summary=args.summary, force=args.force)
    except PublishError as exc:
        print(f"not published: {exc}", file=sys.stderr)
        return 2
    print(f"published {latest['version_name']} (version code {latest['version_code']}, "
          f"{latest['size']} bytes, sha256 {latest['sha256'][:12]}…) to {args.dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
