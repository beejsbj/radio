# Do long replies gap? (T-237)

**Status:** the counter is built and tested; **the device run that fills the table below is `not run: no ADB (phone off Wi-Fi)`**. No recommendation yet: the second criterion of T-237 needs the numbers. No voice, buffer or tuning default was changed.

## What T-231 saw

On the S23+, even on the big cores, the on-phone voice rendered a reply 1.65 to 2.42 times slower than it plays (silent-track run, median 1.87; docs/research/2026-12-13-locked-speech-speed.md). If that holds, a reply longer than its first window runs out of audio and plays with gaps. T-212's bake-off suggests Supertonic renders faster (real-time factor 0.34 against Kokoro's 0.75 to 0.88 with the screen on). The two measurements disagree, so this measures before changing anything.

## What Radio now logs, per reply

`SpokenTiming` (logged as `spoke …`, and emitted on `VoiceFront.spoken`) carries three numbers about gaps:

| Field | Meaning | How |
|---|---|---|
| `gaps` | times the next chunk arrived after what was queued had played out | `GapCounter`, from each chunk's arrival time and length (unit-tested: `GapCounterTest`, `VoiceFrontGapTest`) |
| `gapMs` | the time those gaps add up to: the silence a listener heard | the same |
| `underruns` | the platform's own count (`AudioTrack.getUnderrunCount`) | read **when rendering ends**, not after the tail has played out (Sonnet's finding 2 on PR #8: after the drain, the end of the stream counts as one more) |

A reply that kept ahead of its playback reads `gaps = 0`, `gapMs = 0` and `underruns = 0`. The two kinds of count can differ: `gaps` is a model of the queue from the chunks' arrival times (it can't see the track's own buffer size or the system's mixer), `underruns` is what the platform saw. A reply where they disagree is worth a look; the table reports both.

The debug probe (`CallProbeService`) writes `gaps` and `gap_ms` into each reply's line; `app/proof/probe-table.py` prints them as `gaps per reply (count/ms)`.

## The device run (owed)

Ten replies, on Kokoro and on Supertonic, screen on and locked. From bjslab, under the phone lock, with the phone's go-ahead to install (`INSTALL_OK=yes`):

```
# plan-gaps.txt: one run per line, in one call
run gaps --ei replies 10 --ei warmup 1
```

```
for engine in kokoro supertonic; do
  CALL_ENGINE=$engine INSTALL_OK=yes flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
    app/proof/locked-speech-probe.sh app/app/build/outputs/apk/debug/app-debug.apk plan-gaps.txt out-gaps-$engine-locked
  python3 -I app/proof/probe-table.py docs/proof/T-237 out-gaps-$engine-locked
done
```

The script refuses to run unless the phone is locked. For **screen on**, run the same plan with the phone awake and Radio in front, started by hand by Burooj (the script stops when the phone isn't locked; a copy without that guard is a change to make with him). The ten replies are `BenchmarkReplies`, one to three sentences, up to about thirty words (about ten seconds of speech): the longest the probe has. They may be too short to run past a first window; if every reply reads 0 gaps on both engines, add one reply of 60 words or more to the probe before concluding anything.

| Engine | Screen | Replies | Replies with gaps | Median gaps | Median gap time | Median underruns | Render / play ratio |
|---|---|---|---|---|---|---|---|
| Kokoro | on | | | | | | |
| Kokoro | locked | | | | | | |
| Supertonic | on | | | | | | |
| Supertonic | locked | | | | | | |

All rows: `not run: no ADB (phone off Wi-Fi)`.

## Reading the numbers: back-pressure, and where the clock starts (PR #36 round 2)

- **Where playback starts.** The gap counter's clock starts when the first chunk is handed to the reply's track (read just before its `write()`, after the track is built), not when the renderer made it and not when the write returned. Building the track (or waiting for audio focus) is never a gap; and because the track's buffer is smaller than a chunk, the first write blocks while its chunk plays, so a clock read after it would run late by up to a chunk and hide shorter gaps (PR #36 round 3, Opus and Haiku). **`first_audio_ms` is read at the same moment now.** Earlier tables (T-231's) stamped it when the chunk arrived from the engine, before the track was built, so the new stamp reads slightly **later** than those (by stopping the primer and starting the track), not earlier; compare new numbers only with new ones. It leaves out the device's output latency.
- **Back-pressure is likely, and not checked.** The engine's chunk callback is called from `nativePipelineSynthesizeStreaming`, a blocking native call that the app makes on the reply's own thread (`NativeBridge.SynthesisCallback`; the native source is not in this repository). If the callback runs on that same rendering thread, which is the natural reading, then Radio's `AudioTrack.write()` inside it blocks once the track's buffer is full (it holds four times the platform's minimum, so well under a second of audio), and the next chunk waits for room. Two things follow. First, a reply that renders faster than it plays is held to real time, so `render / play` reads near 1.0 for it whatever the engine's speed; read that ratio only on replies that gap. Second, gaps still mean the renderer fell behind: a late chunk is late whatever the writer does. But a larger buffer helps only if the renderer is ahead on average, and the throttle hides how far ahead. This matters before anyone picks "a larger first buffer": the first-window gaps are the ones a bigger buffer can fix, and the rest are a slow engine.
- **To check on the phone:** log the thread name in the chunk callback and in `write()`'s caller for one reply (`Thread.currentThread().name`, debug only, no text); if they match, the rendering thread is the one that blocks.
- **Released during a blocked write.** The primer's track can be released from outside while its writer is blocked inside `write()` (`OutputPrimer`'s backstop). That is tested here only with a fake track. On the phone: start a locked call, stop it within the first second of a reply, and check logcat for a crash or a hung `RadioPrimer` thread (`adb shell ps -T -p $(pidof dev.burooj.cockpitradio) | grep -i primer` should show none a second later). `not run: no ADB (phone off Wi-Fi)`.

## How the numbers choose, decided before seeing them

- **Gaps on both engines, locked and on:** the options are a larger first buffer (waits longer, then plays through) or bjslab rendering. Bjslab rendering needs Burooj's yes, because the bot's voice (never his) would leave the phone.
- **Gaps on Kokoro only:** Supertonic by default. Its download is about 555 MB (T-212), and Burooj has to listen to it first.
- **No gaps on either:** nothing to change; keep the defaults and say so in the ticket.
- Either way the choice is Burooj's; this note gives him the numbers.
