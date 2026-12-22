from __future__ import annotations

import json
import os
import stat

import pytest

from cockpit.keys import DeviceKeyStore, hash_key, main


def test_issued_key_verifies_and_only_its_hash_is_stored(tmp_path):
    store = DeviceKeyStore(tmp_path / "devices.json")
    key = store.issue("radio-s23")

    assert store.verify(key).device_id == "radio-s23"
    raw = (tmp_path / "devices.json").read_text()
    assert key not in raw
    assert stat.S_IMODE(os.stat(tmp_path / "devices.json").st_mode) == 0o600


def test_wrong_missing_and_malformed_keys_are_refused(tmp_path):
    store = DeviceKeyStore(tmp_path / "devices.json")
    key = store.issue("radio-s23")

    assert store.verify(None) is None
    assert store.verify("") is None
    assert store.verify(key + "x") is None
    assert store.verify(key[len("cpr_"):]) is None


def test_revoked_key_is_refused_by_a_store_that_already_loaded_it(tmp_path):
    gateway_view = DeviceKeyStore(tmp_path / "devices.json")
    cli_view = DeviceKeyStore(tmp_path / "devices.json")
    key = cli_view.issue("radio-s23")
    assert gateway_view.verify(key) is not None

    assert cli_view.revoke("radio-s23") == 1

    assert gateway_view.verify(key) is None


def test_reissuing_a_device_revokes_its_earlier_key(tmp_path):
    store = DeviceKeyStore(tmp_path / "devices.json")
    first = store.issue("radio-s23")
    second = store.issue("radio-s23")

    assert store.verify(first) is None
    assert store.verify(second).device_id == "radio-s23"


def test_cli_issue_writes_the_key_to_a_private_file_and_never_prints_it(tmp_path, capsys):
    store_path = tmp_path / "devices.json"
    key_file = tmp_path / "radio.key"

    assert main(["--store", str(store_path), "issue", "radio-s23", "--key-file", str(key_file)]) == 0

    key = key_file.read_text()
    out = capsys.readouterr()
    assert key not in out.out and key not in out.err
    assert stat.S_IMODE(os.stat(key_file).st_mode) == 0o600
    assert DeviceKeyStore(store_path).verify(key).device_id == "radio-s23"
    assert json.loads(store_path.read_text())["devices"][0]["device_id"] == "radio-s23"


def test_cli_refuses_to_overwrite_an_existing_key_file(tmp_path):
    key_file = tmp_path / "radio.key"
    key_file.write_text("keep me")

    assert main(["--store", str(tmp_path / "d.json"), "issue", "radio-s23", "--key-file", str(key_file)]) == 2
    assert key_file.read_text() == "keep me"


def test_a_device_id_with_a_trailing_newline_is_refused(tmp_path):
    # T-365: `$` also matches before a final newline; the id would be stored with it.
    store = DeviceKeyStore(tmp_path / "devices.json")

    with pytest.raises(ValueError, match="device id"):
        store.issue("radio-s23\n")
    assert not (tmp_path / "devices.json").exists()


def test_legacy_device_id_requires_exact_revocation_before_clean_reissue(tmp_path):
    store = DeviceKeyStore(tmp_path / "devices.json")
    clean_id = "synthetic-device"
    legacy_id = clean_id + "\n"
    legacy_key = "cpr_synthetic-legacy-test"
    store.path.write_text(json.dumps({"devices": [
        {"device_id": legacy_id, "key_sha256": hash_key(legacy_key)},
    ]}))
    command = ["--store", str(store.path), "revoke"]

    assert store.verify(legacy_key).device_id == legacy_id
    with pytest.raises(ValueError, match="device id"):
        store.issue(legacy_id)
    assert main([*command, clean_id]) == 1
    clean_key = store.issue(clean_id)
    assert store.verify(legacy_key).device_id == legacy_id

    assert main([*command, legacy_id]) == 0
    assert store.verify(legacy_key) is None
    assert store.verify(clean_key).device_id == clean_id
    replacement = store.issue(clean_id)
    assert store.verify(clean_key) is None
    assert store.verify(replacement).device_id == clean_id
