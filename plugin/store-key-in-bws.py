"""Store a value read from a file in BWS (the infrastructure project), without printing it.

Usage: store-key-in-bws.py KEY FILE NOTE
Run with the bjs-secret venv's Python (~/.local/share/bjs-secret/venv/bin/python), the same SDK
and machine token bjs-secret-set uses. bjs-secret-set itself needs a terminal for its hidden
prompt; this reads the value from a 0600 file instead.
"""

from __future__ import annotations

import os
import subprocess
import sys
import tempfile
from pathlib import Path

from bitwarden_sdk import BitwardenClient, DeviceType, client_settings_from_dict

# Bitwarden ids are machine-local settings (T-274), read with tools/local-config.sh.
LOCAL_CONFIG = Path(__file__).resolve().parents[1] / "tools" / "local-config.sh"


def local_setting(key: str) -> str:
    result = subprocess.run(["bash", str(LOCAL_CONFIG), key], capture_output=True, text=True)
    if result.returncode != 0:
        sys.exit(result.stderr.strip())
    return result.stdout.strip()


ORGANIZATION_ID = local_setting("bws.organizationId")
INFRASTRUCTURE_PROJECT = local_setting("bws.infrastructureProjectId")
TOKEN_FILE = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "bjslab" / "bws-token"


def main() -> int:
    key, path, note = sys.argv[1], Path(sys.argv[2]), sys.argv[3]
    value = path.read_text("utf-8").strip()
    if not value:
        sys.exit(f"{path} is empty")
    client = BitwardenClient(client_settings_from_dict({
        "apiUrl": "https://api.bitwarden.com",
        "identityUrl": "https://identity.bitwarden.com",
        "deviceType": DeviceType.SDK,
        "userAgent": "cockpit-radio",
    }))
    with tempfile.TemporaryDirectory() as state_dir:
        client.auth().login_access_token(TOKEN_FILE.read_text().strip(), str(Path(state_dir) / "state"))
        existing = {item.key: item.id for item in client.secrets().list(ORGANIZATION_ID).data.data}
        if key in existing:
            client.secrets().update(ORGANIZATION_ID, str(existing[key]), key, value, note, [INFRASTRUCTURE_PROJECT])
            print(f"updated {key} in BWS")
        else:
            client.secrets().create(ORGANIZATION_ID, key, value, note, [INFRASTRUCTURE_PROJECT])
            print(f"created {key} in BWS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
