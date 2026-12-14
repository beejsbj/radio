#!/usr/bin/env bash
# T-221, the publish half of criterion 2, without the live gateway and without the phone: the
# plugin's own publisher, with the real write-only token read from Bitwarden at runtime, posts a
# reply push, encrypted to a throwaway key, to a random UnifiedPush-shaped topic on Burooj's ntfy
# server, and the server accepts it.
#
#   plugin/proof/ntfy-publish-check.sh
#
# Run it on bjslab from a checkout of the branch. Nothing is subscribed to the topic, so nothing
# reaches a phone; ntfy keeps the message for 24 hours and then deletes it. The token is never
# printed. Exit 0 only when ntfy answered 2xx.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
hermes_python="${HERMES_PYTHON:-$HOME/.hermes/hermes-agent/venv/bin/python}"
[ -x "$hermes_python" ] || hermes_python=python3
export PATH="$HOME/.local/bin:$PATH"
# The id (not the value) of NTFY_COCKPIT_RADIO_TOKEN in Bitwarden, from this machine's private settings (T-274).
NTFY_SECRET_ID="$("$here/../tools/local-config.sh" bws.ntfyTokenSecretId)"
export NTFY_SECRET_ID
PYTHONPATH="$here" exec "$hermes_python" -I -c '
import asyncio, os, secrets, sys
sys.path.insert(0, os.environ["PYTHONPATH"])
import base64
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cockpit import webpush
from cockpit.ntfy import NtfyPublisher, NtfyToken, OK, encode_payload
from cockpit.push import validate_endpoint

BASE = "https://ntfy.burooj.dev"
SECRET_ID = os.environ["NTFY_SECRET_ID"]  # Bitwarden NTFY_COCKPIT_RADIO_TOKEN (an id, not the token)
endpoint = validate_endpoint(f"{BASE}/upT221check{secrets.token_urlsafe(9)}?up=1", BASE)
# A throwaway phone: a fresh key pair and auth secret, as the connector library would make.
b64 = lambda raw: base64.urlsafe_b64encode(raw).rstrip(b"=").decode()
public = ec.generate_private_key(ec.SECP256R1()).public_key().public_bytes(
    serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
text = "T-221 publish check: nobody is subscribed to this topic."
plaintext = encode_payload({"v": 0, "kind": "reply", "bot": "otto", "message_id": "m_t221_check", "at": "2026-12-13T00:00:00Z"}, text)
body = webpush.encrypt(plaintext, b64(public), b64(os.urandom(16)))
assert text.encode() not in body and b"otto" not in body

# And one as large as a push can be: ntfy must take a 4,096-byte binary body (its message-size-limit).
big = webpush.encrypt(encode_payload({"v": 0, "kind": "reply", "bot": "otto", "message_id": "m_t221_big", "at": "2026-12-13T00:00:00Z"}, "a\n" * 4000), b64(public), b64(os.urandom(16)))
assert len(big) == 4096, len(big)

async def main():
    token = NtfyToken(secret_id=SECRET_ID)
    publisher = NtfyPublisher(BASE, token)
    result = await publisher.publish(endpoint, body)
    print(f"published to ntfy: {result == OK} ({len(body)} encrypted bytes; topic not shown)")
    result_big = await publisher.publish(endpoint, big)
    print(f"published a full-size push: {result_big == OK} ({len(big)} encrypted bytes)")
    return 0 if result == OK and result_big == OK else 1

sys.exit(asyncio.run(main()))
'
