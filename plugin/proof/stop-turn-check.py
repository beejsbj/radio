#!/usr/bin/env python3
"""Live check for T-301: stop one running turn through the plugin, and see it end. This starts a REAL bot turn
(a long, harmless, synthetic request), so it bills: run it only with Burooj's yes.

  stop-turn-check.py KEY_FILE BOT [BASE_URL]

It opens the bot's event stream, sends one long synthetic request, waits for ``turn.started``, asks the plugin to
stop that turn, and prints counts and timings only (never the reply): the stop's answer, the seconds from the stop to
``turn.completed``, how many replies of that turn completed after the stop (must be 0), and what the same stop says a
second time. It stops only the turn of
the message it sent (matched on ``client_message_id``).
Exit 0 (PASS) when the stop answered ``stopping``, the turn completed within 60 s of it, no reply of that turn completed
after the stop, and a second stop answered ``already_finished``. Exit 1 (FAIL) when it answered ``stopping`` and a reply
still completed, or answered with an error. Exit 3 (INCONCLUSIVE) when the first stop answered ``already_finished``: the
reply had gone out before the stop, as the contract allows, so nothing was tested; rerun with a longer prompt. (2 is
the usage error.) The key is read from the file and never printed.
"""
import http.client
import json
import sys
import threading
import time
import urllib.parse
import uuid

PROMPT = ("Count out loud from 1 to 400, one number per line, and after each number add one short sentence "
          "about the number. Do not use any tools.")


EXIT = {"PASS": 0, "FAIL": 1, "INCONCLUSIVE": 3}  # 2 is the usage error


def verdict(code, body, seconds, again_code, again, after):
    """PASS, FAIL or INCONCLUSIVE, from what the first stop answered (``code``, ``body``), the seconds to
    ``turn.completed`` (None if it never came), what a second stop answered, and ``after``: replies of that turn
    completed after the stop.

    - ``already_finished`` first: the reply had gone out before the stop, as the contract allows, so the stop
      was never tested: INCONCLUSIVE, whatever ``after`` is.
    - ``stopping``: PASS only if no reply of the turn completed after the stop, the turn completed within 60 s,
      and a second stop answered ``already_finished``; a stop that is acknowledged while the reply still goes out
      has not stopped the turn, so that is FAIL.
    - Anything else (an error, 404, 503): FAIL."""
    if code == 200 and body.get("result") == "already_finished":
        return "INCONCLUSIVE"
    ok = code == 200 and body.get("result") == "stopping" and seconds is not None and seconds <= 60 \
        and after == 0 and again_code == 200 and again.get("result") == "already_finished"
    return "PASS" if ok else "FAIL"


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    key = open(sys.argv[1]).read().strip()
    bot = sys.argv[2]
    base = sys.argv[3] if len(sys.argv) > 3 else None
    if base is None:
        import subprocess
        here = __file__.rsplit("/", 1)[0]
        base = subprocess.check_output([f"{here}/../../tools/local-config.sh", "cockpit.backendUrl"], text=True).strip()
    url = urllib.parse.urlsplit(base)
    headers = {"Authorization": f"Bearer {key}"}

    def conn(timeout=90):
        cls = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
        return cls(url.hostname, url.port, timeout=timeout)

    events, lock = [], threading.Lock()

    def listen():
        c = conn(timeout=150)
        c.request("GET", f"{url.path}/bots/{bot}/events", headers=headers)
        resp = c.getresponse()
        for raw in resp:
            line = raw.decode("utf-8", "replace").strip()
            if line.startswith("data: "):
                with lock:
                    events.append((time.monotonic(), json.loads(line[6:])))

    threading.Thread(target=listen, daemon=True).start()
    time.sleep(1)

    def post(path, body=None):
        c = conn()
        data = json.dumps(body) if body is not None else None
        c.request("POST", f"{url.path}{path}", body=data, headers={**headers, "Content-Type": "application/json"})
        resp = c.getresponse()
        return resp.status, json.loads(resp.read() or b"{}")

    cid = "proof-" + uuid.uuid4().hex[:8]
    status, _ = post(f"/bots/{bot}/messages", {"text": PROMPT, "client_message_id": cid})
    print(f"send -> {status}")

    def wait(kind, since=0.0, seconds=60, mine=None):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            with lock:
                for at, e in events:
                    if e.get("type") == kind and at >= since and (mine is None or mine(e)):
                        return at, e
            time.sleep(0.1)
        return None, None

    # Only the turn of the message just sent: any other turn of this bot is not ours to stop.
    _, started = wait("turn.started", mine=lambda e: e["data"].get("client_message_id") == cid)
    if started is None:
        print("no turn.started in 60 s")
        return 1
    time.sleep(3)  # let the turn get going, so there is something to stop
    turn_id = started["data"]["turn_id"]
    stopped_at = time.monotonic()
    code, body = post(f"/bots/{bot}/turns/{turn_id}/stop")
    print(f"stop -> {code} result={body.get('result')}")
    done_at, _ = wait("turn.completed", since=stopped_at, seconds=60, mine=lambda e: e["data"].get("turn_id") == turn_id)
    seconds = None if done_at is None else round(done_at - stopped_at, 1)
    with lock:
        after = sum(1 for at, e in events if at >= stopped_at and e.get("type") == "message.completed"
                    and e["data"].get("role") == "assistant" and e["data"].get("turn_id") == turn_id)
    again_code, again = post(f"/bots/{bot}/turns/{turn_id}/stop")
    print(f"seconds from stop to turn.completed={seconds}  replies of this turn completed after the stop={after} (must be 0)")
    print(f"stop again -> {again_code} result={again.get('result')}")
    result = verdict(code, body, seconds, again_code, again, after)
    print(result)
    if result == "INCONCLUSIVE":
        print("the turn had already finished when it was stopped, so nothing was tested: rerun with a longer prompt")
    return EXIT[result]


if __name__ == "__main__":
    sys.exit(main())
