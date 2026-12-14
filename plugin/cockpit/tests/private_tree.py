"""Shared by the private-data tests (T-257): a umask like bjslab's shell, and a walk that reports modes."""

from __future__ import annotations

import os
import stat
from pathlib import Path

import pytest


@pytest.fixture
def umask022():
    """A process umask that lets a plain ``open`` or ``mkdir`` make 644 files and 755 folders: the
    case the plugin must not leave readable."""
    old = os.umask(0o022)
    try:
        yield
    finally:
        os.umask(old)


def modes(root: Path) -> dict[str, int]:
    """Every folder and file under ``root`` (and ``root`` itself, as ``.``), mapped to its mode bits."""
    found = {".": stat.S_IMODE(os.stat(root).st_mode)}
    for path in sorted(Path(root).rglob("*")):
        if not path.is_symlink():
            found[str(path.relative_to(root))] = stat.S_IMODE(os.stat(path).st_mode)
    return found


def not_private(root: Path, *, root_too: bool = True) -> dict[str, str]:
    """Everything under ``root`` that is not 700 (a folder) or 600 (a file), by name, as octal. ``root``
    itself is ``.``; ``root_too=False`` leaves it out (a store does not own the folder it is given)."""
    return {name: oct(mode) for name, mode in modes(root).items()
            if (root_too or name != ".") and mode != (0o700 if (Path(root) / name).is_dir() else 0o600)}
