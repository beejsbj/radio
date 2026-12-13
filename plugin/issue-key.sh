#!/usr/bin/env bash
# Issue Radio's device key on bjslab and store it in Bitwarden, without printing it.
#
#   plugin/issue-key.sh radio-s23 /home/admin/.cache/cockpit-radio/radio-s23.key
#
# Writes the key to the given new file (0600) for the one-time provisioning step
# (app/install-on-phone.sh), and to BWS as COCKPIT_RADIO_DEVICE_KEY. Delete the file once the phone
# has it. Issuing again for the same device revokes its earlier key.
# Revoke: python3 -m cockpit.keys --store ~/.hermes/plugin-data/cockpit/devices.json revoke radio-s23
# (run from ~/.hermes/plugins); takes effect on the next request, no restart.
set -euo pipefail
device="${1:?device id}"
key_file="${2:?path for the new key file}"
here="$(cd "$(dirname "$0")" && pwd)"
store="${HOME}/.hermes/plugin-data/cockpit/devices.json"
(cd "$HOME/.hermes/plugins" && python3 -m cockpit.keys --store "$store" issue "$device" --key-file "$key_file")
"$HOME/.local/share/bjs-secret/venv/bin/python" "$here/store-key-in-bws.py" COCKPIT_RADIO_DEVICE_KEY "$key_file" \
  "Cockpit Radio device key for $device (cockpit plugin on bjslab; revoke with python3 -m cockpit.keys)"
