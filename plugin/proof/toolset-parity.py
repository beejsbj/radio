#!/usr/bin/env python3
"""Print, for every profile, how the `cockpit` platform's effective toolsets differ from `telegram`'s.

T-236: Burooj's bots must have the same tools over Radio as over Telegram. Hermes Agent grants tools
per platform (`platform_toolsets.<platform>` in each profile's config.yaml, else the platform's
default composite), so a platform that nobody configured can end up with fewer tools. This script
asks Hermes Agent's own resolver, the one the gateway calls for every turn, and prints the
difference. It exits 0 when every profile matches and 1 when any differs, so it is the red/green
check for the change.

  hermes-agent/venv/bin/python plugin/proof/toolset-parity.py [--hermes-home ~/.hermes] [--json]

Run it with Hermes Agent's own Python (its venv), on the machine that runs the gateway. It reads
config only: it starts no gateway and changes nothing. It loads the `cockpit` plugin from this
checkout (`plugin/cockpit`), not the one installed in Hermes Agent, so you can prove a branch
before installing it. Pass --installed to use the plugin installed under <hermes-home>/plugins.

For `cockpit` it does what the gateway does for a turn: it asks the adapter for a per-source
toolset override (`BasePlatformAdapter.toolsets_for_source`), puts that into
`platform_toolsets.cockpit` and resolves it. With no override the platform falls back to its
default, which is what the bots had before T-236.
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
PLUGIN_PARENT = HERE.parent  # plugin/, holding the `cockpit` package


def _profiles(hermes_home: Path) -> list[tuple[str, Path]]:
    """The default profile (bot `hermes`) and each named profile directory."""
    found = [("default", hermes_home)]
    root = hermes_home / "profiles"
    if root.is_dir():
        found += [(p.name, p) for p in sorted(root.iterdir()) if (p / "config.yaml").is_file()]
    return found


def _resolve(profile: str, home: Path, default_home: Path, plugin_parent: Path, hermes_dir: Path) -> dict:
    """Child process. Hermes Agent registers a plugin's platform in the scope of the home that loaded
    the plugin (the default home); a turn then resolves toolsets inside the serving profile's scope,
    as the gateway does with `_profile_runtime_scope`. This does the same, so a platform that is
    invisible from a profile's scope shows up here as it does in the gateway."""
    sys.path[:0] = [str(plugin_parent), str(hermes_dir)]
    from gateway.config import PlatformConfig
    from gateway.platform_registry import PlatformEntry, platform_registry
    from gateway.run import _profile_runtime_scope
    from hermes_cli.config_effective import load_user_config_effective
    from tools.toolsets import _get_platform_tools, resolve_toolset

    import cockpit  # noqa: F401  (the plugin package under test)
    from cockpit import adapter as cockpit_adapter

    registration_scope = platform_registry.current_scope_key()  # HERMES_HOME is the default home

    class _Ctx:  # the part of the plugin context `register` uses, registering in the loader's scope
        def register_platform(self, name, label, adapter_factory, check_fn, **kw):
            platform_registry.register(PlatformEntry(
                name=name, label=label, adapter_factory=adapter_factory, check_fn=check_fn,
                source="plugin", **{k: v for k, v in kw.items() if k in PlatformEntry.__dataclass_fields__}),
                scope=registration_scope)

    cockpit_adapter.register(_Ctx())

    config = load_user_config_effective(home / "config.yaml")
    with tempfile.TemporaryDirectory() as tmp:
        adapter = cockpit_adapter.CockpitAdapter(PlatformConfig(
            enabled=True, extra={"host": "127.0.0.1", "port": 0,
                                 "history_store": f"{tmp}/history.db", "device_store": f"{tmp}/devices.json"}))
        source = SimpleNamespace(profile=None if profile == "default" else profile, platform="cockpit",
                                 chat_id=profile)
        with _profile_runtime_scope(home):
            try:
                override = adapter.toolsets_for_source(source)
            except Exception as exc:  # the gateway treats a failing hook as "no override"
                print(f"toolsets_for_source raised {type(exc).__name__}: {exc}", file=sys.stderr)
                override = None
            cockpit_config = config
            if isinstance(override, list):
                pts = dict(config.get("platform_toolsets") or {})
                pts["cockpit"] = [str(x) for x in override]
                cockpit_config = {**config, "platform_toolsets": pts}

            def tools_of(toolsets: set[str]) -> list[str]:
                out: set[str] = set()
                for name in toolsets:
                    out.update(resolve_toolset(name))
                return sorted(out)

            telegram = _get_platform_tools(config, "telegram")
            cockpit_ts = _get_platform_tools(cockpit_config, "cockpit")
            telegram_tools, cockpit_tools = tools_of(telegram), tools_of(cockpit_ts)
    return {
        "profile": profile,
        "telegram": sorted(telegram),
        "cockpit": sorted(cockpit_ts),
        "telegram_tools": telegram_tools,
        "cockpit_tools": cockpit_tools,
        "override": override,
    }


def _diff(r: dict) -> dict:
    t, c = set(r["telegram"]), set(r["cockpit"])
    tt, ct = set(r["telegram_tools"]), set(r["cockpit_tools"])
    return {
        "toolsets_only_on_telegram": sorted(t - c), "toolsets_only_on_cockpit": sorted(c - t),
        "tools_only_on_telegram": sorted(tt - ct), "tools_only_on_cockpit": sorted(ct - tt),
    }


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--hermes-home", default=os.environ.get("HERMES_HOME") or str(Path.home() / ".hermes"))
    ap.add_argument("--hermes-dir", default=None, help="Hermes Agent checkout (default <hermes-home>/hermes-agent)")
    ap.add_argument("--installed", action="store_true", help="use the plugin installed under <hermes-home>/plugins")
    ap.add_argument("--json", action="store_true", help="print the full per-profile result as JSON")
    ap.add_argument("--child", help=argparse.SUPPRESS)
    args = ap.parse_args()
    hermes_home = Path(args.hermes_home).expanduser().resolve()
    hermes_dir = Path(args.hermes_dir).expanduser() if args.hermes_dir else hermes_home / "hermes-agent"
    plugin_parent = hermes_home / "plugins" if args.installed else PLUGIN_PARENT

    if args.child:  # one profile per process: Hermes Agent reads HERMES_HOME once
        profile, home = args.child.split("=", 1)
        print(json.dumps(_resolve(profile, Path(home), hermes_home, plugin_parent, hermes_dir)))
        return 0

    results, failed = [], False
    for profile, home in _profiles(hermes_home):
        # The default home loads the plugin. HERMES_DISABLE_LAZY_INSTALLS stops Hermes Agent's import-time
        # launch check from syncing or relaunching the install: this script must change nothing.
        env = {**os.environ, "HERMES_HOME": str(hermes_home), "HERMES_DISABLE_LAZY_INSTALLS": "1"}
        done = subprocess.run(
            [sys.executable, __file__, "--hermes-home", str(hermes_home), "--hermes-dir", str(hermes_dir),
             *(["--installed"] if args.installed else []), "--child", f"{profile}={home}"],
            env=env, capture_output=True, text=True)
        if done.returncode != 0 or not done.stdout.strip():
            print(f"{profile}: could not resolve\n{done.stderr.strip()}", file=sys.stderr)
            failed = True
            continue
        results.append(json.loads(done.stdout.strip().splitlines()[-1]))

    differing = 0
    for r in results:
        d = _diff(r)
        same = not any(d.values())
        differing += 0 if same else 1
        if args.json:
            continue
        if same:
            print(f"{r['profile']:<12} same     {len(r['telegram'])} toolsets, {len(r['telegram_tools'])} tools")
        else:
            print(f"{r['profile']:<12} DIFFERS  telegram {len(r['telegram'])} toolsets / {len(r['telegram_tools'])} tools, "
                  f"cockpit {len(r['cockpit'])} / {len(r['cockpit_tools'])}")
            for key, label in (("toolsets_only_on_telegram", "toolsets only on telegram"),
                               ("toolsets_only_on_cockpit", "toolsets only on cockpit"),
                               ("tools_only_on_telegram", "tools only on telegram"),
                               ("tools_only_on_cockpit", "tools only on cockpit")):
                if d[key]:
                    print(f"    {label}: {', '.join(d[key])}")
    if args.json:
        print(json.dumps(results, indent=2))
    print(f"{len(results) - differing}/{len(results)} profiles match" + (f"; {differing} differ" if differing else ""))
    return 1 if (differing or failed) else 0


if __name__ == "__main__":
    sys.exit(main())
