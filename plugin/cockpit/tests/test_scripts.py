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
with open(home / "hermes-calls.log", "a") as log:
    log.write(json.dumps(sys.argv[1:]) + "\n")
if sys.argv[1:3] == ["config", "set"]:
    key, value = sys.argv[3], sys.argv[4]
    try:
        value = json.loads(value)
    except ValueError:
        pass
    config_path = home / "config.yaml"
    config = yaml.safe_load(config_path.read_text()) or {{}}
    node = config
    *parents, last = key.split(".")
    for part in parents:
        node = node.setdefault(part, {{}})
    node[last] = value
    config_path.write_text(yaml.safe_dump(config, sort_keys=False))
'''

OTHER_ROUTE = {"name": "family-group", "platform": "telegram", "chat_id": "-100123", "profile": "rose"}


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
