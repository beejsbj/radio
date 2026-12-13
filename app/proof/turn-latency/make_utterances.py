"""Synthetic utterances for T-213's end-of-turn latency proof on the S23+.

Burooj's own voice is not used (it never leaves his devices, and he is asleep while this runs):
these are Kokoro 82M voices, through kokoro-onnx (MIT; weights Apache-2.0), written as 16 kHz
mono 16-bit WAV files, the format Radio's debug file input reads.

Two sets:
  latency/  20 short, complete asks, each one turn: the proof measures from the end of the speech
            to the end of the turn.
  keywords/ the command phrases: asks ending in "send now", and asks with "hold on" and a long
            thinking pause in the middle, which must stay one turn.

Usage (needs kokoro-onnx, numpy, scipy):
    python -I make_utterances.py KOKORO_MODEL VOICES_BIN OUT_DIR
"""

import sys
import wave
from pathlib import Path

import numpy as np
from kokoro_onnx import Kokoro
from scipy.signal import resample_poly

RATE = 16_000
VOICES = ["am_adam", "am_michael", "bm_george", "am_eric", "bm_lewis"]

LATENCY = [
    "What's on my list for today?",
    "Add oat milk to the shopping list.",
    "How long until my next stop?",
    "Remind me to call the depot at five.",
    "What's the weather looking like this afternoon?",
    "Tell Rose I'll be home by seven.",
    "Did Klaw finish the build?",
    "Read me my last message from Cook.",
    "Put gas in the car on my list for tomorrow.",
    "What did Coach say about my run?",
    "How much did I spend on food this week?",
    "Schedule a dentist appointment for next Tuesday.",
    "Is there anything urgent in my email?",
    "Ask the librarian for a book about Kashmir.",
    "What time does the pharmacy close?",
    "Remind me to stretch when I get home.",
    "Send Otto a note to plan the weekend.",
    "How many packages are left on the route?",
    "Turn this into a task for tomorrow morning.",
    "Thanks, that's all for now.",
]

# Each entry: pieces of speech, with seconds of silence between them.
KEYWORDS = [
    ["Add oat milk to my list, send now."],
    ["Remind me to call the depot, send now."],
    ["Tell Rose the meeting moved, send now."],
    ["Tell Rose the meeting moved, hold on.", 4.0, "to Thursday at ten."],
    ["Hold on.", 3.5, "What's the weather tomorrow?"],
]


def speak(kokoro, text, voice):
    samples, rate = kokoro.create(text, voice=voice, speed=1.0, lang="en-us")
    pcm = resample_poly(np.asarray(samples, dtype=np.float64), RATE, rate)
    return pcm.astype(np.float32)


def silence(seconds):
    return np.zeros(int(seconds * RATE), dtype=np.float32)


def write(path, pcm):
    pcm = np.clip(pcm, -1.0, 1.0)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes((pcm * 32767).astype("<i2").tobytes())


def main(model, voices, out):
    kokoro = Kokoro(model, voices)
    out = Path(out)
    (out / "latency").mkdir(parents=True, exist_ok=True)
    (out / "keywords").mkdir(parents=True, exist_ok=True)
    lines = []
    for i, text in enumerate(LATENCY, 1):
        voice = VOICES[i % len(VOICES)]
        name = f"u{i:02d}.wav"
        write(out / "latency" / name, np.concatenate([silence(0.4), speak(kokoro, text, voice), silence(0.2)]))
        lines.append(f"latency/{name}\t{voice}\t{text}")
    for i, pieces in enumerate(KEYWORDS, 1):
        voice = VOICES[i % len(VOICES)]
        parts = [silence(0.4)]
        for p in pieces:
            parts.append(silence(p) if isinstance(p, float) else speak(kokoro, p, voice))
        parts.append(silence(0.2))
        name = f"k{i:02d}.wav"
        write(out / "keywords" / name, np.concatenate(parts))
        lines.append(f"keywords/{name}\t{voice}\t{' | '.join(str(p) for p in pieces)}")
    (out / "utterances.tsv").write_text("\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main(*sys.argv[1:4])
