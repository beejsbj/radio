"""Test setup. Hermes Agent tests run inside a throwaway HERMES_HOME, set before anything from
Hermes Agent is imported, so no test can read or write the real ~/.hermes."""

from __future__ import annotations

import asyncio
import json
import os
import sys
import tempfile
from pathlib import Path

_TEST_HOME = Path(tempfile.mkdtemp(prefix="cockpit-test-hermes-home-"))
os.environ["HERMES_HOME"] = str(_TEST_HOME)
os.environ.pop("HERMES_PROFILE", None)
# T-274: scripts read bjslab's address and Bitwarden ids from the machine-local settings. Tests use their own
# stand-in file, never the real ~/.cockpit-radio/local.properties.
_TEST_SETTINGS = _TEST_HOME / "cockpit-radio-local.properties"
_TEST_SETTINGS.write_text("cockpit.backendUrl=http://192.0.2.10:8643/cockpit/v0\n"
                          "bws.ntfyTokenSecretId=11111111-1111-4111-8111-111111111111\n")
os.environ["COCKPIT_RADIO_CONFIG"] = str(_TEST_SETTINGS)
for _name in ("COCKPIT_BACKEND_URL", "COCKPIT_HOST", "COCKPIT_NTFY_TOKEN_SECRET_ID"):
    os.environ.pop(_name, None)
# Importing gateway.run runs Hermes Agent's launch check (hermes_bootstrap), which may sync or relaunch
# the install under its managed interpreter, where pytest and aiohttp are missing: the run then dies
# without a word. Tests must change nothing and never relaunch.
os.environ["HERMES_DISABLE_LAZY_INSTALLS"] = "1"

PLUGIN_PARENT = Path(__file__).resolve().parents[2]  # .../plugin
REPO_ROOT = PLUGIN_PARENT.parent
FIXTURES = REPO_ROOT / "contract" / "fixtures" / "v0"
if str(PLUGIN_PARENT) not in sys.path:
    sys.path.insert(0, str(PLUGIN_PARENT))

import pytest  # noqa: E402

FIXED_AT = "2026-12-13T00:00:00.000Z"
FIXED_EPOCH = "testepoch000"
FIXED_LOG_ID = "testlog00000"


def fixed_clock() -> str:
    return FIXED_AT


def run(coro):
    return asyncio.run(coro)


def hermes_available() -> bool:
    try:
        import gateway.platforms.base  # noqa: F401
        import hermes_cli.profiles  # noqa: F401
    except Exception:
        return False
    return True


requires_hermes = pytest.mark.skipif(not hermes_available(), reason="Hermes Agent is not importable")


def check_fixture(name: str, value) -> None:
    """Compare ``value`` with the recorded fixture; rewrite it when COCKPIT_RECORD_FIXTURES=1.

    The app's tests load these files, so a contract change shows up as a fixture diff that the
    app side has to absorb."""
    path = FIXTURES / name
    if name.endswith(".json"):
        body = json.dumps(value, indent=2, sort_keys=True) + "\n"
    else:
        body = value
    if os.environ.get("COCKPIT_RECORD_FIXTURES") == "1":
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body, "utf-8")
        return
    assert path.exists(), f"missing fixture {path}; run with COCKPIT_RECORD_FIXTURES=1"
    assert path.read_text("utf-8") == body, f"{name} differs from the recorded contract fixture"


@pytest.fixture(scope="session")
def discovered_plugin() -> Path:
    """Install the plugin into the throwaway home and load it through Hermes Agent's own plugin
    discovery, the path the gateway uses."""
    plugins = _TEST_HOME / "plugins"
    plugins.mkdir(parents=True, exist_ok=True)
    link = plugins / "cockpit"
    if not link.exists():
        link.symlink_to(PLUGIN_PARENT / "cockpit", target_is_directory=True)
    (_TEST_HOME / "config.yaml").write_text("plugins:\n  enabled:\n    - cockpit\n")
    from hermes_cli.plugins import discover_plugins
    discover_plugins(force=True)
    return link


@pytest.fixture
def test_home(discovered_plugin) -> Path:
    return _TEST_HOME
