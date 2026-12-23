#!/usr/bin/env python3
"""
Repeatable Android 12 MCP tool verification harness.

Auto-detects the MCP server's device slug prefix (e.g. "android_"), runs every core phone
proof (each verified via a fresh get_screen_state or screenshot, never trusting the tool
reply alone), then exercises every remaining safe read-only tool.
Prints ONLY non-sensitive summaries (counts, pass/fail, error category).
"""

import base64
import json
import os
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

MCP_URL = os.environ["MCP_URL"]
MCP_TOKEN = os.environ["MCP_TOKEN"]
NOTIF_TAG = os.environ.get("NOTIF_TAG", "radio_a12_verify")
OUT_DIR = Path(os.environ.get("VERIFY_OUT", "/tmp/radio-a12-verify"))
OUT_DIR.mkdir(parents=True, exist_ok=True)

_req_id = 0
_prefix = ""


def rpc(method: str, params: dict | None = None, timeout: int = 25) -> dict:
    global _req_id
    _req_id += 1
    payload = {"jsonrpc": "2.0", "id": _req_id, "method": method}
    if params is not None:
        payload["params"] = params
    req = urllib.request.Request(
        MCP_URL,
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "Authorization": f"Bearer {MCP_TOKEN}",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8")
    if raw.lstrip().startswith("{"):
        return json.loads(raw)
    for line in raw.splitlines():
        if line.startswith("data:"):
            data = line[5:].strip()
            if data:
                return json.loads(data)
    raise RuntimeError(f"Unparseable MCP response (len={len(raw)})")


def tname(base: str) -> str:
    return f"{_prefix}{base}"


def call_tool(base: str, arguments: dict | None = None, timeout: int = 25) -> tuple[bool, list[dict], str]:
    resp = rpc("tools/call", {"name": tname(base), "arguments": arguments or {}}, timeout=timeout)
    if "error" in resp:
        msg = resp["error"].get("message", "rpc error")
        return False, [], msg
    result = resp.get("result", {})
    content = result.get("content", [])
    is_error = bool(result.get("isError", False))
    text = "\n".join(c.get("text", "") for c in content if c.get("type") == "text")
    return (not is_error), content, text


def fresh_screen(include_screenshot: bool = False) -> tuple[bool, str, bytes | None]:
    ok, content, text = call_tool(
        "get_screen_state",
        {"include_screenshot": include_screenshot},
        timeout=25,
    )
    img_bytes = None
    for item in content:
        if item.get("type") == "image" and item.get("data"):
            img_bytes = base64.b64decode(item["data"])
            break
    return ok, text, img_bytes


def adb(*args: str, timeout: int = 10) -> subprocess.CompletedProcess:
    return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout, check=False)


def record(results: dict, name: str, passed: bool, detail: str) -> None:
    status = "PASS" if passed else "FAIL"
    print(f"[{status}] {name}: {detail}")
    results[name] = {"passed": passed, "detail": detail}


def main() -> int:
    global _prefix
    rpc(
        "initialize",
        {
            "protocolVersion": "2024-11-05",
            "capabilities": {},
            "clientInfo": {"name": "radio-a12-verify", "version": "1.0"},
        },
    )
    tools_resp = rpc("tools/list")
    raw_tools = {t["name"]: t for t in tools_resp.get("result", {}).get("tools", [])}
    for name in raw_tools:
        if name.endswith("get_screen_state"):
            _prefix = name[: -len("get_screen_state")]
            break
    print(f"Listed {len(raw_tools)} MCP tools (prefix='{_prefix}').")
    tools = {name[len(_prefix) :]: schema for name, schema in raw_tools.items() if name.startswith(_prefix)}

    proofs: dict[str, dict] = {}
    safe_tools: dict[str, dict] = {}

    # Reset Settings so the run is deterministic regardless of previous scroll/navigation state.
    adb("shell", "am force-stop com.android.settings")
    time.sleep(0.5)

    def dismiss_accidental_touch_if_present(screen_text: str) -> str:
        if "Accidental touch protection" not in screen_text:
            return screen_text
        # Determine actual display size (S10 can run 1080x2280 or 1440x3040) and swipe the lock
        # circle horizontally to dismiss Samsung's overlay.
        size_out = adb("shell", "wm size").stdout
        w, h = 1080, 2280
        for token in size_out.replace(":", " ").split():
            if "x" in token and token.replace("x", "").isdigit():
                parts = token.split("x")
                w, h = int(parts[0]), int(parts[1])
        # Use MCP swipe across the lock circle (~50% -> 95% X, ~68.5% Y), then retry slightly lower.
        for y_frac in (0.685, 0.70, 0.66):
            x1, y1, x2 = int(w * 0.50), int(h * y_frac), int(w * 0.95)
            adb("shell", f"input swipe {x1} {y1} {x2} {y1} 400")
            time.sleep(0.8)
            _, updated, _ = fresh_screen()
            if "Accidental touch protection" not in updated:
                print(f"Dismissed Accidental touch protection (w={w}, h={h}, y={y1}).")
                return updated
        print("Warning: Accidental touch protection overlay is still visible.")
        return updated

    # ── Proof 1: open an app (Settings) ──
    ok, _, msg = call_tool("open_app", {"package_id": "com.android.settings"})
    time.sleep(2.5)
    s_ok, screen1, _ = fresh_screen()
    screen1 = dismiss_accidental_touch_if_present(screen1)
    opened_settings = ok and s_ok and ("com.android.settings" in screen1 or "Settings" in screen1)
    detail1 = f"tool_ok={ok}, screen_has_settings={opened_settings}"
    if not opened_settings:
        detail1 += f", err={msg[:100]}"
    record(proofs, "open_app", opened_settings, detail1)

    # ── Proof 2: scroll screen ──
    s_before = screen1
    ok, _, smsg = call_tool("scroll", {"direction": "down"})
    time.sleep(1.0)
    s_ok, s_after, _ = fresh_screen()
    scroll_changed = ok and s_ok and (s_after != s_before)
    detail2 = f"tool_ok={ok}, screen_changed={s_after != s_before}"
    if not scroll_changed:
        detail2 += f", err={smsg[:100]}"
    record(proofs, "scroll", scroll_changed, detail2)

    # Scroll back up twice so Samsung's collapsing header expands and Search is visible.
    call_tool("scroll", {"direction": "up"})
    time.sleep(0.6)
    call_tool("scroll", {"direction": "up"})
    time.sleep(1.0)

    # ── Proof 3: tap a named button ("Search settings" in Settings) ──
    _, pre_tap_screen, _ = fresh_screen()
    dismiss_accidental_touch_if_present(pre_tap_screen)
    tap_ok = False
    tap_detail = "button not found"
    for candidate_by, candidate_val in [("content_desc", "Search settings"), ("content_desc", "Search")]:
        c_ok, _, c_msg = call_tool("click_node", {"by": candidate_by, "value": candidate_val})
        if c_ok:
            time.sleep(1.2)
            s_ok, screen_search, _ = fresh_screen()
            has_edit = "EditText" in screen_search or "search_src_text" in screen_search
            tap_ok = s_ok and has_edit
            tap_detail = f"by={candidate_by}:{candidate_val}, search_field_visible={has_edit}"
            break
        tap_detail = f"by={candidate_by}:{candidate_val} failed: {c_msg[:100]}"
    record(proofs, "tap_named_button", tap_ok, tap_detail)

    # ── Proof 4: type into a field (append, insert, replace, clear) ──
    if tap_ok:
        # Locate the editable field's node_id and class_name from the fresh screen state
        # so this works on Samsung One UI where the widget may be AutoCompleteTextView or EditText.
        field_selector = None
        for line in screen_search.splitlines():
            if "search_src_text" in line:
                field_selector = {"by": "resource_id", "value": "search_src_text"}
                break
        if field_selector is None:
            field_selector = {"by": "class_name", "value": "EditText"}
        print(f"Typing target selector: {field_selector}")
        call_tool("type_clear_text", dict(field_selector))
        time.sleep(0.4)

        a_ok, _, a_msg = call_tool("type_append_text", {**field_selector, "text": "alpha"})
        time.sleep(0.5)
        _, sa, _ = fresh_screen()
        append_verified = a_ok and ("alpha" in sa)
        record(
            proofs,
            "type_append_text",
            append_verified,
            f"tool_ok={a_ok}, screen_has_alpha={'alpha' in sa}" + ("" if append_verified else f", err={a_msg[:140]}"),
        )

        i_ok, _, i_msg = call_tool("type_insert_text", {**field_selector, "text": "BETA ", "offset": 0})
        time.sleep(0.5)
        _, si, _ = fresh_screen()
        insert_verified = i_ok and ("BETA alpha" in si)
        record(
            proofs,
            "type_insert_text",
            insert_verified,
            f"tool_ok={i_ok}, screen_has_combined={'BETA alpha' in si}"
            + ("" if insert_verified else f", err={i_msg[:140]}"),
        )

        r_ok, _, r_msg = call_tool("type_replace_text", {**field_selector, "search": "alpha", "new_text": "gamma"})
        time.sleep(0.5)
        _, sr, _ = fresh_screen()
        replace_verified = r_ok and ("BETA gamma" in sr)
        record(
            proofs,
            "type_replace_text",
            replace_verified,
            f"tool_ok={r_ok}, screen_has_replaced={'BETA gamma' in sr}"
            + ("" if replace_verified else f", err={r_msg[:140]}"),
        )

        c_ok, _, c_msg = call_tool("type_clear_text", dict(field_selector))
        time.sleep(0.5)
        _, sc, _ = fresh_screen()
        clear_verified = c_ok and ("BETA gamma" not in sc)
        record(
            proofs,
            "type_clear_text",
            clear_verified,
            f"tool_ok={c_ok}, text_gone={'BETA gamma' not in sc}" + ("" if clear_verified else f", err={c_msg[:140]}"),
        )

        # Also prove refusal is reported plainly on a non-editable element.
        ref_ok, _, ref_msg = call_tool("type_append_text", {"by": "content_desc", "value": "Navigate up", "text": "x"})
        refusal_clear = (not ref_ok) and bool(ref_msg)
        record(
            proofs,
            "type_refuses_non_editable",
            refusal_clear,
            f"tool_ok={ref_ok}, msg={ref_msg[:120]}",
        )
    else:
        record(proofs, "type_append_text", False, "skipped because search field did not open")

    # ── Proof 5: go back ──
    s_before_back_ok, s_before_back, _ = fresh_screen()
    b_ok, _, bmsg = call_tool("press_back")
    time.sleep(1.0)
    s_after_back_ok, s_after_back, _ = fresh_screen()
    back_ok = b_ok and s_before_back_ok and s_after_back_ok and (s_after_back != s_before_back)
    record(
        proofs,
        "press_back",
        back_ok,
        f"tool_ok={b_ok}, screen_changed={s_after_back != s_before_back}"
        + ("" if back_ok else f", err={bmsg[:100]}"),
    )

    # ── Proof 6: read an invented notification ──
    if "notification_list" in tools:
        post = adb("shell", f"cmd notification post -t 'Radio Test' '{NOTIF_TAG}' 'Invented sample 42'")
        time.sleep(2.0)
        n_ok, _, n_text = call_tool("notification_list", {"package_name": "com.android.shell", "limit": 20})
        if not (n_ok and ("Radio Test" in n_text) and ("Invented sample 42" in n_text)):
            # Also try unfiltered list in case shell package name differs on this build.
            n_ok2, _, n_text2 = call_tool("notification_list", {"limit": 50})
            if n_ok2 and ("Radio Test" in n_text2) and ("Invented sample 42" in n_text2):
                n_ok, n_text = n_ok2, n_text2
        found = n_ok and ("Radio Test" in n_text) and ("Invented sample 42" in n_text)
        detail_n = f"tool_ok={n_ok}, found_invented_notification={found}, post_rc={post.returncode}"
        if not found:
            post_err = (post.stderr or post.stdout).strip()[:80]
            detail_n += f", post_out='{post_err}', n_len={len(n_text)}"
        record(proofs, "notification_list", found, detail_n)
        adb("shell", f"cmd notification cancel '{NOTIF_TAG}'")
    else:
        record(proofs, "notification_list", False, "tool not registered")

    # ── Proof 7: take a screenshot ──
    ss_ok, ss_text, img_bytes = fresh_screen(include_screenshot=True)
    valid_img = False
    img_kind = "none"
    if img_bytes:
        if img_bytes.startswith(b"\x89PNG"):
            valid_img, img_kind = True, "png"
        elif img_bytes.startswith(b"\xff\xd8\xff"):
            valid_img, img_kind = True, "jpeg"
        elif img_bytes.startswith(b"RIFF") and img_bytes[8:12] == b"WEBP":
            valid_img, img_kind = True, "webp"
        else:
            img_kind = f"unknown({len(img_bytes)}B)"
        if valid_img:
            (OUT_DIR / f"screenshot.{img_kind}").write_bytes(img_bytes)
    record(
        proofs,
        "screenshot",
        ss_ok and valid_img and len(img_bytes or b"") > 1024,
        f"tool_ok={ss_ok}, kind={img_kind}, bytes={len(img_bytes or b'')}"
        + ("" if (ss_ok and valid_img) else f", err={ss_text[:100]}"),
    )

    # ── Safe read-only sweep over remaining tools ──
    # Also find first camera id so we can safely test camera resolution tools.
    cam_id = None
    c_ok, _, c_text = call_tool("list_cameras", {})
    if c_ok:
        try:
            # Parse camera id from JSON text if present.
            for line in c_text.splitlines():
                line = line.strip()
                if line.startswith("{") or line.startswith("["):
                    data = json.loads(c_text[c_text.index(line[0]) :])
                    items = data if isinstance(data, list) else data.get("cameras", [])
                    if items and isinstance(items[0], dict):
                        cam_id = items[0].get("id") or items[0].get("camera_id")
                    break
        except Exception:
            pass

    SAFE_CALLS: list[tuple[str, dict]] = [
        ("get_screen_state", {}),
        ("find_nodes", {"by": "class_name", "value": "View"}),
        ("wait_for_node", {"by": "text", "value": "Settings", "timeout": 2000}),
        ("wait_for_idle", {"timeout": 2000}),
        ("dismiss_keyboard", {}),
        ("list_apps", {}),
        ("list_storage_locations", {}),
        ("list_files", {"location_id": "builtin:downloads"}),
        ("list_files", {"location_id": "builtin:pictures"}),
        ("list_files", {"location_id": "builtin:music"}),
        ("list_cameras", {}),
        ("get_location", {}),
        ("list_contact_accounts", {}),
        ("search_contacts", {"query": "zzz_no_match_radio_test", "limit": 5}),
        ("list_contact_groups", {}),
        ("list_phone_accounts", {}),
        ("get_call_state", {}),
        ("search_call_log", {"limit": 5}),
        ("list_sms", {"limit": 5}),
        ("list_calendars", {}),
        ("search_calendar_events", {"start": "2026-01-01T00:00:00Z", "end": "2026-01-02T00:00:00Z"}),
        ("get_shared_content", {}),
        ("get_clipboard", {}),
        ("shell_list", {}),
    ]
    if "get_sim_phone_numbers" in tools:
        safe_tools["get_sim_phone_numbers"] = {
            "status": "SKIP",
            "detail": "registered; skipped (requires confirm=true to read device phone numbers)",
        }
        print("[SKIP] get_sim_phone_numbers: registered; skipped (requires confirm=true)")
    if cam_id is not None:
        SAFE_CALLS.append(("list_camera_photo_resolutions", {"camera_id": str(cam_id)}))
        SAFE_CALLS.append(("list_camera_video_resolutions", {"camera_id": str(cam_id)}))

    for tool_name, args in SAFE_CALLS:
        label = f"{tool_name}({args['location_id']})" if "location_id" in args else tool_name
        if tool_name not in tools:
            safe_tools[label] = {"status": "HIDDEN", "detail": "not registered"}
            print(f"[HIDDEN] {label}")
            continue
        try:
            ok, _, text = call_tool(tool_name, args, timeout=20)
            if ok:
                detail = f"ok ({len(text)} chars)"
            else:
                first = text.splitlines()[0][:140] if text else "error"
                detail = f"err: {first}"
            safe_tools[label] = {"status": "PASS" if ok else "FAIL", "detail": detail}
            print(f"[{'PASS' if ok else 'FAIL'}] {label}: {detail}")
        except Exception as exc:
            safe_tools[label] = {"status": "FAIL", "detail": f"exception: {type(exc).__name__}"}
            print(f"[FAIL] {label}: exception {type(exc).__name__}")

    summary = {
        "tool_count": len(raw_tools),
        "prefix": _prefix,
        "tools": sorted(raw_tools.keys()),
        "proofs": proofs,
        "safe_tools": safe_tools,
    }
    (OUT_DIR / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print(f"\nSummary written to {OUT_DIR / 'summary.json'}")
    proof_failures = [k for k, v in proofs.items() if not v["passed"]]
    print(f"Core proofs: {len(proofs) - len(proof_failures)}/{len(proofs)} passed.")
    return 0 if not proof_failures else 1


if __name__ == "__main__":
    sys.exit(main())
