"""The app's update routes (T-235): the newest published build's metadata and bytes, behind the device key.

``GET /cockpit/v0/app/latest`` says what the newest build is; ``GET /cockpit/v0/app/apk`` is the APK.
Both are served from a directory the publish step (``python3 -m cockpit.appbuild``, run by
plugin/publish-app.sh) fills; the plugin never builds anything.
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path

import pytest
from aiohttp.test_utils import TestClient, TestServer

from cockpit import appbuild
from cockpit.hub import EventHub
from cockpit.keys import DeviceKeyStore
from cockpit.server import create_app

from .conftest import FIXED_EPOCH, check_fixture, fixed_clock, run
from .test_contract import ScriptedBridge, auth

SHA = "4ea73ca1b2c3d4e5f60718293a4b5c6d7e8f9012"
APK_BYTES = b"PK\x03\x04 pretend this is an APK " * 100


def _publish(directory: Path, *, code: int = 238, name: str = "0.1.238+4ea73ca", sha: str = SHA,
             summary: str = "T-232: History keeps a message's kind", body: bytes = APK_BYTES) -> dict:
    apk = directory.parent / f"in-{code}.apk"
    apk.write_bytes(body)
    return appbuild.publish(directory, apk, version_code=code, version_name=name, sha=sha, summary=summary,
                            clock=lambda: "2026-12-13T16:00:00.000Z")


class _Plugin:
    """The routes under test. Each request builds its own application, because an aiohttp
    application binds to the event loop it first runs on, and each call here has its own."""

    def __init__(self, tmp_path, with_dir: bool):
        self.keys = DeviceKeyStore(tmp_path / "devices.json")
        self.key = self.keys.issue("radio-test")
        self.builds = tmp_path / "app"
        self.with_dir = with_dir

    def get(self, path, headers):
        hub = EventHub(clock=fixed_clock, epoch=FIXED_EPOCH)
        app = create_app(ScriptedBridge(hub), self.keys, hub, heartbeat_seconds=0.2,
                         app_dir=self.builds if self.with_dir else None)

        async def go():
            client = TestClient(TestServer(app))
            await client.start_server()
            try:
                resp = await client.get(path, headers=headers)
                return resp.status, dict(resp.headers), await resp.read()
            finally:
                await client.close()

        return run(go())


def _setup(tmp_path, *, with_dir: bool = True):
    plugin = _Plugin(tmp_path, with_dir)
    return plugin, plugin.key, plugin.builds


def test_both_routes_refuse_a_request_without_a_valid_key(tmp_path):
    app, key, builds = _setup(tmp_path)
    _publish(builds)
    for path in ("/cockpit/v0/app/latest", "/cockpit/v0/app/apk"):
        for headers in ({}, auth("cpr_wrong"), {"Authorization": key}):
            status, _h, body = app.get(path, headers)
            assert status == 401, (path, headers)
            assert json.loads(body)["error"]["code"] == "unauthorized"
            assert APK_BYTES[:20] not in body


def test_latest_says_what_the_newest_build_is(tmp_path):
    app, key, builds = _setup(tmp_path)
    _publish(builds)
    status, _h, body = app.get("/cockpit/v0/app/latest", auth(key))
    assert status == 200
    latest = json.loads(body)
    assert latest == {
        "contract": "v0",
        "version_code": 238,
        "version_name": "0.1.238+4ea73ca",
        "sha": SHA,
        "sha256": hashlib.sha256(APK_BYTES).hexdigest(),
        "size": len(APK_BYTES),
        "summary": "T-232: History keeps a message's kind",
        "published_at": "2026-12-13T16:00:00.000Z",
    }
    check_fixture("app-latest.json", latest)


def test_apk_is_the_published_bytes(tmp_path):
    app, key, builds = _setup(tmp_path)
    _publish(builds)
    status, headers, body = app.get("/cockpit/v0/app/apk", auth(key))
    assert status == 200
    assert body == APK_BYTES
    assert headers["Content-Type"] == "application/vnd.android.package-archive"
    assert int(headers["Content-Length"]) == len(APK_BYTES)


def test_a_newer_publish_replaces_the_older_build(tmp_path):
    app, key, builds = _setup(tmp_path)
    _publish(builds, code=238)
    _publish(builds, code=239, name="0.1.239+aaaaaaa", sha="a" * 40, body=b"newer apk bytes")
    _status, _h, body = app.get("/cockpit/v0/app/latest", auth(key))
    assert json.loads(body)["version_code"] == 239
    _status, _h, apk = app.get("/cockpit/v0/app/apk", auth(key))
    assert apk == b"newer apk bytes"
    assert [p.name for p in builds.glob("*.apk")] == [appbuild.apk_name(239, hashlib.sha256(b"newer apk bytes").hexdigest())]


@pytest.mark.parametrize("path", ["/cockpit/v0/app/latest", "/cockpit/v0/app/apk"])
def test_with_nothing_published_both_routes_say_so(tmp_path, path):
    for with_dir in (False, True):
        app, key, builds = _setup(tmp_path, with_dir=with_dir)
        if with_dir:
            builds.mkdir()
        status, _h, body = app.get(path, auth(key))
        assert status == 404
        assert json.loads(body)["error"]["code"] == "no_app_build"


def test_metadata_whose_apk_is_missing_or_the_wrong_size_is_not_served(tmp_path):
    """A half-written publish must never offer a build the phone cannot fetch whole."""
    app, key, builds = _setup(tmp_path)
    _publish(builds)
    (published,) = builds.glob("radio-238-*.apk")
    published.write_bytes(APK_BYTES[:-1])
    for path in ("/cockpit/v0/app/latest", "/cockpit/v0/app/apk"):
        status, _h, body = app.get(path, auth(key))
        assert (status, json.loads(body)["error"]["code"]) == (404, "no_app_build"), path
    published.unlink()
    status, _h, _b = app.get("/cockpit/v0/app/latest", auth(key))
    assert status == 404


def test_republishing_the_same_version_code_is_never_half_visible(tmp_path, monkeypatch):
    """A rebuild of the same versionCode (same commit, new bytes) replaces the build in one step: until the
    metadata is swapped, the old metadata still describes bytes that are there; after, the new does."""
    app, key, builds = _setup(tmp_path)
    old = _publish(builds, code=238)
    seen = []
    real = appbuild._write_atomic

    def spy(path, text):
        if path.name == appbuild.LATEST:
            found = appbuild.servable(builds)
            seen.append(None if found is None else (found[0]["sha256"], found[1].read_bytes()))
        real(path, text)

    monkeypatch.setattr(appbuild, "_write_atomic", spy)
    new = _publish(builds, code=238, body=b"rebuilt apk bytes of the same version")
    assert seen == [(old["sha256"], APK_BYTES)], "before the swap, the old build is still whole"
    assert new["sha256"] != old["sha256"]
    status, _h, body = app.get("/cockpit/v0/app/apk", auth(key))
    assert (status, body) == (200, b"rebuilt apk bytes of the same version")
    assert len(list(builds.glob("*.apk"))) == 1


def test_publish_refuses_to_go_backwards_without_force(tmp_path):
    builds = tmp_path / "app"
    _publish(builds, code=240, name="0.1.240+bbbbbbb", sha="b" * 40)
    with pytest.raises(appbuild.PublishError, match="older"):
        _publish(builds, code=239, name="0.1.239+aaaaaaa", sha="a" * 40)
    assert appbuild.read_latest(builds)["version_code"] == 240
    apk = tmp_path / "again.apk"
    apk.write_bytes(b"x")
    appbuild.publish(builds, apk, version_code=239, version_name="0.1.239+aaaaaaa", sha="a" * 40,
                     summary="rollback", force=True)
    assert appbuild.read_latest(builds)["version_code"] == 239


def test_publish_refuses_a_version_name_that_does_not_carry_the_sha(tmp_path):
    with pytest.raises(appbuild.PublishError, match="version name"):
        _publish(tmp_path / "app", name="0.1.238+deadbee")
    assert appbuild.read_latest(tmp_path / "app") is None


def test_publish_command_line_writes_what_the_routes_serve(tmp_path, capsys):
    builds = tmp_path / "app"
    apk = tmp_path / "in.apk"
    apk.write_bytes(APK_BYTES)
    code = appbuild.main(["--dir", str(builds), "publish", "--apk", str(apk), "--version-code", "238",
                          "--version-name", "0.1.238+4ea73ca", "--sha", SHA, "--summary", "one line"])
    assert code == 0
    assert "238" in capsys.readouterr().out
    latest = appbuild.read_latest(builds)
    assert latest["sha256"] == hashlib.sha256(APK_BYTES).hexdigest()
    assert appbuild.main(["--dir", str(builds), "show"]) == 0


SIGNER = "8063da543d9e65ccf8ec4267e0710439f67af51d4990720f0ae36bef236a98ca"


BACKEND = "http://192.0.2.10:8643/cockpit/v0"  # TEST-NET-1: an address that is nobody's


def _publish_script(tmp_path, version_name_for, *, package="dev.burooj.cockpitradio", digest=SIGNER, with_apksigner=True,
                    signer_exit=0, backend: str | None = BACKEND, configured: str | None = BACKEND):
    """Run plugin/publish-app.sh with stub aapt2 and apksigner that describe an imaginary APK.

    The APK is a zip holding the backend URL the build baked in (assets/cockpit-backend-url.txt, absent when
    backend is None); configured is this machine's cockpit.backendUrl (no settings file when None)."""
    import os
    import stat
    import subprocess
    import zipfile

    plugin_dir = Path(__file__).resolve().parents[2]
    repo = plugin_dir.parent
    head = subprocess.run(["git", "-C", str(repo), "rev-parse", "HEAD"], capture_output=True, text=True,
                          check=True).stdout.strip()
    stub = tmp_path / "aapt2"
    stub.write_text(f"#!/bin/sh\necho \"package: name='{package}' versionCode='301' "
                    f"versionName='{version_name_for(head)}' platformBuildVersionName='17'\"\n")
    stub.chmod(stub.stat().st_mode | stat.S_IXUSR)
    signer = tmp_path / "apksigner"
    signer.write_text(f"#!/bin/sh\necho 'Signer #1 certificate DN: CN=Android Debug, O=Android, C=US'\n"
                      f"echo 'Signer #1 certificate SHA-256 digest: {digest}'\nexit {signer_exit}\n")
    signer.chmod(signer.stat().st_mode | stat.S_IXUSR)
    apk = tmp_path / "app-debug.apk"
    with zipfile.ZipFile(apk, "w") as z:
        z.writestr("classes.dex", APK_BYTES)
        if backend is not None:
            z.writestr("assets/cockpit-backend-url.txt", backend + "\n")
    settings = tmp_path / "local.properties"
    if configured is not None:
        settings.write_text(f"cockpit.backendUrl={configured}\n")
    env = {**os.environ, "AAPT2": str(stub), "COCKPIT_APP_DIR": str(tmp_path / "published"), "PATH": os.environ["PATH"],
           "COCKPIT_RADIO_CONFIG": str(settings)}
    env.pop("COCKPIT_BACKEND_URL", None)
    env["APKSIGNER"] = str(signer) if with_apksigner else str(tmp_path / "no-such-apksigner")
    env.pop("ANDROID_HOME", None)
    env.pop("ANDROID_SDK_ROOT", None)
    result = subprocess.run(["bash", str(plugin_dir / "publish-app.sh"), str(apk), "a summary  of the build"],
                            env=env, capture_output=True, text=True)
    return result, head


def test_publish_script_reads_the_version_from_the_apk_and_the_sha_from_head(tmp_path):
    result, head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}")
    assert result.returncode == 0, result.stderr
    latest = appbuild.read_latest(tmp_path / "published")
    assert (latest["version_code"], latest["version_name"], latest["sha"]) == (301, f"0.1.301+{head[:7]}", head)
    assert latest["summary"] == "a summary of the build"
    assert latest["sha256"] == hashlib.sha256((tmp_path / "app-debug.apk").read_bytes()).hexdigest()


def test_publish_script_refuses_an_apk_built_from_another_commit(tmp_path):
    result, _head = _publish_script(tmp_path, lambda _sha: "0.1.301+0000000")
    assert result.returncode == 2
    assert "another commit" in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


def test_publish_script_refuses_another_app(tmp_path):
    result, _head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}", package="com.example.other")
    assert result.returncode != 0
    assert "dev.burooj.cockpitradio" in result.stderr and "com.example.other" in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


def test_publish_script_refuses_an_apk_signed_with_another_key(tmp_path):
    """A build signed with another key can't be installed over Radio: the phone would refuse it after the download."""
    result, _head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}", digest="ab" * 32)
    assert result.returncode != 0
    assert "signed" in result.stderr and SIGNER[:8] in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


def test_publish_script_refuses_when_it_cannot_check_the_signature(tmp_path):
    result, _head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}", with_apksigner=False)
    assert result.returncode != 0
    assert "apksigner" in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


def test_publish_script_refuses_when_apksigner_says_the_signature_does_not_verify(tmp_path):
    """apksigner prints the signer's digest even for an APK it then calls invalid; its exit status is the verdict."""
    result, _head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}", signer_exit=1)
    assert result.returncode != 0
    assert "verify" in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


# T-274: the backend's address is a machine-local setting, so a build on a host without it gets a placeholder that
# reaches nothing. Publishing must refuse such an APK loudly: on the phone it would be a Radio that can't connect.

def test_publish_script_refuses_an_apk_built_with_the_placeholder_backend(tmp_path):
    result, _head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}",
                                    backend="http://cockpit-backend.invalid:8643/cockpit/v0")
    assert result.returncode != 0
    assert "placeholder" in result.stderr and "cockpit.backendUrl" in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


def test_publish_script_refuses_an_apk_that_does_not_say_its_backend(tmp_path):
    result, _head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}", backend=None)
    assert result.returncode != 0
    assert "backend" in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


def test_publish_script_refuses_an_apk_built_for_another_backend_than_this_machine_names(tmp_path):
    result, _head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}",
                                    backend="http://198.51.100.7:8643/cockpit/v0")
    assert result.returncode != 0
    assert "198.51.100.7" in result.stderr and "192.0.2.10" in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


def test_publish_script_refuses_when_this_machine_has_no_backend_setting(tmp_path):
    result, _head = _publish_script(tmp_path, lambda sha: f"0.1.301+{sha[:7]}", configured=None)
    assert result.returncode != 0
    assert "cockpit.backendUrl" in result.stderr
    assert appbuild.read_latest(tmp_path / "published") is None


def test_publish_refuses_a_sha_with_a_trailing_newline(tmp_path):
    # T-365: `$` also matches before a final newline; the published metadata would carry it.
    builds = tmp_path / "builds"
    with pytest.raises(appbuild.PublishError, match="SHA"):
        _publish(builds, sha=SHA + "\n")
    assert not builds.exists() or not any(builds.iterdir())
