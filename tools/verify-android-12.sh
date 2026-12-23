#!/usr/bin/env bash
# Repeatable Android 12 (Galaxy S10) MCP verification script.
#
# Usage (from repo root, inside tools/with-phone.sh):
#   ANDROID_SERIAL=<s10-serial> tools/with-phone.sh tools/verify-android-12.sh
#
# Optional env:
#   MCP_PORT=8473             Local/device MCP port
#   SKIP_PERMISSIONS=0        Set to 1 to skip granting runtime permissions via adb
#   VERIFY_OUT=<dir>          Directory for JSON summary & screenshot proof (default: mktemp)
#
# Never prints bearer tokens, device serials, network addresses, or personal data.

set -euo pipefail

APP_ID="dev.burooj.cockpitradio"
MCP_PORT="${MCP_PORT:-8473}"
LOCAL_PORT="${LOCAL_PORT:-$MCP_PORT}"
SKIP_PERMISSIONS="${SKIP_PERMISSIONS:-0}"
OUT_DIR="${VERIFY_OUT:-$(mktemp -d "${TMPDIR:-/tmp}/radio-a12-verify.XXXXXX")}"
mkdir -p "$OUT_DIR"

if [ -z "${ANDROID_SERIAL:-}" ]; then
    echo "ERROR: ANDROID_SERIAL must be set to the Galaxy S10 serial." >&2
    exit 64
fi

MODEL="$(timeout 10 adb shell getprop ro.product.model | tr -d '\r')"
SDK="$(timeout 10 adb shell getprop ro.build.version.sdk | tr -d '\r')"
echo "Target model: $MODEL (API $SDK)"
if [ "$MODEL" != "SM-G973W" ]; then
    echo "ERROR: Refusing to run on '$MODEL' (expected SM-G973W)." >&2
    exit 65
fi

FORWARD_ADDED=0
SERVER_STARTED=0
ORIG_TOKEN=""
NOTIF_TAG="radio_a12_verify"

cleanup() {
    set +e
    timeout 10 adb shell cmd notification cancel "$NOTIF_TAG" >/dev/null 2>&1 || true
    if [ "$SERVER_STARTED" -eq 1 ]; then
        timeout 15 adb shell am start \
            -n "$APP_ID/com.danielealbano.androidremotecontrolmcp.services.mcp.AdbServiceTrampolineActivity" \
            --es action stop >/dev/null 2>&1 || true
        sleep 1
    fi
    if [ "$FORWARD_ADDED" -eq 1 ]; then
        timeout 10 adb forward --remove "tcp:$LOCAL_PORT" >/dev/null 2>&1 || true
    fi
    timeout 10 adb shell svc power stayon false >/dev/null 2>&1 || true
    timeout 10 adb shell input keyevent 223 >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "Keeping screen on and waking device..."
timeout 10 adb shell svc power stayon true
timeout 10 adb shell input keyevent 224
sleep 1
timeout 10 adb shell wm dismiss-keyguard >/dev/null 2>&1 || true

if [ "$SKIP_PERMISSIONS" != "1" ]; then
    echo "Granting runtime permissions for safe MCP tools..."
    PERMS=(
        android.permission.CAMERA
        android.permission.RECORD_AUDIO
        android.permission.ACCESS_FINE_LOCATION
        android.permission.ACCESS_COARSE_LOCATION
        android.permission.READ_CONTACTS
        android.permission.WRITE_CONTACTS
        android.permission.READ_PHONE_STATE
        android.permission.CALL_PHONE
        android.permission.ANSWER_PHONE_CALLS
        android.permission.READ_CALL_LOG
        android.permission.READ_PHONE_NUMBERS
        android.permission.READ_SMS
        android.permission.SEND_SMS
        android.permission.RECEIVE_SMS
        android.permission.READ_CALENDAR
        android.permission.WRITE_CALENDAR
        android.permission.READ_EXTERNAL_STORAGE
    )
    for perm in "${PERMS[@]}"; do
        timeout 10 adb shell pm grant "$APP_ID" "$perm" >/dev/null 2>&1 || true
    done

    # Enable accessibility service & notification listener while preserving any existing entries.
    ACC_SVC="$APP_ID/com.danielealbano.androidremotecontrolmcp.services.accessibility.McpAccessibilityService"
    CUR_ACC="$(timeout 10 adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
    case ":$CUR_ACC:" in
        *":$ACC_SVC:"*) ;;
        ":null:"|"::") timeout 10 adb shell settings put secure enabled_accessibility_services "$ACC_SVC" ;;
        *) timeout 10 adb shell settings put secure enabled_accessibility_services "$CUR_ACC:$ACC_SVC" ;;
    esac
    timeout 10 adb shell settings put secure accessibility_enabled 1

    NLS_SVC="$APP_ID/com.danielealbano.androidremotecontrolmcp.services.notifications.McpNotificationListenerService"
    timeout 10 adb shell cmd notification allow_listener "$NLS_SVC" >/dev/null 2>&1 || true
    CUR_NLS="$(timeout 10 adb shell settings get secure enabled_notification_listeners | tr -d '\r')"
    case ":$CUR_NLS:" in
        *":$NLS_SVC:"*) ;;
        ":null:"|"::") timeout 10 adb shell settings put secure enabled_notification_listeners "$NLS_SVC" ;;
        *) timeout 10 adb shell settings put secure enabled_notification_listeners "$CUR_NLS:$NLS_SVC" ;;
    esac
    sleep 3
fi

TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"

echo "Configuring and starting MCP server..."
timeout 15 adb shell am broadcast \
    -a com.danielealbano.androidremotecontrolmcp.ADB_CONFIGURE \
    -n "$APP_ID/com.danielealbano.androidremotecontrolmcp.services.mcp.AdbConfigReceiver" \
    --es bearer_token "$TOKEN" \
    --es binding_address "127.0.0.1" \
    --ei port "$MCP_PORT" >/dev/null

sleep 1
timeout 15 adb shell am start \
    -n "$APP_ID/com.danielealbano.androidremotecontrolmcp.services.mcp.AdbServiceTrampolineActivity" \
    --es action start >/dev/null
SERVER_STARTED=1

timeout 10 adb forward "tcp:$LOCAL_PORT" "tcp:$MCP_PORT"
FORWARD_ADDED=1

# Wait up to 25 seconds for /mcp to answer initialize.
READY=0
for _ in $(seq 1 25); do
    if python3 - "$LOCAL_PORT" "$TOKEN" <<'PY' >/dev/null 2>&1
import json, sys, urllib.request
port, token = sys.argv[1], sys.argv[2]
req = urllib.request.Request(
    f"http://127.0.0.1:{port}/mcp",
    data=json.dumps({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": {
            "protocolVersion": "2024-11-05",
            "capabilities": {},
            "clientInfo": {"name": "radio-a12-verify", "version": "1.0"},
        },
    }).encode(),
    headers={
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "Authorization": f"Bearer {token}",
    },
    method="POST",
)
with urllib.request.urlopen(req, timeout=3) as resp:
    assert resp.status == 200
PY
    then
        READY=1
        break
    fi
    sleep 1
done

if [ "$READY" -ne 1 ]; then
    echo "ERROR: MCP server did not respond within 25s." >&2
    exit 1
fi

echo "Running MCP verification suite (output dir: $OUT_DIR)..."
MCP_URL="http://127.0.0.1:$LOCAL_PORT/mcp" \
MCP_TOKEN="$TOKEN" \
NOTIF_TAG="$NOTIF_TAG" \
VERIFY_OUT="$OUT_DIR" \
python3 "$(dirname "$0")/verify-android-12.py"
