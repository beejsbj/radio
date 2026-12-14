"""One place that makes the plugin's data private (T-257): folders 700, files 600, whatever the umask.

The plugin keeps Burooj's conversations, his device keys, what he attaches and what he says in feedback
under ``~/.hermes/plugin-data/cockpit``. Only the gateway's own user reads or writes it, so no one else
on the machine may. A process umask can only *narrow* a mode that is asked for, so creating with 700 and
600 is enough for what the plugin makes itself; the helpers here cover what it does not: a folder made
by someone else (Hermes Agent makes the data folder, with the umask), and the files SQLite makes.

``plugin/tighten-data.sh`` (run by ``install.sh``) does the same for what is already on disk.
"""

from __future__ import annotations

import errno
import os
import stat
from pathlib import Path
from typing import Union

DIR_MODE = 0o700
FILE_MODE = 0o600

# What SQLite keeps beside a database. It gives each the database file's own mode when it makes it, so a
# 600 database gets 600 side files; they are tightened here too, for a database that began as 644.
SQLITE_SIDE_FILES = ("-wal", "-shm", "-journal")


def make_dir(path: Union[str, Path]) -> Path:
    """Create ``path`` and any missing folders above it, each 700. A folder that exists is left as it is."""
    path = Path(path)
    missing = []
    probe = path
    while not probe.exists() and probe != probe.parent:
        missing.append(probe)
        probe = probe.parent
    for folder in reversed(missing):
        try:
            os.mkdir(folder, DIR_MODE)
        except FileExistsError:
            continue  # made meanwhile by another thread: its mode is not ours to change
        os.chmod(folder, DIR_MODE)  # the mode given to mkdir is narrowed by the umask, never widened
    return path


def tighten_dir(path: Union[str, Path]) -> None:
    """Make an existing folder of ours 700: the data folder, which Hermes Agent makes with the umask."""
    path = Path(path)
    if path.is_dir():
        _chmod(path, DIR_MODE)


def make_file(path: Union[str, Path]) -> Path:
    """Create ``path`` empty with mode 600 if it is not there; if it is, make it 600. Never truncates.
    Raises ``OSError`` (ELOOP) when ``path`` is a symbolic link, dangling or not."""
    path = Path(path)
    if path.is_symlink():
        # Whoever opens the file next (SQLite, say) would follow the link and write outside the data folder, with
        # the umask's mode. Only the plugin's own user could have made the link; failing loudly is the safe answer.
        raise OSError(errno.ELOOP, "a data file is a symbolic link; Radio will not open its data through one")
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, FILE_MODE)  # ELOOP if it became a link just now
    os.close(fd)
    _chmod(path, FILE_MODE)
    return path


def tighten_file(path: Union[str, Path]) -> None:
    """Make an existing file of ours 600, unless it is a symlink (then it, and what it points at, are left)."""
    _chmod(Path(path), FILE_MODE)


def tighten_sqlite(path: Union[str, Path]) -> None:
    """Make a SQLite database file and whichever of its side files exist 600."""
    base = str(path)
    for name in (base, *(base + suffix for suffix in SQLITE_SIDE_FILES)):
        if os.path.lexists(name):
            _chmod(Path(name), FILE_MODE)


def _chmod(path: Path, mode: int) -> None:
    """Set ``path``'s mode, unless it is a symlink: a link inside the data folder may point at a file that
    is not ours to change, and ``chmod`` would follow it (Linux cannot chmod a link itself)."""
    # shortcut: lstat then chmod can race a swap to a link (~/.hermes is 700, admin has no other members); upgrade to O_NOFOLLOW + fchmod if anyone else can write here.
    found = os.lstat(path)
    if not stat.S_ISLNK(found.st_mode) and stat.S_IMODE(found.st_mode) != mode:
        os.chmod(path, mode)
