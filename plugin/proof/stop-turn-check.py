#!/usr/bin/env python3
"""Live check for T-301: stop one running turn through the plugin, and see that the bot stops generating. This
starts a REAL bot turn (a long, harmless, synthetic request), so it bills: run it only with Burooj's yes.

  stop-turn-check.py KEY_FILE BOT [BASE_URL]

It opens the bot's event stream, sends one long synthetic request (numbered lines, 1 to 400), waits for
``turn.started``, asks the plugin to stop that turn, and prints counts and timings only, never the reply: the
stop's answer, the seconds from the stop to ``turn.completed``, the seconds from the stop answer to the last new
text of that turn, the highest line number reached across all of the turn's text, and event counts. It stops only the turn of
the message it sent (matched on ``client_message_id``).

The question is whether the bot stopped generating, not whether a message was delivered: on a working stop the
plugin completes the turn's open message (the partial reply) when the turn ends, so a completed message after the
stop is normal.

- Exit 0, PASS: the stop answered ``stopping``, the turn completed within 60 s, no new text of that turn arrived
  more than 5 s after the stop answer, the highest line number reached across the turn's text is under 200 (half of 400), and a
  second stop answered ``already_finished``.
- Exit 1, FAIL: the stop answered with an error, or text kept arriving more than 5 s after the stop, or the text
  reached line 200, or one of the other parts above is not so.
- Exit 3, INCONCLUSIVE: the first stop answered ``already_finished``. The reply had gone out before the stop, as
  the contract allows, so nothing was tested; rerun with a longer prompt.
- Exit 2 is the usage error. The key is read from the file and never printed.
"""
import http.client
import json
import re
import sys
import threading
import time
import urllib.parse
import uuid

LINES = 400  # numbered lines the prompt asks for
LATE = 5.0  # seconds after the stop answer by which new text must have stopped (the 200 ms poll plus a model chunk)
PROMPT = (f"Count out loud from 1 to {LINES}, one number per line, and after each number add one short sentence "
          "about the number. Do not use any tools.")


EXIT = {"PASS": 0, "FAIL": 1, "INCONCLUSIVE": 3}  # 2 is the usage error


def highest_number(text):
    """The highest line number ``text`` reaches: the number a line starts with, after any leading markdown (``**1.**``,
    ``_2_``, ``# 3``, ``> 4``, ``- 5``). A number, so the reply itself is never printed."""
    return max((int(n) for n in re.findall(r"^[\s*_#>\-]*(\d{1,4})\b", text or "", re.M)), default=0)


def measure(events, turn_id, answered_at):
    """From the recorded ``(time, event)`` pairs: (seconds from the stop answer to the last new text of that turn,
    0.0 if none came after it; the highest line number reached across all of that turn's text). Hermes Agent splits a
    long reply into messages of about 4 KB, so the numbers are taken over every message and delta of the turn, not
    one message. New text is a bot ``message.delta`` of the turn; a ``message.completed`` only holds text the deltas
    already had."""
    late, highest = 0.0, 0
    for at, e in events:
        d = e.get("data") or {}
        if e.get("type") not in ("message.delta", "message.completed") or d.get("turn_id") != turn_id \
                or d.get("role") != "assistant":
            continue
        highest = max(highest, highest_number(d.get("text")))
        if e["type"] == "message.delta":
            late = max(late, at - answered_at)
    return late, highest


def verdict(code, body, seconds, again_code, again, late, highest):
    """PASS, FAIL or INCONCLUSIVE; ``late`` and ``highest`` are from ``measure``.

    - ``already_finished`` first: the reply had gone out before the stop, as the contract allows, so the stop was
      never tested: INCONCLUSIVE.
    - ``stopping``: PASS only if the turn completed within 60 s, no new text came more than 5 s after the stop
      answer, the highest line number reached is under half the lines asked for, and a second stop answered ``already_finished``.
    - Anything else (an error, 404, 503): FAIL."""
    if code == 200 and body.get("result") == "already_finished":
        return "INCONCLUSIVE"
    ok = code == 200 and body.get("result") == "stopping" and seconds is not None and seconds <= 60 \
        and late <= LATE and highest < LINES / 2 and again_code == 200 and again.get("result") == "already_finished"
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
    answered_at = time.monotonic()
    print(f"stop -> {code} result={body.get('result')}")
    done_at, _ = wait("turn.completed", since=stopped_at, seconds=60, mine=lambda e: e["data"].get("turn_id") == turn_id)
    seconds = None if done_at is None else round(done_at - stopped_at, 1)
    # No wait after turn.completed: the plugin drops the turn's id when the turn completes, so any text after it
    # carries no turn_id and cannot be attributed. The check sees the turn's text up to turn.completed (the wait
    # above lasts up to 60 s, so text that keeps arriving is caught before it).
    with lock:
        recorded = list(events)
    late, highest = measure(recorded, turn_id, answered_at)
    mine = [(at, e) for at, e in recorded if (e.get("data") or {}).get("turn_id") == turn_id
            and e.get("type") in ("message.delta", "message.completed")]
    deltas = sum(1 for _, e in mine if e["type"] == "message.delta")
    deltas_after = sum(1 for at, e in mine if e["type"] == "message.delta" and at > answered_at)
    completed_after = sum(1 for at, e in mine if e["type"] == "message.completed" and at > answered_at)
    again_code, again = post(f"/bots/{bot}/turns/{turn_id}/stop")
    print(f"seconds from stop to turn.completed={seconds}  seconds from the stop answer to the last new text={round(late, 1)}"
          f"  highest line number reached={highest} of {LINES}")
    print(f"events of this turn: deltas={deltas} deltas after the stop answer={deltas_after} "
          f"completed after the stop answer={completed_after} (a completed partial reply is normal)")
    print(f"stop again -> {again_code} result={again.get('result')}")
    result = verdict(code, body, seconds, again_code, again, late, highest)
    print(result)
    if result == "INCONCLUSIVE":
        print("the turn had already finished when it was stopped, so nothing was tested: rerun with a longer prompt")
    return EXIT[result]


if __name__ == "__main__":
    sys.exit(main())
