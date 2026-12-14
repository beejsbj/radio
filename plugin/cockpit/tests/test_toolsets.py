"""T-236: over Radio a bot has the tools its Telegram chat has.

Hermes Agent grants tools per platform. The ``cockpit`` platform nobody configured fell back to the
composite ``hermes-cockpit``, which a named bot's scope cannot see, so Otto over Radio had only his
MCP servers and ``pulse``. These tests play the gateway's own per-turn resolution
(``GatewayTurnMixin._resolve_enabled_toolsets_for_source``) inside each bot's profile scope, as the
gateway does, so they go red for the reason the bots lost their tools."""

from __future__ import annotations

import logging
import os
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

from .conftest import requires_hermes

pytestmark = requires_hermes

TELEGRAM_FOR_OTTO = ["terminal", "file", "web", "memory"]


def _write_profile(home: Path, name: str, config_yaml: str) -> Path:
    pdir = home / "profiles" / name
    pdir.mkdir(parents=True, exist_ok=True)
    (pdir / "config.yaml").write_text(config_yaml)
    return pdir


@pytest.fixture
def adapter(discovered_plugin, tmp_path):
    from gateway.config import PlatformConfig
    from cockpit.adapter import CockpitAdapter
    a = CockpitAdapter(PlatformConfig(enabled=True, extra={
        "host": "127.0.0.1", "port": 0, "device_store": str(tmp_path / "devices.json"),
        "history_store": str(tmp_path / "history.db")}))
    yield a
    a.hub.log.close()


def _gateway_toolsets(adapter, profile: str | None, home: Path) -> list[str]:
    """What the gateway enables for a turn on the cockpit platform in ``profile``'s scope."""
    from gateway.run import _profile_runtime_scope
    from gateway.run_turn import GatewayTurnMixin
    from hermes_cli.config_effective import load_user_config_effective

    runner = SimpleNamespace(_delivery_adapter_for=lambda _source: adapter)
    source = SimpleNamespace(profile=profile, platform="cockpit", chat_id=profile or "hermes")
    with _profile_runtime_scope(home):
        user_config = load_user_config_effective(home / "config.yaml")
        return GatewayTurnMixin._resolve_enabled_toolsets_for_source(runner, user_config, source, "cockpit")


def _telegram_toolsets(home: Path) -> list[str]:
    from hermes_cli.config_effective import load_user_config_effective
    from tools.toolsets import _get_platform_tools
    return sorted(_get_platform_tools(load_user_config_effective(home / "config.yaml"), "telegram"))


def test_a_named_bot_over_radio_has_its_telegram_toolsets(adapter, test_home):
    home = _write_profile(test_home, "otto", "platform_toolsets:\n  telegram: [terminal, file, web, memory]\n")
    over_radio = _gateway_toolsets(adapter, "otto", home)
    assert set(TELEGRAM_FOR_OTTO) <= set(over_radio)
    assert over_radio == _telegram_toolsets(home)


def test_a_bot_with_no_telegram_row_gets_telegrams_default_over_radio(adapter, test_home):
    home = _write_profile(test_home, "cook", "agent:\n  disabled_toolsets: [code_execution, computer_use]\n")
    over_radio = _gateway_toolsets(adapter, "cook", home)
    assert "terminal" in over_radio
    assert over_radio == _telegram_toolsets(home)


def test_the_disabled_toolsets_of_a_profile_apply_over_radio_as_on_telegram(adapter, test_home):
    home = _write_profile(test_home, "coach", "agent:\n  disabled_toolsets: [browser]\n")
    over_radio = _gateway_toolsets(adapter, "coach", home)
    assert "browser" not in over_radio
    assert over_radio == _telegram_toolsets(home)


def test_the_default_profile_over_radio_matches_its_telegram(adapter, test_home):
    (test_home / "config.yaml").write_text("plugins:\n  enabled:\n    - cockpit\nplatform_toolsets:\n  telegram: [hermes-telegram]\n")
    over_radio = _gateway_toolsets(adapter, None, test_home)
    assert "terminal" in over_radio
    assert over_radio == _telegram_toolsets(test_home)


def test_a_profile_that_configures_cockpit_itself_keeps_its_own_row(adapter, test_home):
    home = _write_profile(test_home, "rose", "platform_toolsets:\n  telegram: [terminal, file, web]\n  cockpit: [web]\n")
    assert adapter.toolsets_for_source(SimpleNamespace(profile="rose")) is None
    over_radio = _gateway_toolsets(adapter, "rose", home)
    assert "web" in over_radio and "terminal" not in over_radio


def test_a_bot_made_after_the_plugin_gets_parity_without_any_config_edit(adapter, test_home):
    home = _write_profile(test_home, "newcomer", "platform_toolsets:\n  telegram: [file, web]\n")
    assert _gateway_toolsets(adapter, "newcomer", home) == _telegram_toolsets(home)


def test_when_the_telegram_toolsets_cannot_be_worked_out_the_turn_has_no_tools_and_says_why(adapter, monkeypatch, caplog):
    import cockpit.adapter as adapter_module

    def broken(_profile):
        raise RuntimeError("config unreadable")

    monkeypatch.setattr(adapter_module, "mirrored_toolsets", broken)
    with caplog.at_level(logging.WARNING, logger="cockpit.adapter"):
        # T-245: an empty list, not None. None would hand the turn the platform default, which can be more
        # than Telegram has; the empty list is "no toolsets", whatever the profile's own rows say.
        assert adapter.toolsets_for_source(SimpleNamespace(profile="otto")) == []
    assert "could not mirror" in caplog.text


# Edge cases (T-245): Radio must never give a bot MORE tools than Telegram does ------------------------

MCP_SERVERS = "mcp_servers:\n  alpha: {command: 'true'}\n  beta: {command: 'true', enabled: false}\n"


def _tools(toolsets) -> set[str]:
    from tools.toolsets import resolve_toolset
    return {tool for name in toolsets for tool in resolve_toolset(name)}


def test_a_telegram_row_with_no_mcp_gives_radio_no_mcp_servers_either(adapter, test_home):
    home = _write_profile(test_home, "isolated", MCP_SERVERS + "platform_toolsets:\n  telegram: [terminal, file, no_mcp]\n")
    on_telegram = _telegram_toolsets(home)
    assert "alpha" not in on_telegram, "the setup is wrong: no_mcp should leave Telegram without MCP servers"
    over_radio = _gateway_toolsets(adapter, "isolated", home)
    assert "alpha" not in over_radio, "Radio gave a bot an MCP server its Telegram row switched off with no_mcp"
    assert over_radio == on_telegram


def test_a_telegram_row_naming_only_a_switched_off_mcp_server_gives_radio_no_mcp_servers(adapter, test_home):
    # Hermes Agent: a server the row names stays off, and naming it stops the fall-through to every enabled one.
    home = _write_profile(test_home, "picky", MCP_SERVERS + "platform_toolsets:\n  telegram: [terminal, beta]\n")
    on_telegram = _telegram_toolsets(home)
    assert "alpha" not in on_telegram and "beta" not in on_telegram, "the setup is wrong for this Hermes Agent"
    over_radio = _gateway_toolsets(adapter, "picky", home)
    assert "alpha" not in over_radio, "Radio gave a bot every enabled MCP server where Telegram gave it none"
    assert over_radio == on_telegram


def test_a_telegram_row_naming_one_mcp_server_still_gives_radio_just_that_one(adapter, test_home):
    home = _write_profile(test_home, "allowlist", MCP_SERVERS + "  gamma: {command: 'true'}\n"
                          "platform_toolsets:\n  telegram: [terminal, alpha]\n")
    over_radio = _gateway_toolsets(adapter, "allowlist", home)
    assert "alpha" in over_radio and "gamma" not in over_radio
    assert over_radio == _telegram_toolsets(home)


def test_a_null_cockpit_row_is_not_the_bot_configuring_radio(adapter, test_home):
    # ``cockpit:`` with nothing after it is YAML null. Hermes Agent reads that as "no row" and falls back to
    # the platform default, so the mirror must still apply.
    home = _write_profile(test_home, "blank", "platform_toolsets:\n  telegram: [terminal, file, web]\n  cockpit:\n")
    assert adapter.toolsets_for_source(SimpleNamespace(profile="blank")) is not None, \
        "a null cockpit row made the adapter step aside, so Radio got the thin platform default"
    over_radio = _gateway_toolsets(adapter, "blank", home)
    assert over_radio == _telegram_toolsets(home)
    assert {"terminal", "file", "web"} <= set(over_radio)


@pytest.mark.parametrize("profile, config_yaml", [
    ("narrow", "platform_toolsets:\n  telegram: [file]\n"),  # a named bot whose Telegram row is narrower than the default
    ("plain", ""),  # no Telegram row at all: the platform default
    (None, "platform_toolsets:\n  telegram: [file]\n"),  # the default profile, narrower than the default
    (None, ""),  # the default profile with no row: it is where the kanban_* tools showed up
])
def test_when_mirroring_fails_the_turn_gets_no_more_than_telegram_has(adapter, test_home, monkeypatch, profile, config_yaml):
    import cockpit.adapter as adapter_module

    def broken(_profile):
        raise RuntimeError("config unreadable")

    monkeypatch.setattr(adapter_module, "mirrored_toolsets", broken)
    if profile is None:
        home = test_home
        (home / "config.yaml").write_text("plugins:\n  enabled:\n    - cockpit\n" + config_yaml)
    else:
        home = _write_profile(test_home, profile, config_yaml)
    over_radio = _gateway_toolsets(adapter, profile, home)
    on_telegram = _telegram_toolsets(home)
    assert _tools(over_radio) <= _tools(on_telegram), \
        f"the error fallback gave Radio tools Telegram lacks: {sorted(_tools(over_radio) - _tools(on_telegram))}"
    assert set(over_radio) <= set(on_telegram), sorted(set(over_radio) - set(on_telegram))


# The criterion's proof: plugin/proof/toolset-parity.py over made-up profiles (never Burooj's own) -------

def _made_up_home(root: Path) -> Path:
    """A Hermes home holding six made-up bots, one for each edge case T-245 names."""
    home = root / "made-up-home"
    home.mkdir()
    # The default profile: its Telegram row is narrower than the platform default.
    (home / "config.yaml").write_text("platform_toolsets:\n  telegram: [file, web]\n")
    for name, config in {
        "no-mcp": MCP_SERVERS + "platform_toolsets:\n  telegram: [terminal, file, no_mcp]\n",
        "switched-off-server": MCP_SERVERS + "platform_toolsets:\n  telegram: [terminal, beta]\n",
        "null-cockpit-row": "platform_toolsets:\n  telegram: [terminal, file, web]\n  cockpit:\n",
        "one-server": MCP_SERVERS + "platform_toolsets:\n  telegram: [terminal, alpha]\n",
        "plain": MCP_SERVERS + "agent:\n  disabled_toolsets: [browser]\n",
    }.items():
        _write_profile(home, name, config)
    return home


def _run_parity(home: Path) -> "subprocess.CompletedProcess[str]":
    import gateway
    proof = Path(__file__).resolve().parents[2] / "proof" / "toolset-parity.py"
    hermes_dir = Path(gateway.__file__).resolve().parent.parent
    env = {k: v for k, v in os.environ.items() if k != "HERMES_HOME"}
    return subprocess.run([sys.executable, str(proof), "--hermes-home", str(home), "--hermes-dir", str(hermes_dir)],
                          capture_output=True, text=True, env=env, timeout=300)


def test_toolset_parity_holds_for_six_made_up_profiles(tmp_path):
    result = _run_parity(_made_up_home(tmp_path))
    assert result.returncode == 0, result.stdout + result.stderr
    assert "6/6 profiles match" in result.stdout, result.stdout


# Review round on PR #24 ----------------------------------------------------------------------------------

@pytest.mark.parametrize("row", ["''", "{}", "5", "'[terminal]'", "true", "'terminal, file'"])
def test_a_cockpit_row_hermes_does_not_read_as_a_list_is_no_row_and_radio_still_mirrors_telegram(adapter, test_home, row):
    # Hermes Agent reads a value that is not a list (and not a string holding a list literal) as "no row" and
    # falls back to the platform default, which has more tools than Telegram's narrow row. Radio must mirror.
    home = _write_profile(test_home, "odd", f"platform_toolsets:\n  telegram: [file]\n  cockpit: {row}\n")
    assert adapter.toolsets_for_source(SimpleNamespace(profile="odd")) is not None, \
        f"a cockpit row of {row} made the adapter step aside"
    over_radio = _gateway_toolsets(adapter, "odd", home)
    on_telegram = _telegram_toolsets(home)
    assert _tools(over_radio) <= _tools(on_telegram), \
        f"Radio has tools Telegram lacks: {sorted(_tools(over_radio) - _tools(on_telegram))}"
    assert over_radio == on_telegram


@pytest.mark.parametrize("row", ["[web]", "'[\"web\"]'"])
def test_a_cockpit_row_hermes_reads_as_a_list_is_the_bots_own_and_the_adapter_steps_aside(adapter, test_home, row):
    home = _write_profile(test_home, "own", f"platform_toolsets:\n  telegram: [terminal, file, web]\n  cockpit: {row}\n")
    assert adapter.toolsets_for_source(SimpleNamespace(profile="own")) is None
    over_radio = _gateway_toolsets(adapter, "own", home)
    assert "web" in over_radio and "terminal" not in over_radio


def test_a_broken_private_import_does_not_wipe_a_profiles_own_cockpit_row(adapter, test_home, monkeypatch):
    # The likeliest break is a Hermes Agent update renaming a private helper the mirror needs. A profile that
    # configured Radio itself doesn't need the mirror, so its row must still stand.
    import tools.toolsets
    monkeypatch.delattr(tools.toolsets, "enabled_mcp_server_names")
    _write_profile(test_home, "own", "platform_toolsets:\n  telegram: [terminal, file, web]\n  cockpit: [web]\n")
    assert adapter.toolsets_for_source(SimpleNamespace(profile="own")) is None


def test_a_failed_mirror_is_logged_at_error_and_shown_on_the_info_route(adapter, test_home, monkeypatch, caplog):
    import cockpit.adapter as adapter_module

    def broken(_profile):
        raise RuntimeError("renamed")

    assert adapter.tools_mirror_failing() == []
    monkeypatch.setattr(adapter_module, "mirrored_toolsets", broken)
    with caplog.at_level(logging.WARNING, logger="cockpit.adapter"):
        assert adapter.toolsets_for_source(SimpleNamespace(profile="otto")) == []
    assert [r.levelno for r in caplog.records if "could not mirror" in r.getMessage()] == [logging.ERROR]
    assert adapter.tools_mirror_failing() == ["otto"]
    monkeypatch.undo()  # the mirror works again: the next turn clears it
    _write_profile(test_home, "otto", "platform_toolsets:\n  telegram: [file]\n")
    assert adapter.toolsets_for_source(SimpleNamespace(profile="otto")) is not None
    assert adapter.tools_mirror_failing() == []
