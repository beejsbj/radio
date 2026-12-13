"""A throwaway plugin instance that serves only Radio's update routes, for the updater's phone proof (T-235).

    ~/.hermes/hermes-agent/venv/bin/python plugin/proof/serve-app-builds.py \
        --host <bjslab tailnet address> --port 8650 --app-dir /tmp/radio-updates

It runs the real ``cockpit.server.create_app`` (the same device-key check and the same ``/app/latest``
and ``/app/apk`` routes the gateway serves), with a stub bridge that lists one bot and sends nothing.
Device keys are read, never written, from the live store, so the phone's own key is accepted and no
new secret exists. It is not the gateway and never touches it: no restart, no Hermes Agent import.
Publish into --app-dir with ``COCKPIT_APP_DIR=/tmp/radio-updates plugin/publish-app.sh APK``.
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from aiohttp import web

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from cockpit import contract  # noqa: E402
from cockpit.hub import EventHub  # noqa: E402
from cockpit.keys import DeviceKeyStore  # noqa: E402
from cockpit.server import create_app  # noqa: E402


class _NoBots:
    async def list_bots(self):
        return [contract.bot("otto", "Otto", description="Update proof instance: no bots here.", is_default=True)]

    async def send_text(self, bot_id, text, client_message_id, kind=contract.DEFAULT_MESSAGE_KIND):
        raise RuntimeError("this instance only serves app builds")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", required=True)
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--app-dir", required=True, type=Path)
    parser.add_argument("--keys", type=Path, default=Path.home() / ".hermes" / "plugin-data" / "cockpit" / "devices.json")
    args = parser.parse_args()
    args.app_dir.mkdir(parents=True, exist_ok=True)
    app = create_app(_NoBots(), DeviceKeyStore(args.keys), EventHub(), app_dir=args.app_dir)
    web.run_app(app, host=args.host, port=args.port, access_log=None)


if __name__ == "__main__":
    main()
