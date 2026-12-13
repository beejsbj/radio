#!/usr/bin/env python3
"""Write the list of voice samples the bake-off renders (T-212): one short line per bot, in each
engine, using the voice the plugin delivers for that bot (plugin/cockpit/voices.py is the source of
truth, so the samples always match what a call would speak).

    python3 app/proof/make-sample-spec.py > samples.json

The lines are generated speech about made-up errands: not anyone's voice, and nothing real.
"""
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "plugin"))
from cockpit import voices  # noqa: E402  (pure Python: no Hermes Agent needed)

LINES = {
    "hermes": "Hi, it's Hermes. I'll carry that over to Otto, and tell you when it's done.",
    "otto": "Morning. You've got the dentist at ten and a delivery shift at two. Want me to move anything?",
    "rose": "Take your time. When you're ready, tell me what's been on your mind today.",
    "cook": "Okay, the oil's hot. Add the onions, and give them about three minutes.",
    "coach": "Nice work yesterday. Today's a light one: ten minutes of stretching, then a slow walk.",
    "klaw": "The build passed. I've opened the pull request and left it for your review.",
    "accountant": "You've spent ninety two dollars of your hundred on eating out this month.",
    "librarian": "I found two more books by the same author. Want me to queue the first one?",
    "burooj-inc": "Two applications went out today. One needs your signature before I can send it.",
}

assert set(LINES) == set(voices.PROVISIONAL), "every bot with a voice needs a sample line"
spec = [
    {"bot": bot, "engine": engine, "voice": voices.PROVISIONAL[bot][engine], "text": LINES[bot]}
    for engine in voices.ENGINES
    for bot in sorted(LINES)
]
json.dump(spec, sys.stdout, indent=1)
print()
