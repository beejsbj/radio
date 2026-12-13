"""The bjslab scripts, run against a throwaway HERMES_HOME holding a copy of a config.

The real ``hermes config set gateway.*`` also nudges the running gateway, so these tests put a stub
``hermes`` first on PATH. It applies ``config set`` to the throwaway config.yaml and records every
call; nothing here can reach the live config or the live gateway.
"""

from __future__ import annotations

import json
import os
import stat
import subprocess
import sys
from pathlib import Path

import pytest

yaml = pytest.importorskip("yaml")

PLUGIN_DIR = Path(__file__).resolve().parents[2]

STUB_HERMES = r'''#!{python}
import json, os, sys
from pathlib import Path
import yaml

home = Path(os.environ["HERMES_HOME"])
args = sys.argv[1:]
with open(home / "hermes-calls.log", "a") as log:
    log.write(json.dumps(args) + "\n")
config_path = home / "config.yaml"
if args[:1] in (["-p"], ["--profile"]):
    config_path = home / "profiles" / args[1] / "config.yaml"
    args = args[2:]
if args[:2] in (["config", "set"], ["config", "unset"]):
    key = args[2]
    config = yaml.safe_load(config_path.read_text()) or {{}}
    node = config
    *parents, last = key.split(".")
    for part in parents:
        node = node.setdefault(part, {{}}) if args[1] == "set" else (node.get(part) or {{}})
    if args[1] == "set":
        value = args[3]
        try:
            value = json.loads(value)
        except ValueError:
            pass
        node[last] = value
    else:
        node.pop(last, None)
    config_path.write_text(yaml.safe_dump(config, sort_keys=False))
'''

OTHER_ROUTE = {"name": "family-group", "platform": "telegram", "chat_id": "-100123", "profile": "rose"}


TELEGRAM_DISPLAY = {"streaming": True, "cleanup_progress": True}


def _profiles(home: Path, *, with_radio_display: bool) -> None:
    """Otto and Rose, which cockpit routes reach, and Coach, which none does. Each has its own
    Telegram display block, as the real bot profiles do."""
    for name in ("otto", "rose", "coach"):
        platforms = {"telegram": dict(TELEGRAM_DISPLAY)}
        if with_radio_display and name != "coach":
            platforms["cockpit"] = {"tool_progress": "off"}
        config = {"model": {"default": f"{name}-model"}, "display": {"platforms": platforms}}
        (home / "profiles" / name).mkdir(parents=True)
        (home / "profiles" / name / "config.yaml").write_text(yaml.safe_dump(config, sort_keys=False))


def _profile(home: Path, name: str) -> dict:
    return yaml.safe_load((home / "profiles" / name / "config.yaml").read_text())


def _home_with_install(tmp_path: Path) -> Path:
    home = tmp_path / "hermes-home"
    (home / "plugins" / "cockpit").mkdir(parents=True)
    (home / "plugins" / "cockpit" / "adapter.py").write_text("# installed copy\n")
    config = {
        "plugins": {"enabled": ["cockpit"]},
        "platforms": {"cockpit": {"enabled": True, "extra": {"host": "<bjslab tailnet address>", "port": 8643}}},
        "gateway": {
            "multiplex_profiles": True,
            "profile_routes": [
                OTHER_ROUTE,
                {"name": "cockpit-otto", "platform": "cockpit", "chat_id": "otto", "profile": "otto"},
                {"name": "cockpit-rose", "platform": "cockpit", "chat_id": "rose", "profile": "rose"},
            ],
        },
    }
    (home / "config.yaml").write_text(yaml.safe_dump(config, sort_keys=False))
    _profiles(home, with_radio_display=True)
    stub_dir = tmp_path / "bin"
    stub_dir.mkdir()
    stub = stub_dir / "hermes"
    stub.write_text(STUB_HERMES.format(python=sys.executable))
    stub.chmod(stub.stat().st_mode | stat.S_IXUSR)
    return home


def _run(script: str, home: Path) -> subprocess.CompletedProcess:
    env = {
        **os.environ,
        "HERMES_HOME": str(home),
        "PATH": f"{home.parent / 'bin'}{os.pathsep}{os.environ['PATH']}",
        "COCKPIT_PYTHON": sys.executable,
    }
    return subprocess.run(["bash", str(PLUGIN_DIR / script)], env=env, capture_output=True, text=True)


def test_uninstall_removes_the_cockpit_routes_and_keeps_every_other_route(tmp_path):
    home = _home_with_install(tmp_path)

    result = _run("uninstall.sh", home)

    assert result.returncode == 0, result.stderr
    config = yaml.safe_load((home / "config.yaml").read_text())
    assert config["gateway"]["profile_routes"] == [OTHER_ROUTE]
    assert config["platforms"]["cockpit"]["enabled"] is False
    assert not (home / "plugins" / "cockpit").exists()
    calls = [json.loads(line) for line in (home / "hermes-calls.log").read_text().splitlines()]
    assert ["plugins", "disable", "cockpit"] in calls
    assert ["config", "unset", "display.platforms.cockpit"] in calls  # install's display overrides go too
    backups = list(home.glob("config.yaml.bak-*-cockpit-uninstall"))
    assert len(backups) == 1, "uninstall rewrites the root config, so it keeps a copy first"
    assert yaml.safe_load(backups[0].read_text())["gateway"]["profile_routes"][1]["name"] == "cockpit-otto"


def test_uninstall_twice_changes_nothing_more(tmp_path):
    home = _home_with_install(tmp_path)
    assert _run("uninstall.sh", home).returncode == 0
    first = (home / "config.yaml").read_text()

    result = _run("uninstall.sh", home)

    assert result.returncode == 0, result.stderr
    assert yaml.safe_load((home / "config.yaml").read_text()) == yaml.safe_load(first)


def test_uninstall_turns_radio_tool_progress_back_on_in_each_routed_profile_only(tmp_path):
    home = _home_with_install(tmp_path)
    coach_before = _profile(home, "coach")

    result = _run("uninstall.sh", home)

    assert result.returncode == 0, result.stderr
    for name in ("otto", "rose"):
        config = _profile(home, name)
        assert "cockpit" not in config["display"]["platforms"], name
        assert config["display"]["platforms"]["telegram"] == TELEGRAM_DISPLAY, f"{name}'s Telegram display changed"
        assert config["model"] == {"default": f"{name}-model"}
    assert _profile(home, "coach") == coach_before, "a profile no cockpit route reaches is left alone"


def _git(cwd: Path, *args: str) -> None:
    subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@example.com", *args], cwd=cwd, check=True,
                   capture_output=True)


def _install_setup(tmp_path: Path) -> tuple[Path, Path]:
    """A committed copy of the plugin and a HERMES_HOME whose core checkout is a clean git repo with a
    stand-in for Hermes Agent's profile list. Nothing here can reach the live config or gateway."""
    repo = tmp_path / "repo"
    repo.mkdir()  # rsync 3.2 won't make the destination's parent
    subprocess.run(["rsync", "-a", "--exclude", ".testdeps", "--exclude", "__pycache__", "--exclude", "*.pyc",
                    f"{PLUGIN_DIR}/", f"{repo / 'plugin'}/"], check=True)
    _git(repo, "init", "-q")
    _git(repo, "add", "-A")
    _git(repo, "commit", "-q", "-m", "plugin")

    home = tmp_path / "hermes-home"
    core = home / "hermes-agent"
    (core / "hermes_cli").mkdir(parents=True)
    (core / "hermes_cli" / "__init__.py").write_text("")
    (core / "hermes_cli" / "profiles.py").write_text(
        "def profiles_to_serve(multiplex=False):\n"
        "    return [('default', None), ('otto', None), ('rose', None)]\n")
    (core / ".gitignore").write_text("venv/\n__pycache__/\n")
    (core / "venv" / "bin").mkdir(parents=True)
    python = core / "venv" / "bin" / "python"
    python.write_text(f'#!/bin/sh\nPYTHONPATH="$PYTHONPATH:{os.environ.get("PYTHONPATH", "")}" exec {sys.executable} "$@"\n')
    python.chmod(0o755)
    _git(core, "init", "-q")
    _git(core, "add", "-A")
    _git(core, "commit", "-q", "-m", "core")

    config = {"gateway": {"multiplex_profiles": True, "profile_routes": [OTHER_ROUTE]}}
    (home / "config.yaml").write_text(yaml.safe_dump(config, sort_keys=False))
    _profiles(home, with_radio_display=False)
    stub_dir = tmp_path / "bin"
    stub_dir.mkdir()
    stub = stub_dir / "hermes"
    stub.write_text(STUB_HERMES.format(python=sys.executable))
    stub.chmod(stub.stat().st_mode | stat.S_IXUSR)
    return repo, home


def test_install_turns_radio_tool_progress_off_in_each_routed_profile_only(tmp_path):
    repo, home = _install_setup(tmp_path)
    coach_before = _profile(home, "coach")
    env = {**os.environ, "HERMES_HOME": str(home), "PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}"}
    env.pop("COCKPIT_PYTHON", None)

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=env, capture_output=True, text=True)

    assert result.returncode == 0, result.stdout + result.stderr
    # T-222: a turn routed to a bot's profile reads that profile's config, and Hermes Agent doesn't
    # find the plugin's own display defaults from there, so each routed profile says it itself.
    for name in ("otto", "rose"):
        config = _profile(home, name)
        assert config["display"]["platforms"]["cockpit"] == {"tool_progress": "off"}, name
        assert config["display"]["platforms"]["telegram"] == TELEGRAM_DISPLAY, f"{name}'s Telegram display changed"
        assert config["model"] == {"default": f"{name}-model"}
    assert _profile(home, "coach") == coach_before, "a profile no cockpit route reaches is left alone"
    root = yaml.safe_load((home / "config.yaml").read_text())
    assert [r["name"] for r in root["gateway"]["profile_routes"]] == ["family-group", "cockpit-otto", "cockpit-rose"]
    assert root["display"]["platforms"]["cockpit"]["tool_progress"] == "off"
    calls = [json.loads(line) for line in (home / "hermes-calls.log").read_text().splitlines()]
    assert all(c[:1] != ["-p"] or c[2:4] == ["config", "set"] and c[4].startswith("display.platforms.cockpit.")
               for c in calls), "in a profile, install writes only the cockpit platform's display keys"
