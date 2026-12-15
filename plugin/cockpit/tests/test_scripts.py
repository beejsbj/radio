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
who = "root"
if args[:1] in (["-p"], ["--profile"]):
    who = args[1]
    config_path = home / "profiles" / args[1] / "config.yaml"
    args = args[2:]
# STUB_FAIL="set:otto,unset:root" makes those calls fail the way a real error does (not "key not set").
if args[:1] == ["config"] and args[1:2] and f"{{args[1]}}:{{who}}" in os.environ.get("STUB_FAIL", "").split(","):
    print("error: cannot read config.yaml: Permission denied", file=sys.stderr)
    sys.exit(1)
if args[:2] in (["config", "set"], ["config", "unset"]):
    key = args[2]
    config = yaml.safe_load(config_path.read_text()) or {{}}
    node = config
    *parents, last = key.split(".")
    for part in parents:
        node = node.setdefault(part, {{}}) if args[1] == "set" else (node.get(part) or {{}})
    if args[1] == "set":
        value = args[3]
        # Hermes Agent's `config set` reads the value as YAML, so `off` is written as `false` (T-246).
        try:
            value = yaml.safe_load(value)
        except yaml.YAMLError:
            pass
        node[last] = value
    else:
        # Hermes Agent's `config unset` fails when the key isn't set, and drops the empty dicts it leaves
        # behind (hermes_cli/config.py::_unset_nested).
        trail = [config]
        for part in parents:
            if not isinstance(trail[-1].get(part), dict):
                print(f"Config key not set: {{key}}", file=sys.stderr)
                sys.exit(1)
            trail.append(trail[-1][part])
        if last not in trail[-1]:
            print(f"Config key not set: {{key}}", file=sys.stderr)
            sys.exit(1)
        del trail[-1][last]
        for container, part in reversed(list(zip(trail[:-1], parents))):
            if container[part] != {{}}:
                break
            del container[part]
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
            platforms["cockpit"] = {"tool_progress": False}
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
        "platforms": {"cockpit": {"enabled": True, "extra": {"host": "192.0.2.10", "port": 8643}}},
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


def _run(script: str, home: Path, *args: str, **extra_env: str) -> subprocess.CompletedProcess:
    env = {
        **os.environ,
        "HERMES_HOME": str(home),
        "PATH": f"{home.parent / 'bin'}{os.pathsep}{os.environ['PATH']}",
        "COCKPIT_PYTHON": sys.executable,
        **extra_env,
    }
    return subprocess.run(["bash", str(PLUGIN_DIR / script), *args], env=env, capture_output=True, text=True)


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
    # install's display overrides go too: each key it set, and no more (T-246)
    assert ["config", "unset", "display.platforms.cockpit.tool_progress"] in calls
    assert ["config", "unset", "display.platforms.cockpit.live_status"] in calls
    assert ["config", "unset", "display.platforms.cockpit"] not in calls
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
    # install.sh reads bjslab's address and the ntfy secret's id through tools/local-config.sh (T-274).
    subprocess.run(["rsync", "-a", f"{PLUGIN_DIR.parent / 'tools'}/", f"{repo / 'tools'}/"], check=True)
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
        assert config["display"]["platforms"]["cockpit"] == {"tool_progress": False}, name
        assert config["display"]["platforms"]["telegram"] == TELEGRAM_DISPLAY, f"{name}'s Telegram display changed"
        assert config["model"] == {"default": f"{name}-model"}
    assert _profile(home, "coach") == coach_before, "a profile no cockpit route reaches is left alone"
    root = yaml.safe_load((home / "config.yaml").read_text())
    assert [r["name"] for r in root["gateway"]["profile_routes"]] == ["family-group", "cockpit-otto", "cockpit-rose"]
    assert root["display"]["platforms"]["cockpit"]["tool_progress"] is False
    calls = [json.loads(line) for line in (home / "hermes-calls.log").read_text().splitlines()]
    assert all(c[:1] != ["-p"] or c[2:4] == ["config", "set"] and c[4].startswith("display.platforms.cockpit.")
               for c in calls), "in a profile, install writes only the cockpit platform's display keys"


def test_install_makes_existing_plugin_data_private_and_changes_nothing_else(tmp_path):
    """T-257 criterion 2, through install.sh itself: folders 775 and files 644 before; 700 and 600 after,
    every file byte-identical, and a sibling plugin's data untouched."""
    repo, home = _install_setup(tmp_path)
    data = home / "plugin-data" / "cockpit"
    contents = {"history.db": b"\x00sqlite", "history.db-wal": b"w" * 40, "devices.json": b"{}\n",
                "uploads/a_1": b"png", "feedback/2026-12-13/fb_1.json": b"{}", "app/radio-1.apk": b"PK" * 20}
    for name, body in contents.items():
        (data / name).parent.mkdir(parents=True, exist_ok=True)
        (data / name).write_bytes(body)
        (data / name).chmod(0o644)
    for folder in [data, *[p for p in data.rglob("*") if p.is_dir()]]:
        folder.chmod(0o775)
    sibling = home / "plugin-data" / "other-plugin"
    sibling.mkdir()
    (sibling / "state.json").write_text("{}")
    sibling.chmod(0o775)
    (sibling / "state.json").chmod(0o644)
    env = {**os.environ, "HERMES_HOME": str(home), "PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}"}
    env.pop("COCKPIT_PYTHON", None)

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=env, capture_output=True, text=True)

    assert result.returncode == 0, result.stdout + result.stderr
    modes = {str(p.relative_to(data)): stat.S_IMODE(p.stat().st_mode) for p in data.rglob("*")}
    assert all(m == (0o700 if (data / n).is_dir() else 0o600) for n, m in modes.items()), modes
    assert stat.S_IMODE(data.stat().st_mode) == 0o700
    assert {n: (data / n).read_bytes() for n in contents} == contents
    assert stat.S_IMODE(sibling.stat().st_mode) == 0o775 and stat.S_IMODE((sibling / "state.json").stat().st_mode) == 0o644


def test_install_has_tightened_the_data_before_a_later_step_stops_it(tmp_path):
    repo, home = _install_setup(tmp_path)
    data = home / "plugin-data" / "cockpit"
    data.mkdir(parents=True)
    (data / "history.db").write_text("x")
    (data / "history.db").chmod(0o644)
    data.chmod(0o775)
    env = {**os.environ, "HERMES_HOME": str(home), "STUB_FAIL": "set:root",  # the first `hermes config set` fails, and install.sh stops there (set -e)
           "PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}"}
    env.pop("COCKPIT_PYTHON", None)

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=env, capture_output=True, text=True)

    assert result.returncode != 0
    assert stat.S_IMODE((data / "history.db").stat().st_mode) == 0o600 and stat.S_IMODE(data.stat().st_mode) == 0o700


def test_install_says_a_tightening_failure_at_once_so_a_later_stop_does_not_hide_it(tmp_path):
    repo, home = _install_setup(tmp_path)
    failing = repo / "plugin" / "tighten-data.sh"
    failing.write_text("#!/usr/bin/env bash\necho 'tighten-data: could not tighten: x' >&2\nexit 1\n")
    env = {**os.environ, "HERMES_HOME": str(home), "STUB_FAIL": "set:root",
           "PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}"}
    env.pop("COCKPIT_PYTHON", None)

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=env, capture_output=True, text=True)

    assert result.returncode != 0  # the later `hermes config set` stopped it
    assert "could not make everything private" in result.stderr and "run plugin/install.sh again" in result.stderr


# T-246: profile-display.sh and uninstall.sh ------------------------------------------------------

def _config_of(home: Path, profile: str | None = None) -> dict:
    path = home / "config.yaml" if profile is None else home / "profiles" / profile / "config.yaml"
    return yaml.safe_load(path.read_text())


def _seed_cockpit_display(home: Path, profile: str | None, **keys) -> None:
    path = home / "config.yaml" if profile is None else home / "profiles" / profile / "config.yaml"
    config = yaml.safe_load(path.read_text()) or {}
    config.setdefault("display", {}).setdefault("platforms", {}).setdefault("cockpit", {}).update(keys)
    path.write_text(yaml.safe_dump(config, sort_keys=False))


def _add_cockpit_route(home: Path, profile: str) -> None:
    config = _config_of(home)
    config["gateway"]["profile_routes"].append(
        {"name": f"cockpit-{profile}", "platform": "cockpit", "chat_id": profile, "profile": profile})
    (home / "config.yaml").write_text(yaml.safe_dump(config, sort_keys=False))


def test_a_routed_profile_that_does_not_exist_is_skipped_and_the_others_are_still_done(tmp_path):
    home = _home_with_install(tmp_path)
    for profile in ("aaa-ghost", "mmm-ghost"):  # sorted before and between the real ones
        _add_cockpit_route(home, profile)
    for name in ("otto", "rose"):
        _seed_cockpit_display(home, name, tool_progress=True)  # something for install to change

    result = _run("profile-display.sh", home)

    assert result.returncode == 0, result.stderr
    for name in ("otto", "rose"):
        assert _config_of(home, name)["display"]["platforms"]["cockpit"]["tool_progress"] is False, \
            f"{name} was skipped because a missing profile stopped the loop"
    assert "aaa-ghost" in result.stderr and "mmm-ghost" in result.stderr, "a skipped profile should be said"


def test_install_goes_on_to_its_final_checks_when_a_routed_profile_does_not_exist(tmp_path):
    # An artificial setup, on purpose: install.sh runs sync-routes.sh first, which rebuilds the cockpit routes
    # from the profiles Hermes Agent lists, so a ghost route reaches profile-display.sh here only because the
    # stand-in profile list names a profile that has no folder. The realistic trigger is a stale route (a profile
    # deleted after its route was written) on a direct run of profile-display.sh, which the test above covers;
    # this one pins that install.sh still reaches its core-checkout check and its final line when one happens.
    repo, home = _install_setup(tmp_path)
    profiles_py = home / "hermes-agent" / "hermes_cli" / "profiles.py"
    profiles_py.write_text(profiles_py.read_text().replace("('rose', None)", "('rose', None), ('ghost', None)"))
    _git(home / "hermes-agent", "commit", "-q", "-am", "a profile with no folder")
    env = {**os.environ, "HERMES_HOME": str(home), "PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}"}
    env.pop("COCKPIT_PYTHON", None)

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=env, capture_output=True, text=True)

    assert result.returncode == 0, result.stdout + result.stderr
    assert "installed cockpit plugin" in result.stdout, "install stopped before its core-checkout check"
    for name in ("otto", "rose"):
        assert _config_of(home, name)["display"]["platforms"]["cockpit"] == {"tool_progress": False}, name


def test_a_crash_in_sync_routes_fails_profile_display_instead_of_looking_like_success(tmp_path):
    home = _home_with_install(tmp_path)
    (home / "config.yaml").write_text("gateway: [this is not: valid yaml\n")

    result = _run("profile-display.sh", home)

    assert result.returncode != 0, "a crash that left no profiles to visit was reported as success"
    assert result.stderr.strip(), "the crash should be visible"


def test_a_crash_in_sync_routes_fails_the_remove_too(tmp_path):
    home = _home_with_install(tmp_path)
    (home / "config.yaml").write_text("gateway: [this is not: valid yaml\n")

    result = _run("profile-display.sh", home, "--remove")

    assert result.returncode != 0


def test_a_failing_config_set_fails_profile_display_but_every_other_profile_is_still_done(tmp_path):
    home = _home_with_install(tmp_path)
    for name in ("otto", "rose"):
        _seed_cockpit_display(home, name, tool_progress=True)

    result = _run("profile-display.sh", home, STUB_FAIL="set:otto")

    assert result.returncode != 0, "a failed `hermes config set` was reported as success"
    assert "otto" in result.stderr
    assert _config_of(home, "rose")["display"]["platforms"]["cockpit"]["tool_progress"] is False, \
        "rose was skipped because otto's set failed"


def test_removing_a_key_that_is_already_absent_is_fine(tmp_path):
    home = _home_with_install(tmp_path)
    assert _run("profile-display.sh", home, "--remove").returncode == 0
    again = _run("profile-display.sh", home, "--remove")  # nothing left to remove: Hermes says "key not set"
    assert again.returncode == 0, again.stderr


def test_a_real_failure_while_removing_a_profiles_key_is_not_hidden(tmp_path):
    home = _home_with_install(tmp_path)

    result = _run("profile-display.sh", home, "--remove", STUB_FAIL="unset:otto")

    assert result.returncode != 0, "an unreadable config was reported as success"
    assert "Permission denied" in result.stderr and "otto" in result.stderr
    assert "cockpit" not in _config_of(home, "rose")["display"]["platforms"], "rose was skipped because otto failed"


def test_hermes_missing_from_the_path_is_not_hidden_either(tmp_path):
    home = _home_with_install(tmp_path)

    result = _run("profile-display.sh", home, "--remove", PATH="/usr/bin:/bin")

    assert result.returncode != 0
    assert "hermes" in result.stderr


def test_uninstall_fails_loudly_when_it_cannot_remove_its_display_keys(tmp_path):
    home = _home_with_install(tmp_path)

    result = _run("uninstall.sh", home, STUB_FAIL="unset:root")

    assert result.returncode != 0, "uninstall reported success with its display keys still in place"
    assert "Permission denied" in result.stderr


def test_uninstall_removes_only_the_key_install_added_to_a_profile(tmp_path):
    home = _home_with_install(tmp_path)
    _seed_cockpit_display(home, "otto", live_status="full")  # a setting the user made in Otto's profile

    result = _run("uninstall.sh", home)

    assert result.returncode == 0, result.stderr
    assert _config_of(home, "otto")["display"]["platforms"]["cockpit"] == {"live_status": "full"}, \
        "uninstall removed a display setting that install never wrote"
    assert "cockpit" not in _config_of(home, "rose")["display"]["platforms"], "nothing else was set, so nothing is left"
    calls = [json.loads(line) for line in (home / "hermes-calls.log").read_text().splitlines()]
    assert ["-p", "otto", "config", "unset", "display.platforms.cockpit"] not in calls


def test_uninstall_removes_the_two_keys_install_wrote_to_the_root_and_keeps_others(tmp_path):
    home = _home_with_install(tmp_path)
    _seed_cockpit_display(home, None, tool_progress=False, live_status="full", other_setting="mine")

    assert _run("uninstall.sh", home).returncode == 0

    assert _config_of(home)["display"]["platforms"]["cockpit"] == {"other_setting": "mine"}


def test_uninstall_then_install_leaves_a_profiles_other_cockpit_display_keys_intact(tmp_path):
    home = _home_with_install(tmp_path)
    _seed_cockpit_display(home, "otto", live_status="full")

    assert _run("uninstall.sh", home).returncode == 0
    # uninstall dropped the routes; put them back as install's sync-routes step would
    config = _config_of(home)
    config["gateway"]["profile_routes"] += [
        {"name": f"cockpit-{n}", "platform": "cockpit", "chat_id": n, "profile": n} for n in ("otto", "rose")]
    (home / "config.yaml").write_text(yaml.safe_dump(config, sort_keys=False))
    result = _run("profile-display.sh", home)

    assert result.returncode == 0, result.stderr
    assert _config_of(home, "otto")["display"]["platforms"]["cockpit"] == {"live_status": "full", "tool_progress": False}
    assert _config_of(home, "rose")["display"]["platforms"]["cockpit"] == {"tool_progress": False}


def test_install_listens_on_the_host_of_this_machines_backend_url_and_names_its_ntfy_secret(tmp_path):
    """T-274: the tailnet address and the Bitwarden id are machine-local settings, not in the repository."""
    repo, home = _install_setup(tmp_path)
    settings = tmp_path / "local.properties"
    settings.write_text("cockpit.backendUrl=http://198.51.100.7:8643/cockpit/v0\n"
                        "bws.ntfyTokenSecretId=22222222-2222-4222-8222-222222222222\n")
    env = {**os.environ, "HERMES_HOME": str(home), "PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}",
           "COCKPIT_RADIO_CONFIG": str(settings)}
    for name in ("COCKPIT_PYTHON", "COCKPIT_HOST", "COCKPIT_NTFY_TOKEN_SECRET_ID"):
        env.pop(name, None)

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=env, capture_output=True, text=True)

    assert result.returncode == 0, result.stdout + result.stderr
    extra = yaml.safe_load((home / "config.yaml").read_text())["platforms"]["cockpit"]["extra"]
    assert extra["host"] == "198.51.100.7"
    assert extra["ntfy_token_secret_id"] == "22222222-2222-4222-8222-222222222222"


def test_install_refuses_without_this_machines_backend_url(tmp_path):
    repo, home = _install_setup(tmp_path)
    env = {**os.environ, "HERMES_HOME": str(home), "PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}",
           "COCKPIT_RADIO_CONFIG": str(tmp_path / "no-such-settings")}
    for name in ("COCKPIT_PYTHON", "COCKPIT_HOST", "COCKPIT_NTFY_TOKEN_SECRET_ID"):
        env.pop(name, None)

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=env, capture_output=True, text=True)

    assert result.returncode != 0
    assert "cockpit.backendUrl" in result.stderr
    assert "cockpit" not in (yaml.safe_load((home / "config.yaml").read_text()).get("platforms") or {})


def _installed_from_env(tmp_path: Path, home: Path) -> dict:
    env = {**os.environ, "HERMES_HOME": str(home), "PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}"}
    env.pop("COCKPIT_PYTHON", None)
    return env


def test_a_failed_install_leaves_installed_from_as_it_was(tmp_path):
    """T-319: INSTALLED_FROM is what the deploy checks and the undo runbook read as proof of a good install,
    so install.sh writes it last. Here sync-routes.py (a step after the copy) fails."""
    repo, home = _install_setup(tmp_path)
    marker = home / "plugins" / "cockpit" / "INSTALLED_FROM"
    marker.parent.mkdir(parents=True)
    marker.write_text("0ldc0mmit\n")
    (repo / "plugin" / "sync-routes.py").write_text("import sys\nprint('sync-routes: stubbed failure', file=sys.stderr)\nsys.exit(1)\n")

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=_installed_from_env(tmp_path, home),
                            capture_output=True, text=True)

    assert result.returncode != 0, result.stdout + result.stderr
    assert marker.read_text() == "0ldc0mmit\n", "a failed install must not claim the new commit"
    assert "installed cockpit plugin from" not in result.stdout


def test_a_good_install_writes_installed_from_with_the_commit_and_exits_zero(tmp_path):
    repo, home = _install_setup(tmp_path)
    marker = home / "plugins" / "cockpit" / "INSTALLED_FROM"
    marker.parent.mkdir(parents=True)
    marker.write_text("0ldc0mmit\n")
    commit = subprocess.run(["git", "rev-parse", "HEAD"], cwd=repo, check=True, capture_output=True, text=True).stdout.strip()

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=_installed_from_env(tmp_path, home),
                            capture_output=True, text=True)

    assert result.returncode == 0, result.stdout + result.stderr
    assert marker.read_text() == commit + "\n"
    assert f"installed cockpit plugin from {commit}" in result.stdout


def test_a_profile_display_failure_does_not_claim_the_commit_either(tmp_path):
    repo, home = _install_setup(tmp_path)
    marker = home / "plugins" / "cockpit" / "INSTALLED_FROM"
    marker.parent.mkdir(parents=True)
    marker.write_text("0ldc0mmit\n")
    env = _installed_from_env(tmp_path, home)
    env["STUB_FAIL"] = "set:otto"

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=env, capture_output=True, text=True)

    assert result.returncode != 0, result.stdout + result.stderr
    assert marker.read_text() == "0ldc0mmit\n"


def test_a_tightening_failure_keeps_the_old_installed_from(tmp_path):
    """T-319: a step that does not stop the install but makes it exit non-zero (tighten-data.sh) must not let
    the marker claim the new commit either."""
    repo, home = _install_setup(tmp_path)
    marker = home / "plugins" / "cockpit" / "INSTALLED_FROM"
    marker.parent.mkdir(parents=True)
    marker.write_text("0ldc0mmit\n")
    (repo / "plugin" / "tighten-data.sh").write_text("#!/usr/bin/env bash\necho 'tighten-data: could not tighten: x' >&2\nexit 1\n")

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=_installed_from_env(tmp_path, home),
                            capture_output=True, text=True)

    assert result.returncode != 0, result.stdout + result.stderr
    assert marker.read_text() == "0ldc0mmit\n"
    assert "installed cockpit plugin from" not in result.stdout


def test_a_core_change_during_install_keeps_the_old_installed_from(tmp_path):
    """T-319: the core-checkout check runs after the steps; the marker is written after that check."""
    repo, home = _install_setup(tmp_path)
    marker = home / "plugins" / "cockpit" / "INSTALLED_FROM"
    marker.parent.mkdir(parents=True)
    marker.write_text("0ldc0mmit\n")
    (repo / "plugin" / "profile-display.sh").write_text(
        f"#!/usr/bin/env bash\necho changed > {home / 'hermes-agent' / 'hermes_cli' / 'stray.py'}\n")  # a step that touches the core

    result = subprocess.run(["bash", str(repo / "plugin" / "install.sh")], env=_installed_from_env(tmp_path, home),
                            capture_output=True, text=True)

    assert result.returncode != 0, result.stdout + result.stderr
    assert "core checkout changed during install" in result.stderr
    assert marker.read_text() == "0ldc0mmit\n"
