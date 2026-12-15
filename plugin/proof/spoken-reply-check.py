#!/usr/bin/env python3
"""Check a bot's reply to a spoken turn is plain spoken form (T-297, T-360). Reads the raw event stream that
``RAW_OUT=... plugin/proof/ask-bot.sh`` keeps and prints counts and a verdict only: never the reply.

  spoken-reply-check.py STREAM.sse

Pass: one completed bot message with no Markdown list item, heading, code fence, link, bold or emphasis. The
length is not checked (T-360: a long talk is allowed to be long); the word count is printed for the record only.
Exit 0 on pass, 1 on fail, 2 (inconclusive) when there is no reply, a stream line cannot be read, or the old
word-limit argument is given.
"""
import json
import re
import sys

MARKDOWN = [
    ("list item", re.compile(r"^\s*(?:[-*+•]|\d+[.)])\s+\S", re.M)),
    ("heading", re.compile(r"^\s*#{1,6}\s+\S", re.M)),
    ("code", re.compile(r"```|`[^`\n]+`")),
    ("link", re.compile(r"\[[^\]]+\]\([^)]+\)|https?://")),
    # **bold**, *italic*, __bold__ and _italic_; a lone * in "2 * 3", or snake_case, is not emphasis.
    ("emphasis", re.compile(r"\*\*[^*\n]+\*\*|(?<![\w*])\*[^*\s][^*\n]*\*(?![\w*])"
                            r"|(?<!\w)__[^_\n]+__(?!\w)|(?<![\w_])_[^_\s][^_\n]*_(?![\w_])")),
]


class Unreadable(ValueError):
    """A stream line that is not an event: the stream was not read whole, so no verdict can be given."""


def final_reply(path):
    reply = None
    for line in open(path, encoding="utf-8"):
        if line.startswith("data: "):
            try:
                event = json.loads(line[6:])
                if event.get("type") == "message.completed" and event["data"].get("role", "assistant") != "user":
                    reply = event["data"].get("text")
            except (ValueError, AttributeError, TypeError, KeyError):
                raise Unreadable("a stream line is not a readable event") from None
    return reply


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    if len(sys.argv) > 2:
        print("inconclusive: there is no length limit to give any more (T-360); the check is of form only")
        return 2
    try:
        reply = final_reply(sys.argv[1])
    except Unreadable as exc:
        print(f"inconclusive: {exc}")
        return 2
    if not reply:
        print("no completed reply in the stream")
        return 2
    words = len(reply.split())
    found = [name for name, pattern in MARKDOWN if pattern.search(reply)]
    ok = not found
    print(f"words={words} (no limit) markdown={found or 'none'} -> {'PASS' if ok else 'FAIL'}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
