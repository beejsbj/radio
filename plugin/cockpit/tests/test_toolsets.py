"""T-236: over Radio a bot has the tools its Telegram chat has.

Hermes Agent grants tools per platform. The ``cockpit`` platform nobody configured fell back to the
composite ``hermes-cockpit``, which a named bot's scope cannot see, so Otto over Radio had only his
MCP servers and ``pulse``. These tests play the gateway's own per-turn resolution
(``GatewayTurnMixin._resolve_enabled_toolsets_for_source``) inside each bot's profile scope, as the
gateway does, so they go red for the reason the bots lost their tools."""

from __future__ import annotations

import logging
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


def test_when_the_telegram_toolsets_cannot_be_worked_out_the_turn_falls_back_and_says_why(adapter, monkeypatch, caplog):
    import cockpit.adapter as adapter_module

    def broken(_profile):
        raise RuntimeError("config unreadable")

    monkeypatch.setattr(adapter_module, "mirrored_toolsets", broken)
    with caplog.at_level(logging.WARNING, logger="cockpit.adapter"):
        assert adapter.toolsets_for_source(SimpleNamespace(profile="otto")) is None
    assert "could not mirror" in caplog.text
