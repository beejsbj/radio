"""Print gateway.profile_routes with one cockpit route per served profile, as JSON.

Routes for other platforms are kept as they are; cockpit routes are rebuilt from the profiles the
gateway serves (the default profile needs none). Run with Hermes Agent's Python, from
plugin/sync-routes.sh.

With ``--remove`` it prints the routes without any cockpit route (plugin/uninstall.sh), and with
``--profiles`` the profiles the cockpit routes reach, one per line (plugin/profile-display.sh). Neither
needs a Hermes Agent import.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import yaml

PLATFORM = "cockpit"


def main() -> int:
    args = sys.argv[1:]
    remove = "--remove" in args
    config_path = Path([a for a in args if a not in ("--remove", "--profiles")][0])
    config = yaml.safe_load(config_path.read_text("utf-8")) or {}
    gateway = config.get("gateway") or {}
    existing = list(gateway.get("profile_routes") or [])
    kept = [r for r in existing if not (isinstance(r, dict) and r.get("platform") == PLATFORM)]
    if "--profiles" in args:
        profiles = {r.get("profile") for r in existing if isinstance(r, dict) and r.get("platform") == PLATFORM}
        print("\n".join(sorted(p for p in profiles if isinstance(p, str) and p)))
        return 0
    if remove:
        print(json.dumps(kept))
        return 0
    from hermes_cli.profiles import profiles_to_serve

    multiplex = bool(gateway.get("multiplex_profiles"))
    routes = [
        {"name": f"cockpit-{name}", "platform": PLATFORM, "chat_id": name, "profile": name}
        for name, _home in profiles_to_serve(multiplex=multiplex)
        if name != "default"
    ]
    print(json.dumps(kept + routes))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
