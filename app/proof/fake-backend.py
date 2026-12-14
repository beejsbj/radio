#!/usr/bin/env python3
"""A throwaway contract-v0 backend with synthetic data, for the v18 emulator smoke test.

Published Radio builds talk to a baked-in URL (bjslab's tailnet address, port 8643) and have no fixture mode
(FakeBackend is test-only), so the smoke test points that address at this server instead, from
inside the emulator (see docs/proof/smoke-v18/README.md). Nothing here talks to bjslab. Every reply is made up.
It is NOT a reference for authentication: it accepts any bearer that starts with `cpr_` and never
checks it against a key store.

Stdlib only. Run:  python3 -I fake-backend.py --port 18643
Say in a message: "tool" (tool lines), "approve" (approval card), "ask" (question card),
"pick" (multi-select question); anything else gets a streamed Markdown reply. A voice turn
gets a short spoken-style reply.
"""
import argparse
import json
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

EPOCH = "smoke-fake-1"
BOTS = [
    {"id": "otto", "name": "Otto", "description": "Otto: the fake default bot.", "color": "hsl(184 68% 58%)",
     "face_url": None, "is_default": True, "voice": {"kokoro": "am_michael", "supertonic": "M1"}},
    {"id": "rose", "name": "Rose", "description": "Rose: a second fake bot.", "color": None,
     "face_url": None, "is_default": False, "voice": {"kokoro": "af_nicole", "supertonic": "F2"}},
]
LATEST = {"contract": "v0", "version_code": 18, "version_name": "0.1.18+889f0b9",
          "sha": "889f0b967e08526d7d9cfff06363fc313d8c3f6b", "sha256": "0" * 64, "size": 1,
          "summary": "fake", "published_at": "2026-12-13T21:00:29.303Z"}

APK = {"path": None}   # --apk PATH: offer that file as a newer build (versionCode 19)

lock = threading.Condition()
events = {b["id"]: [] for b in BOTS}   # bot -> list of envelopes
seq = 0
waiting = {}                            # card id -> dict(answered=None)
counter = 0


def now():
    return time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime()) + ".000Z"


def publish(bot, typ, data):
    global seq
    with lock:
        seq += 1
        env = {"v": 0, "seq": seq, "type": typ, "bot": bot, "at": now(), "data": data}
        events[bot].append(env)
        lock.notify_all()
    return env


def new_id(prefix):
    global counter
    with lock:
        counter += 1
        return "%s_%016d" % (prefix, counter)


MARKDOWN_REPLY = (
    "## Plan for today\n\n"
    "Here is a **synthetic** reply with *Markdown*:\n\n"
    "1. First step, with `inline code`\n"
    "2. Second step, with a [link](https://example.com)\n"
    "3. Third step\n\n"
    "- a bullet\n- another bullet\n\n"
    "> A quoted line.\n\n"
    "```python\nprint(\"hello from the fake backend\")\n```\n\n"
    "That's all."
)


def stream_text(bot, turn, mid, text, step=14, delay=0.12):
    for i in range(step, len(text) + step, step):
        part = text[:i]
        publish(bot, "message.delta", {"message_id": mid, "turn_id": turn, "role": "assistant",
                                         "text": part + ("" if i >= len(text) else " ▉"),
                                         "delta": text[max(0, i - step):i]})
        time.sleep(delay)
    publish(bot, "message.completed", {"message_id": mid, "turn_id": turn, "role": "assistant", "text": text})


def wait_card(cid, timeout=300):
    end = time.time() + timeout
    with lock:
        while waiting[cid]["answered"] is None and time.time() < end:
            lock.wait(1)
        return waiting[cid]["answered"]


def run_turn(bot, text, cmid, kind):
    turn = new_id("t")
    publish(bot, "message.user", {"message_id": cmid, "client_message_id": cmid, "text": text, "kind": kind})
    publish(bot, "turn.started", {"turn_id": turn, "client_message_id": cmid})
    publish(bot, "status", {"state": "working", "turn_id": turn})
    low = text.lower()
    mid = new_id("m")
    if kind == "voice_turn":
        reply = "Sure. This is a short spoken reply from the fake backend, so the call can say something."
    elif "tool" in low:
        tid = new_id("tool")
        publish(bot, "tool.started", {"tool_id": tid, "turn_id": turn, "label": "is running ls /tmp/fake…"})
        time.sleep(1.5)
        publish(bot, "tool.completed", {"tool_id": tid, "turn_id": turn})
        reply = "The tool finished. **3 files** found."
    elif "approve" in low:
        aid = new_id("a")
        waiting[aid] = {"answered": None}
        publish(bot, "approval.requested", {
            "approval_id": aid, "turn_id": turn, "command": "rm -r /tmp/fake-smoke",
            "description": "recursive delete",
            "text": "⚠️ Hermes wants to run a command that needs your OK\n\n```\nrm -r /tmp/fake-smoke\n```\nWhy it was flagged: recursive delete",
            "choices": [{"choice": "once", "label": "Allow Once", "style": "primary"},
                        {"choice": "session", "label": "Allow Session", "style": ""},
                        {"choice": "always", "label": "Always Allow", "style": ""},
                        {"choice": "deny", "label": "Deny", "style": "danger"}]})
        ans = wait_card(aid)
        publish(bot, "approval.resolved", {"approval_id": aid, "choice": ans,
                                           "outcome": "answered" if ans else "expired"})
        reply = "Got your answer: %s." % ans
    elif "pick" in low:
        qid = new_id("q")
        waiting[qid] = {"answered": None}
        publish(bot, "question.asked", {"question_id": qid, "turn_id": turn, "text": "Which regions should I use?",
                                        "choices": ["eu-west", "us-east", "ap-south"], "multi_select": True})
        ans = wait_card(qid)
        publish(bot, "question.answered", {"question_id": qid, "answer": ", ".join(ans or []), "answers": ans or [],
                                           "outcome": "answered" if ans else "expired"})
        reply = "Regions: %s." % ", ".join(ans or [])
    elif "ask" in low:
        qid = new_id("q")
        waiting[qid] = {"answered": None}
        publish(bot, "question.asked", {"question_id": qid, "turn_id": turn, "text": "Which shift should I log today?",
                                        "choices": ["Afternoon 12-5", "Evening 5-9", "Full day"], "multi_select": False})
        ans = wait_card(qid)
        publish(bot, "question.answered", {"question_id": qid, "answer": ans, "outcome": "answered" if ans else "expired"})
        reply = "Logged: %s." % ans
    else:
        reply = MARKDOWN_REPLY
    stream_text(bot, turn, mid, reply)
    publish(bot, "status", {"state": "idle", "turn_id": turn})
    publish(bot, "turn.completed", {"turn_id": turn, "client_message_id": cmid, "outcome": "success"})


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # route only, never bodies, never headers
        print("%s %s -> %s" % (self.command, urlparse(self.path).path, args[1] if len(args) > 1 else ""), flush=True)

    def send_json(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def authed(self):
        if not self.headers.get("Authorization", "").startswith("Bearer cpr_"):
            self.send_json(401, {"error": {"code": "unauthorized", "message": "A valid device key is required."}})
            return False
        return True

    def route(self):
        p = urlparse(self.path)
        return p.path.rstrip("/"), parse_qs(p.query)

    def do_GET(self):
        path, q = self.route()
        if not self.authed():
            return
        m = re.fullmatch(r"/cockpit/v0/bots/([a-z]+)/(events|history|face)", path)
        if path == "/cockpit/v0":
            return self.send_json(200, {"contract": "v0", "backend": "fake-smoke", "epoch": EPOCH})
        if path == "/cockpit/v0/bots":
            return self.send_json(200, {"contract": "v0", "bots": BOTS})
        if path == "/cockpit/v0/app/latest":
            return self.send_json(200, LATEST)
        if path == "/cockpit/v0/app/apk" and APK["path"]:
            return self.send_apk()
        if m and m.group(1) in events:
            bot, what = m.groups()
            if what == "face":
                return self.send_json(404, {"error": {"code": "not_found", "message": "No face."}})
            if what == "history":
                msgs = [
                    {"position": 1, "message_id": "h1", "client_message_id": "h1", "role": "user", "kind": "text",
                     "text": "hello (synthetic history)", "complete": True, "created_at": "2026-12-13T00:00:00.000Z"},
                    {"position": 2, "message_id": "h2", "client_message_id": None, "role": "assistant", "kind": "text",
                     "text": "Hi! This conversation is made up by the fake backend.", "complete": True,
                     "created_at": "2026-12-13T00:00:01.000Z"},
                ]
                if "before" in q:
                    msgs = []
                return self.send_json(200, {"contract": "v0", "bot": bot, "epoch": EPOCH, "messages": msgs, "next_before": None})
            return self.stream(bot, q)
        self.send_json(404, {"error": {"code": "not_found", "message": "No such route."}})

    def send_apk(self):
        import os
        size = os.path.getsize(APK["path"])
        start = 0
        rng = self.headers.get("Range", "")
        mm = re.fullmatch(r"bytes=(\d+)-", rng)
        if mm:
            start = int(mm.group(1))
        self.send_response(206 if start else 200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        self.send_header("Content-Length", str(size - start))
        if start:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, size - 1, size))
        self.send_header("X-Cockpit-Apk-Sha256", LATEST["sha256"])
        self.end_headers()
        with open(APK["path"], "rb") as f:
            f.seek(start)
            while True:
                chunk = f.read(1 << 16)
                if not chunk:
                    break
                try:
                    self.wfile.write(chunk)
                except (BrokenPipeError, ConnectionResetError):
                    return

    def stream(self, bot, q):
        after = int((q.get("after") or ["0"])[0] or 0)
        last = self.headers.get("Last-Event-ID")
        if last and last.isdigit():
            after = max(after, int(last))
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("X-Cockpit-Epoch", EPOCH)
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        try:
            self.wfile.write(b": cockpit contract v0\n\n")
            self.wfile.flush()
            idle = 0
            while True:
                with lock:
                    batch = [e for e in events[bot] if e["seq"] > after]
                    if not batch:
                        lock.wait(1)
                        idle += 1
                if batch:
                    for e in batch:
                        self.wfile.write(("id: %d\nevent: %s\ndata: %s\n\n" % (e["seq"], e["type"], json.dumps(e))).encode())
                        after = e["seq"]
                    self.wfile.flush()
                    idle = 0
                elif idle >= 15:
                    self.wfile.write(b": ping\n\n")
                    self.wfile.flush()
                    idle = 0
        except (BrokenPipeError, ConnectionResetError):
            pass

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n else b"{}"
        try:
            return json.loads(raw)
        except ValueError:
            return {}

    def do_POST(self):
        path, _ = self.route()
        if not self.authed():
            return
        b = self.body()
        m = re.fullmatch(r"/cockpit/v0/bots/([a-z]+)/messages", path)
        if m and m.group(1) in events:
            bot = m.group(1)
            cmid = b.get("client_message_id") or new_id("c")
            kind = b.get("kind") or "text"
            threading.Thread(target=run_turn, args=(bot, str(b.get("text", "")), cmid, kind), daemon=True).start()
            return self.send_json(202, {"accepted": True, "bot": bot, "kind": kind, "message_id": cmid, "client_message_id": cmid})
        m = re.fullmatch(r"/cockpit/v0/bots/([a-z]+)/(approvals|questions)/([A-Za-z0-9_]+)", path)
        if m and m.group(3) in waiting:
            cid = m.group(3)
            ans = b.get("choice") if m.group(2) == "approvals" else (b.get("answers") if "answers" in b else b.get("answer"))
            with lock:
                waiting[cid]["answered"] = ans
                lock.notify_all()
            key = "approval_id" if m.group(2) == "approvals" else "question_id"
            return self.send_json(200, {"answered": True, "bot": m.group(1), key: cid})
        self.send_json(404, {"error": {"code": "unknown_card" if ("approvals" in path or "questions" in path) else "not_found",
                                       "message": "Not found."}})

    def do_PUT(self):
        if self.authed():
            self.body()
            self.send_json(200, {"registered": True})

    def do_DELETE(self):
        if self.authed():
            self.send_json(200, {"registered": False})


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=18643)
    ap.add_argument("--apk", help="offer this APK as a newer build (versionCode 19) at /app/latest and /app/apk")
    ap.add_argument("--apk-sha256", help="sha256 to advertise for --apk (default: the file's real one)")
    a = ap.parse_args()
    if a.apk:
        import hashlib, os
        APK["path"] = a.apk
        LATEST.update(version_code=19, version_name="0.1.19+smoke", size=os.path.getsize(a.apk),
                      sha256=a.apk_sha256 or hashlib.sha256(open(a.apk, "rb").read()).hexdigest(),
                      summary="smoke test: the same bytes as v18, offered as a newer build")
    srv = ThreadingHTTPServer(("127.0.0.1", a.port), H)
    srv.daemon_threads = True
    print("fake backend on 127.0.0.1:%d" % a.port, flush=True)
    srv.serve_forever()
