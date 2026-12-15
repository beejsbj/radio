#!/usr/bin/env python3
"""Check a bot's reply to a spoken turn is short and plain (T-297). Reads the raw event stream that
``RAW_OUT=... plugin/proof/ask-bot.sh`` keeps and prints counts and a verdict only: never the reply.

  spoken-reply-check.py STREAM.sse [MAX_WORDS]      # default 60 words

Pass: one completed bot message of at most MAX_WORDS words, at most 3 sentences and at most 3 lines, with no Markdown list
item, heading, code fence, link, bold or emphasis. Exit 0 on pass, 1 on fail, 2 when there is no reply.
"""
import json
import re
import sys

MARKDOWN = [
    ("list item", re.compile(r"^\s*(?:[-*+•]|\d+[.)])\s+\S", re.M)),
    ("heading", re.compile(r"^\s*#{1,6}\s+\S", re.M)),
    ("code", re.compile(r"```|`[^`\n]+`")),
    ("link", re.compile(r"\[[^\]]+\]\([^)]+\)|https?://")),
    ("emphasis", re.compile(r"\*\*[^*\n]+\*\*|(?<!\w)__[^_\n]+__(?!\w)")),
]


def final_reply(path):
    reply = None
    for line in open(path, encoding="utf-8"):
        if line.startswith("data: "):
            event = json.loads(line[6:])
            if event.get("type") == "message.completed" and event["data"].get("role", "assistant") != "user":
                reply = event["data"].get("text")
    return reply


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    limit = int(sys.argv[2]) if len(sys.argv) > 2 else 60
    reply = final_reply(sys.argv[1])
    if not reply:
        print("no completed reply in the stream")
        return 2
    words = len(reply.split())
    sentences = len([s for s in re.split(r"(?<=[.!?])\s+", reply.strip()) if s])
    lines = len([l for l in reply.splitlines() if l.strip()])
    found = [name for name, pattern in MARKDOWN if pattern.search(reply)]
    ok = words <= limit and sentences <= 3 and lines <= 3 and not found
    print(f"words={words} (limit {limit}) sentences={sentences} (limit 3) lines={lines} (limit 3) markdown={found or 'none'} -> {'PASS' if ok else 'FAIL'}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
