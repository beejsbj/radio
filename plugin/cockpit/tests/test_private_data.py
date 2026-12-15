"""The plugin's data is private to the gateway's user (T-257): folders 700 and files 600, whatever the
process umask, for every store the plugin writes under its data folder, SQLite's side files included.

These run without Hermes Agent, store by store. ``test_private_data_hermes.py`` starts the adapter itself."""

from __future__ import annotations

import asyncio
import errno
import os
import sqlite3
import stat
import subprocess
import textwrap
from pathlib import Path

import pytest

from cockpit import appbuild, contract, feedback, private
from cockpit.attachments import AttachmentStore, Upload
from cockpit.history import MessageLog
from cockpit.keys import DeviceKeyStore
from cockpit.push import PushRegistry

from .private_tree import modes, not_private, umask022  # noqa: F401
from .test_feedback import TAP

PLUGIN_DIR = Path(__file__).resolve().parents[2]
SHA = "4ea73ca1b2c3d4e5f60718293a4b5c6d7e8f9012"


def _data_folder(tmp_path: Path) -> Path:
    """What Hermes Agent's ``plugin_data_dir`` leaves under umask 022: an empty folder, mode 755."""
    folder = tmp_path / "plugin-data" / "cockpit"
    folder.mkdir(parents=True)
    assert stat.S_IMODE(folder.stat().st_mode) == 0o755
    return folder


def _write_one_message(log: MessageLog) -> None:
    """A real history write: a complete event, and a read that waits for the queued write and finds it."""
    log.record(contract.envelope(1, contract.MESSAGE_USER, "otto", {
        "message_id": "c1", "client_message_id": "c1", "text": "hello", "kind": "text"}, at="2026-12-14T00:00:00.000Z"))
    assert asyncio.run(log.user_message("otto", "c1"))["text"] == "hello"  # the row landed; the write did not fail


def write_one_of_each(data: Path) -> None:
    """Every kind of file the plugin writes under its data folder, through the stores themselves."""
    keys = DeviceKeyStore(data / "devices.json")
    key = keys.issue("radio-test")
    PushRegistry(data / "push.json").register("radio-test", "https://ntfy.example/up", "p", "a", "0" * 64)
    log = MessageLog(data / "history.db")
    try:
        _write_one_message(log)
        assert (data / "history.db-wal").exists()  # not vacuous: the side files are there to be checked
        AttachmentStore(data / "uploads").save("otto", [Upload("a.txt", "text/plain", b"hi")], ["text/plain"])
        feedback.FeedbackStore(data / "feedback").save(feedback.validate(TAP), "radio-test")
        apk = data.parent / "in.apk"
        apk.write_bytes(b"PK\x03\x04 pretend")
        appbuild.publish(data / "app", apk, version_code=238, version_name="0.1.238+4ea73ca", sha=SHA, summary="s")
        assert key  # silence the unused name: issuing wrote devices.json
    finally:
        log.close()


def test_every_store_makes_private_folders_and_files_whatever_the_umask(tmp_path, umask022):
    data = _data_folder(tmp_path)

    write_one_of_each(data)

    found = modes(data)
    for name in ("devices.json", "push.json", "history.db", "uploads", "feedback", "app", "app/latest.json"):
        assert name in found, f"{name} was not written: {sorted(found)}"
    assert any(n.startswith("app/radio-") and n.endswith(".apk") for n in found)
    assert any(n.startswith("uploads/a_") for n in found)
    assert any(n.startswith("feedback/") and n.endswith(".json") for n in found)
    assert not_private(data, root_too=False) == {}  # the adapter tightens the folder it is given


def test_sqlite_side_files_are_private_while_the_database_is_open(tmp_path, umask022):
    data = _data_folder(tmp_path)
    log = MessageLog(data / "history.db")
    try:
        _write_one_message(log)
        names = {p.name for p in data.iterdir()}
        assert {"history.db", "history.db-wal", "history.db-shm"} <= names
        assert not_private(data, root_too=False) == {}  # the adapter tightens the folder it is given
    finally:
        log.close()


def test_a_data_folder_the_plugin_creates_is_700_and_so_are_the_ones_above_it_that_it_made(tmp_path, umask022):
    root = tmp_path / "fresh" / "plugin-data" / "cockpit"  # none of it exists yet

    DeviceKeyStore(root / "devices.json").issue("radio-test")

    assert not_private(tmp_path / "fresh") == {}


def test_an_existing_history_file_is_tightened_when_the_plugin_opens_it(tmp_path, umask022):
    """The deployed file is 644. Opening it must not leave it so, even before install.sh has run."""
    data = _data_folder(tmp_path)
    MessageLog(data / "history.db").close()
    for path in data.iterdir():
        os.chmod(path, 0o644)

    log = MessageLog(data / "history.db")
    try:
        assert not_private(data, root_too=False) == {}  # the adapter tightens the folder it is given
    finally:
        log.close()


# The tightening step of plugin/install.sh (T-257) -------------------------------------------------

def _tighten(folder: Path) -> subprocess.CompletedProcess:
    return subprocess.run(["bash", str(PLUGIN_DIR / "tighten-data.sh"), str(folder)],
                          capture_output=True, text=True, check=False)


def _loose_tree(root: Path) -> dict[str, bytes]:
    """A data folder the way the live one is: 775 folders, 644 files, one file already 600."""
    contents = {"history.db": b"\x00sqlite\x00", "history.db-wal": b"", "history.db-shm": b"shm" * 100,
                "devices.json": b'{"devices": []}\n', "uploads/a_1": b"png", "uploads/a_1.json": b"{}",
                "feedback/2026-12-13/fb_1.json": b'{"x": 1}', "app/latest.json": b"{}", "app/radio-1.apk": b"PK" * 50,
                "app-archive/v18/radio.apk": b"PK"}
    for name, body in contents.items():
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(body)
        os.chmod(path, 0o600 if name == "devices.json" else 0o644)
    for folder in [root, *[p for p in root.rglob("*") if p.is_dir()]]:
        os.chmod(folder, 0o775)
    return contents


def test_install_tightening_makes_folders_700_and_files_600_and_changes_no_content(tmp_path):
    folder = tmp_path / "plugin-data" / "cockpit"
    contents = _loose_tree(folder)
    sibling = tmp_path / "plugin-data" / "journal"  # another plugin's data: not ours to touch
    sibling.mkdir()
    (sibling / "notes.json").write_text("{}")
    os.chmod(sibling, 0o775)
    os.chmod(sibling / "notes.json", 0o644)
    before = {name: (folder / name).read_bytes() for name in contents}
    mtimes = {name: (folder / name).stat().st_mtime_ns for name in contents}
    owners = {name: (folder / name).stat().st_uid for name in contents}

    done = _tighten(folder)

    assert done.returncode == 0, done.stderr
    assert not_private(folder) == {}
    assert {name: (folder / name).read_bytes() for name in contents} == before == contents
    assert {name: (folder / name).stat().st_mtime_ns for name in contents} == mtimes
    assert {name: (folder / name).stat().st_uid for name in contents} == owners
    # Nothing outside the folder changed: not the folder above it, not a sibling plugin's data.
    assert stat.S_IMODE((tmp_path / "plugin-data").stat().st_mode) != 0o700
    assert stat.S_IMODE(sibling.stat().st_mode) == 0o775
    assert stat.S_IMODE((sibling / "notes.json").stat().st_mode) == 0o644


def test_install_tightening_follows_no_symlink_and_leaves_what_a_link_points_at(tmp_path):
    folder = tmp_path / "cockpit"
    folder.mkdir()
    outside = tmp_path / "elsewhere"
    outside.mkdir()
    (outside / "keep.txt").write_text("x")
    os.chmod(outside, 0o755)
    os.chmod(outside / "keep.txt", 0o644)
    (folder / "link").symlink_to(outside)
    (folder / "file-link").symlink_to(outside / "keep.txt")

    assert _tighten(folder).returncode == 0

    assert stat.S_IMODE(outside.stat().st_mode) == 0o755
    assert stat.S_IMODE((outside / "keep.txt").stat().st_mode) == 0o644


def test_install_tightening_skips_a_data_folder_that_does_not_exist_yet(tmp_path):
    done = _tighten(tmp_path / "plugin-data" / "cockpit")

    assert done.returncode == 0 and not (tmp_path / "plugin-data").exists()


def test_install_tightening_refuses_a_data_folder_that_is_a_link(tmp_path):
    real = tmp_path / "real"
    real.mkdir()
    os.chmod(real, 0o755)
    (tmp_path / "cockpit").symlink_to(real)

    done = _tighten(tmp_path / "cockpit")

    assert done.returncode != 0 and "symlink" in done.stderr
    assert stat.S_IMODE(real.stat().st_mode) == 0o755


def test_install_sh_runs_the_tightening_step_on_the_data_folder_under_hermes_home():
    text = (PLUGIN_DIR / "install.sh").read_text()
    assert 'tighten-data.sh" "$hermes_home/plugin-data/cockpit"' in text


# tighten_sqlite is what makes a database's side files private (T-257, round 2) -----------------------

def test_tighten_sqlite_makes_side_files_that_already_exist_private(tmp_path, umask022):
    """Closing the last connection in WAL mode deletes -wal and -shm, so a reopen alone would not show
    whether anything tightens them. A second connection keeps them across the reopen, at 644."""
    data = _data_folder(tmp_path)
    first = MessageLog(data / "history.db")
    _write_one_message(first)
    holder = sqlite3.connect(str(data / "history.db"))
    try:
        holder.execute("SELECT count(*) FROM messages").fetchone()
        for name in ("history.db", "history.db-wal", "history.db-shm"):
            os.chmod(data / name, 0o644)
        first.close()  # the holder keeps the side files in place
        assert (data / "history.db-wal").exists() and (data / "history.db-shm").exists()

        second = MessageLog(data / "history.db")
        try:
            assert not_private(data, root_too=False) == {}
        finally:
            second.close()
    finally:
        holder.close()


# A link is never followed (T-257, round 2) -------------------------------------------------------

def _outside_file(tmp_path: Path) -> Path:
    outside = tmp_path / "outside.txt"
    outside.write_text("not ours")
    os.chmod(outside, 0o644)
    return outside


def test_make_file_refuses_a_link_and_leaves_the_file_it_points_at_alone(tmp_path):
    outside = _outside_file(tmp_path)
    (tmp_path / "link").symlink_to(outside)

    with pytest.raises(OSError) as refused:
        private.make_file(tmp_path / "link")

    assert refused.value.errno == errno.ELOOP and stat.S_IMODE(outside.stat().st_mode) == 0o644


def test_tighten_sqlite_leaves_files_that_links_point_at_alone(tmp_path):
    outside = _outside_file(tmp_path)
    for suffix in ("", "-wal", "-shm", "-journal"):
        (tmp_path / f"history.db{suffix}").symlink_to(outside)

    private.tighten_sqlite(tmp_path / "history.db")

    assert stat.S_IMODE(outside.stat().st_mode) == 0o644


def test_tighten_dir_leaves_a_folder_a_link_points_at_alone(tmp_path):
    outside = tmp_path / "outside"
    outside.mkdir()
    os.chmod(outside, 0o755)
    (tmp_path / "link").symlink_to(outside)

    private.tighten_dir(tmp_path / "link")

    assert stat.S_IMODE(outside.stat().st_mode) == 0o755


def test_a_history_database_that_is_a_link_is_refused_and_its_target_left_alone(tmp_path, umask022):
    data = _data_folder(tmp_path)
    real = tmp_path / "real.db"
    sqlite3.connect(str(real)).close()
    os.chmod(real, 0o644)
    (data / "history.db").symlink_to(real)

    with pytest.raises(OSError, match="symbolic link"):
        MessageLog(data / "history.db")

    assert stat.S_IMODE(real.stat().st_mode) == 0o644 and sorted(p.name for p in data.iterdir()) == ["history.db"]


def test_a_history_database_that_is_a_dangling_link_creates_nothing_at_its_target(tmp_path, umask022):
    """SQLite would follow the link and make the target with the umask's mode (644): the caller must refuse."""
    data = _data_folder(tmp_path)
    target = tmp_path / "elsewhere" / "history.db"
    target.parent.mkdir()
    (data / "history.db").symlink_to(target)

    with pytest.raises(OSError, match="symbolic link"):
        MessageLog(data / "history.db")

    assert list(target.parent.iterdir()) == []


def test_a_history_database_opened_normally_under_umask_022_is_600_with_600_side_files(tmp_path, umask022):
    """The real files' modes, not make_file's: the database, -wal and -shm of a MessageLog that has written."""
    data = _data_folder(tmp_path)
    log = MessageLog(data / "history.db")
    try:
        _write_one_message(log)
        for name in ("history.db", "history.db-wal", "history.db-shm"):
            assert stat.S_IMODE((data / name).stat().st_mode) == 0o600, name
    finally:
        log.close()


# The tightening script's edges (T-257, round 2) --------------------------------------------------

def _stub_chmod(tmp_path: Path, body: str) -> dict[str, str]:
    """An environment whose first ``chmod`` is a stub, to make a chmod fail the way a real one can."""
    bin_dir = tmp_path / "stub-bin"
    bin_dir.mkdir()
    stub = bin_dir / "chmod"
    stub.write_text("#!/usr/bin/env bash\nREAL=$(PATH=\"${STUB_REAL_PATH}\" command -v chmod)\n" + textwrap.dedent(body))
    stub.chmod(0o755)
    return {**os.environ, "STUB_REAL_PATH": os.environ["PATH"], "PATH": f"{bin_dir}:{os.environ['PATH']}"}


def _run_tighten(folder, env=None) -> subprocess.CompletedProcess:
    return subprocess.run(["bash", str(PLUGIN_DIR / "tighten-data.sh"), str(folder)],
                          capture_output=True, text=True, check=False, env=env)


def test_install_tightening_refuses_a_link_named_with_a_trailing_slash(tmp_path):
    real = tmp_path / "real"
    real.mkdir()
    os.chmod(real, 0o755)
    (real / "f").write_text("x")
    os.chmod(real / "f", 0o644)
    (tmp_path / "cockpit").symlink_to(real)

    for spelling in (f"{tmp_path}/cockpit/", f"{tmp_path}/cockpit//", f"{tmp_path}/cockpit/.", f"{tmp_path}/cockpit/./",
                     f"{tmp_path}/cockpit/./.", f"{tmp_path}/cockpit/.."):
        done = _run_tighten(spelling)
        assert done.returncode != 0 and ("symlink" in done.stderr or "parent folder" in done.stderr), spelling

    assert stat.S_IMODE(real.stat().st_mode) == 0o755 and stat.S_IMODE((real / "f").stat().st_mode) == 0o644


def test_install_tightening_accepts_a_real_folder_with_a_trailing_slash(tmp_path):
    folder = tmp_path / "cockpit"
    _loose_tree(folder)

    assert _run_tighten(f"{folder}/").returncode == 0
    assert not_private(folder) == {}


def test_install_tightening_skips_a_file_that_vanishes_between_find_and_chmod(tmp_path):
    folder = tmp_path / "cockpit"
    contents = _loose_tree(folder)
    victim = folder / "uploads" / "a_1"
    env = _stub_chmod(tmp_path, f'''
        status=0
        args=()
        for a in "$@"; do
          if [ "$a" = "{victim}" ]; then rm -f "$a"; echo "chmod: cannot access '$a': No such file or directory" >&2; status=1; else args+=("$a"); fi
        done
        [ "${{#args[@]}}" -gt 0 ] && "$REAL" "${{args[@]}}" || true
        exit $status
    ''')

    done = _run_tighten(folder, env)

    assert done.returncode == 0, done.stderr
    assert not victim.exists()
    others = {n for n in contents if n != "uploads/a_1"}
    assert {n for n in others if (folder / n).exists()} == others
    assert not_private(folder) == {}


def test_install_tightening_goes_on_past_an_unreadable_folder_and_opens_it_up(tmp_path):
    folder = tmp_path / "cockpit"
    contents = _loose_tree(folder)
    os.chmod(folder / "feedback" / "2026-12-13", 0o000)
    os.chmod(folder / "feedback", 0o000)
    try:
        done = _run_tighten(folder)

        assert done.returncode == 0, done.stderr
        assert not_private(folder) == {}
        assert (folder / "feedback" / "2026-12-13" / "fb_1.json").read_bytes() == contents["feedback/2026-12-13/fb_1.json"]
    finally:
        for p in (folder / "feedback", folder / "feedback" / "2026-12-13"):
            os.chmod(p, 0o700)


def test_install_tightening_tightens_the_rest_and_fails_when_a_file_cannot_be_changed(tmp_path):
    folder = tmp_path / "cockpit"
    _loose_tree(folder)
    stubborn = folder / "history.db"
    env = _stub_chmod(tmp_path, f'''
        status=0
        args=()
        for a in "$@"; do
          if [ "$a" = "{stubborn}" ]; then echo "chmod: changing permissions of '$a': Operation not permitted" >&2; status=1; else args+=("$a"); fi
        done
        [ "${{#args[@]}}" -gt 0 ] && "$REAL" "${{args[@]}}" || true
        exit $status
    ''')

    done = _run_tighten(folder, env)

    assert done.returncode != 0 and str(stubborn) in done.stderr
    assert not_private(folder) == {str(stubborn.relative_to(folder)): "0o644"}  # everything else was tightened


def test_install_sh_tightens_after_the_new_code_is_in_place_and_reports_its_failure():
    text = (PLUGIN_DIR / "install.sh").read_text()
    call = text.index("tighten-data.sh\" \"$hermes_home/plugin-data/cockpit\"")
    assert text.index("rsync -a --delete") < call
    assert text.rindex("INSTALLED_FROM") > text.index("hermes plugins enable")  # written last (T-319), not before the steps
    assert call < text.index("hermes plugins enable")  # before any step that can stop the install
    assert "tighten_status" in text[call:]


# Round 3: setgid folders, a dangling link, the other writers' raw chmods ---------------------------

def test_a_setgid_folder_ends_at_700_and_the_script_calls_that_a_success(tmp_path):
    """GNU ``chmod 700`` keeps a folder's setgid bit (2775 -> 2700), which the script then reported as a
    failure. (The Mac's BSD chmod clears it, so this is only a real check on Linux.)"""
    folder = tmp_path / "cockpit"
    _loose_tree(folder)
    for sub in (folder, folder / "app", folder / "feedback"):
        os.chmod(sub, 0o2775)

    done = _run_tighten(folder)

    assert done.returncode == 0, done.stderr
    assert not_private(folder) == {}
    assert stat.S_IMODE(folder.stat().st_mode) == 0o700 and stat.S_IMODE((folder / "app").stat().st_mode) == 0o700


def test_the_python_helper_also_clears_a_setgid_bit(tmp_path):
    folder = tmp_path / "cockpit"
    folder.mkdir()
    os.chmod(folder, 0o2775)

    private.tighten_dir(folder)

    assert stat.S_IMODE(folder.stat().st_mode) == 0o700


def test_make_file_makes_no_file_through_a_dangling_link(tmp_path):
    target = tmp_path / "elsewhere" / "never-made"
    target.parent.mkdir()
    (tmp_path / "link").symlink_to(target)

    with pytest.raises(OSError):
        private.make_file(tmp_path / "link")

    assert not target.exists()


def test_tighten_file_leaves_a_file_a_link_points_at_alone(tmp_path):
    outside = _outside_file(tmp_path)
    (tmp_path / "staging").symlink_to(outside)

    private.tighten_file(tmp_path / "staging")

    assert stat.S_IMODE(outside.stat().st_mode) == 0o644


def test_an_uploads_folder_that_is_a_link_leaves_what_it_points_at_alone(tmp_path):
    outside = tmp_path / "outside"
    outside.mkdir()
    os.chmod(outside, 0o755)
    (tmp_path / "uploads").symlink_to(outside)

    AttachmentStore(tmp_path / "uploads").save("otto", [Upload("a.txt", "text/plain", b"hi")], ["text/plain"])

    assert stat.S_IMODE(outside.stat().st_mode) == 0o755


def test_a_feedback_folder_that_is_a_link_leaves_what_it_points_at_alone(tmp_path):
    outside = tmp_path / "outside"
    outside.mkdir()
    os.chmod(outside, 0o755)
    (tmp_path / "feedback").symlink_to(outside)

    feedback.FeedbackStore(tmp_path / "feedback").save(feedback.validate(TAP), "radio-test")

    assert stat.S_IMODE(outside.stat().st_mode) == 0o755
    day = next(p for p in outside.iterdir() if p.is_dir())
    assert stat.S_IMODE(day.stat().st_mode) == 0o700  # the day folder the store makes itself is private


def test_a_configured_upload_folder_keeps_its_mode_and_the_files_in_it_are_600(tmp_path):
    shared = tmp_path / "shared"
    shared.mkdir()
    os.chmod(shared, 0o777)

    stored = AttachmentStore(shared, own_root=False).save("otto", [Upload("a.txt", "text/plain", b"hi")], ["text/plain"])

    assert stat.S_IMODE(shared.stat().st_mode) == 0o777
    assert stat.S_IMODE(stored[0].path.stat().st_mode) == 0o600


def test_a_configured_feedback_folder_keeps_its_mode_and_the_files_in_it_are_600(tmp_path):
    shared = tmp_path / "shared"
    shared.mkdir()
    os.chmod(shared, 0o777)

    path, _ = feedback.FeedbackStore(shared, own_root=False).save(feedback.validate(TAP), "radio-test")

    assert stat.S_IMODE(shared.stat().st_mode) == 0o777
    assert stat.S_IMODE(path.stat().st_mode) == 0o600 and stat.S_IMODE(path.parent.stat().st_mode) == 0o700
