"""The adapter, started on an empty data folder under umask 022, keeps all of its data private (T-257)."""

from __future__ import annotations

import os
import stat
from pathlib import Path

import pytest

from cockpit import appbuild, contract, feedback
from cockpit.attachments import Upload

from .conftest import requires_hermes, run
from .private_tree import modes, not_private, umask022  # noqa: F401
from .test_adapter_hermes import _build_adapter
from .test_feedback import TAP

pytestmark = requires_hermes

SHA = "4ea73ca1b2c3d4e5f60718293a4b5c6d7e8f9012"


def test_the_adapter_on_an_empty_data_folder_writes_one_of_each_kind_of_file_privately(
        test_home, tmp_path, umask022, monkeypatch):
    # What Hermes Agent's plugin_data_dir leaves: the folder exists, made with the process's umask (755).
    data = tmp_path / "plugin-data" / "cockpit"
    data.mkdir(parents=True)
    assert stat.S_IMODE(data.stat().st_mode) == 0o755
    import cockpit.adapter as adapter_module
    monkeypatch.setattr(adapter_module, "_default_device_store", lambda: data / "devices.json")

    # No device_store or history_store in the configuration: the plugin's own data folder, as installed.
    adapter = _build_adapter(test_home, tmp_path, fixed_hub=False, device_store=None, history_store=None)
    try:
        adapter.keys.issue("radio-test")
        adapter.push.register("radio-test", "https://ntfy.example/up", "p", "a", "0" * 64)
        adapter.hub.publish("otto", contract.MESSAGE_USER, {
            "message_id": "c1", "client_message_id": "c1", "text": "hello", "kind": "text"})
        run(adapter.hub.log.user_message("otto", "c1"))  # waits for the queued history write
        adapter.attachments.save("otto", [Upload("a.txt", "text/plain", b"hi")], ["text/plain"])
        adapter.feedback.save(feedback.validate(TAP), "radio-test")
        apk = tmp_path / "in.apk"
        apk.write_bytes(b"PK\x03\x04 pretend")
        appbuild.publish(adapter.app_dir, apk, version_code=238, version_name="0.1.238+4ea73ca", sha=SHA, summary="s")

        found = modes(data)
        assert {"devices.json", "push.json", "history.db", "history.db-wal", "history.db-shm", "uploads", "feedback",
                "app", "app/latest.json"} <= set(found), sorted(found)
        assert not_private(data) == {}  # the data folder itself included: 700, not Hermes Agent's 755
    finally:
        adapter.hub.log.close()


def test_a_configured_device_store_does_not_get_its_folder_changed(test_home, tmp_path, umask022, caplog):
    """``device_store`` can name any path, such as a shared temporary folder. Its folder is not the
    plugin's own data folder, so the adapter leaves it as it is."""
    shared = tmp_path / "shared"
    shared.mkdir()
    os.chmod(shared, 0o777)

    with caplog.at_level("INFO"):
        adapter = _build_adapter(test_home, tmp_path, fixed_hub=False, device_store=str(shared / "devices.json"),
                                 history_store=str(shared / "history.db"))
    adapter.hub.log.close()

    assert stat.S_IMODE(shared.stat().st_mode) == 0o777
    note = [r.getMessage() for r in caplog.records if "device_store is configured" in r.getMessage()]
    assert len(note) == 1 and str(shared) not in note[0]  # said once at startup, without the path


def test_a_data_folder_that_cannot_be_tightened_is_logged_and_does_not_stop_the_adapter(
        test_home, tmp_path, umask022, monkeypatch, caplog):
    data = tmp_path / "plugin-data" / "cockpit"
    data.mkdir(parents=True)
    import cockpit.adapter as adapter_module
    monkeypatch.setattr(adapter_module, "_default_device_store", lambda: data / "devices.json")

    def refused(path):
        raise PermissionError(1, "Operation not permitted", str(path))

    monkeypatch.setattr(adapter_module.private, "tighten_dir", refused)

    with caplog.at_level("WARNING"):
        adapter = _build_adapter(test_home, tmp_path, fixed_hub=False, device_store=None, history_store=None)
    adapter.hub.log.close()

    assert any("could not make the data folder private" in r.getMessage() for r in caplog.records)
    assert str(data) not in caplog.text


def test_configured_upload_and_feedback_stores_keep_their_folders_mode_and_are_said_once(
        test_home, tmp_path, umask022, caplog):
    uploads, notes = tmp_path / "shared-uploads", tmp_path / "shared-feedback"
    for folder in (uploads, notes):
        folder.mkdir()
        os.chmod(folder, 0o777)

    with caplog.at_level("INFO"):
        adapter = _build_adapter(test_home, tmp_path, fixed_hub=False, upload_store=str(uploads),
                                 feedback_store=str(notes))
    try:
        stored = adapter.attachments.save("otto", [Upload("a.txt", "text/plain", b"hi")], ["text/plain"])
        path, _ = adapter.feedback.save(feedback.validate(TAP), "radio-test")
    finally:
        adapter.hub.log.close()

    assert stat.S_IMODE(uploads.stat().st_mode) == 0o777 and stat.S_IMODE(notes.stat().st_mode) == 0o777
    assert stat.S_IMODE(stored[0].path.stat().st_mode) == 0o600 and stat.S_IMODE(path.stat().st_mode) == 0o600
    said = [r.getMessage() for r in caplog.records if "is configured, so its folder keeps its own mode" in r.getMessage()]
    assert len(said) == 2 and not any(str(uploads) in m or str(notes) in m for m in said)
