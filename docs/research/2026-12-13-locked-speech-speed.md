# Speech while the phone is locked (T-231)

**Status:** the in-call baseline is measured; one fix is shipped in this PR but **not yet measured on the locked phone** (the phone went back to Burooj before that run). The measurement it still needs is at the end, with its recipe.

## The answer in one paragraph

In a real call on the locked S23+, Samsung keeps Radio on the three little CPU cores (cpuset `moderate`, cpu cgroup `background`, CPUs 0-2) **until Radio is playing audio**, and moves it to the big ones (cpuset `foreground`, CPUs 0-6) within half a second of playback starting, then back a few seconds after playback stops. A reply renders before it plays, so its first sentence renders on the little cores: median **7.3 s** to first audio (worst 9.8 s) in a call with its real foreground-service types. Replies that happened to start while the process was still in `foreground` from the previous reply took **1.6 s**. The foreground-service type does not matter: microphone + media playback gets the same treatment as media playback alone. Thread priority and an ADPF hint session do not move the process. Playing silence from the moment a reply arrives should put the process on the big cores before it renders. That is an expectation, not a measurement: what was measured is a silent track playing for a whole run with the phone **unlocked and in use**, which kept every sample in `foreground` (median 1.6 s). This PR ships the primer (`OutputPrimer`, on by default); its own locked measurement is owed. It starts only when a reply arrives, and Samsung's move lags playback by up to half a second, so expect its first audio somewhat above 1.6 s. About 1.6 s is the usual floor on the big cores (Kokoro's first window), though two of the ten silent-track replies took 3.4 and 3.5 s, unexplained.

**First audio is not the whole story.** Even on the big cores, rendering is slower than playback: in the silent-track run every reply took 1.65 to 2.42 times as long to render as it lasts (median 1.87; 16.9 s to render 8.3 s of audio, as medians). After the first window, a reply can run dry and play with gaps, and the primer cannot change that. Gaps were not measured in these runs; each reply's underrun count is now logged (`SpokenTiming.underruns`) and the owed run reports it.

## How it was measured

- **The call.** T-211's `CallService`, started by `am start-foreground-service … START_CALL` on the locked phone, following Otto's stream (nothing sent). A debug-only probe, `CallProbeService`, speaks fixed bot replies inside that call through the call's own `VoiceFront.speak`, as a bot reply would be spoken: focus, Kokoro over ONNX Runtime, a real `AudioTrack` on the media stream at volume 0. It never presses Talk, so Radio itself never opened the microphone; whether anything recorded was not looked at in sessions 1 and 2 (the owed run records it, before and after, below).
- **Time to first audio:** from the moment the reply is handed to `VoiceFront.speak` to its first audio chunk being handed to the track (`SpokenTiming.firstAudioMs`, now logged for every reply). That excludes the device's output latency after the hand-over (the audio path to the speaker).
- **Replies:** T-212's ten (`BenchmarkReplies`; sessions 1 and 2 ran a copy of it, `ProbeReplies`, identical at `426dac9` and since removed), after one throw-away line; 3 s between replies; starting 8 s after the probe's own start so its service start has no part in it.
- **Placement, from inside the app every 500 ms:** the process's `Cpus_allowed_list`, cpuset and cpu cgroup, and for each busy thread its CPU, nice value, cpuset and allowed CPUs (`/proc/self`). From outside every 30 s: `dumpsys activity oom` (the sched group letter, `F` or `M`), the process's cgroups, `top -H`.
- **Phone:** SM-S916W, Android 17, battery 56%, unplugged, thermal status 0, about 1.7 GB available and 4.6 GB of swap in use, media volume 0 (checked every 10 s). Screen off and keyguard showing held for session 1 throughout; in session 2 the phone was unlocked at 13:50:51Z, during the ADPF run (below).
- **Time to first audio, as defined in these runs:** stamped when the first chunk arrived from Kokoro, before the reply's track was created. From this PR on it is stamped when that chunk is handed to the track, just before the first write, so it includes stopping the primer and starting the track. **New numbers therefore come out slightly later than the tables here, not earlier**; the owed run uses the new stamp, and is not directly comparable with these rows by that margin.
- **Builds:** `a46f73a` (sessions 1 and 2). Script: `app/proof/locked-speech-probe.sh`; table: `app/proof/probe-table.py`. Raw data: `docs/proof/T-231/session-1/`, `session-2/` (a `jsonl` line per reply with every sample, the script's log and its plan).

## The baseline: a real call while locked

| Call's foreground-service types | Replies | Median first audio | Worst | Fastest | Median render | Real-time factor |
|---|---|---|---|---|---|---|
| media playback (a call started from a shell, or before RECORD_AUDIO is granted) | 10 | 8.6 s | 10.0 s | 1.6 s | 20.8 s | 2.60 |
| **microphone + media playback** (a call started in the app: its real types) | 10 | **7.3 s** | **9.8 s** | 1.6 s | 20.0 s | 2.43 |

Sorted, in seconds: media playback 1.6, 3.4, 3.8, 6.2, 8.2, 9.0, 9.4, 9.6, 9.8, 10.0; microphone + media 1.6, 3.7, 4.5, 6.0, 6.1, 8.5, 8.9, 9.2, 9.7, 9.8.

**Where it ran.** `dumpsys activity oom` showed `prcp M/S/FGS … (fg-service)` with types `0x82` and the microphone capability (`--MNFUATI`), the same `M` as with type `0x2`. The cpuset flips with playback, reply by reply. Each letter below is one 500 ms sample of the process's cpuset (`m` moderate, CPUs 0-2; `F` foreground, CPUs 0-6), from the moment the reply was handed over; the first `F` is where its first audio started playing:

```
reply  first audio  timeline
  2      9.2 s      mmmmmmmmmmmmmmmFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF
  4      9.7 s      mmmmmmmmmmmmmmmmmFFFFFFFFFFFFFFFFFFFFF
  9      1.6 s      FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF   (started while still F from reply 8)
```

Split by where each reply started rendering (a reply counts as started in `moderate` when at least half of its samples before first audio were): replies that spent most of the time before first audio in `moderate` took a median 8.7 s (8 replies, worst 9.8 s); those that started in `foreground` took 2.6 s (2 replies). The warm-up line of the first call, rendered within the first seconds of the call (when a newly started service is still in `foreground`), took 1.7 s. That is T-212's "fast for the first two seconds" pattern.

**What the busy threads were.** Four threads render a reply: the calling thread and three ONNX Runtime pool threads (all named `DefaultDispatch`, inherited from the coroutine thread that loaded the models). Four threads on three little cores, against seven cores once in `foreground`.

**Other apps, for comparison** (`dumpsys activity oom`, phone locked, before any call): every app's foreground service was `M` except three: two other apps' microphone services (one of type microphone, one of microphone + health) and one system service, all `F`. Radio with the microphone type stayed `M`, so the type alone is not Samsung's rule; those two apps are probably recording.

## The candidates, against the same baseline

All in the same kind of call (microphone + media playback), same ten replies. Baseline is the row above.

| Candidate | Replies | Median first audio | Worst | Result | Validity |
|---|---|---|---|---|---|
| Baseline: microphone + media playback | 10 | 7.3 s | 9.8 s | | locked |
| Foreground-service type media playback only | 10 | 8.6 s | 10.0 s | no better; same `M` | locked |
| `THREAD_PRIORITY_URGENT_AUDIO` on the rendering threads | 10 | 4.7 s | 11.7 s | **no effect**: replies that started in `moderate` took a median 8.5 s (7 replies) against 8.7 s; the lower median comes from 3 replies that started in `foreground` | locked |
| ADPF `PerformanceHintManager` session over the rendering threads | 10 | 8.3 s | 10.1 s | **no effect**: the process stayed in `moderate` until playback; a hint session can raise clocks but cannot widen the cpuset | locked for the first reply only; the phone was unlocked at 13:50:51Z |
| Silent `AudioTrack` playing for the whole run | 10 | **1.6 s** | 3.5 s | **every sample in `foreground`**; 3% of busy CPU time on CPUs 0-2 (baseline 33%) | **not locked**: the phone was in use the whole run (see below) |
| `OutputPrimer` (silence from the moment a reply arrives until its first audio) | | | | shipped, on by default | **not run: phone in use by Burooj, then no ADB (phone off Wi-Fi)** |
| First sentence rendered alone | | | | in the build as a probe option (`--ez first_sentence true`); likely little gain, since the fastest replies are already 1.6 s whatever their first sentence's length | **not run: phone in use by Burooj, then no ADB (phone off Wi-Fi)** |
| ONNX Runtime intra-op thread count | | | | not reachable: speech-core's native `KokoroTts` sets it, in soniqo's prebuilt `libspeech_android.so`; changing it means building speech-core from source (Daytona, NDK 29) | not run |
| Lower Kokoro precision | | | | not offered: the SDK's `precision` applies to speech recognition only; Kokoro ships one float graph (`kokoro-e2e.onnx.data`, 162 MB) | not run |
| Memory pressure | | | | not the cause: about 1.2 to 1.6 GB available during replies, and after the first reply (which loads the model) a reply caused 0 to 8 major page faults | observed, not varied |

**The unlocked runs still say something.** The phone was woken and unlocked at 13:50:51Z (event log in `docs/proof/T-231/session-2/phone-woken.txt`). While it was in Burooj's hand, Radio's replies without a silent track still mostly sat in `moderate` until they played (ADPF run: 7 of replies 3 to 10; reply 5 started in `foreground` and took 1.65 s). So the rule is about playing audio, not about the lock, and the silent track moved Radio to `foreground` in that same state. That is why the primer is expected to work locked, but it is an expectation, not a measurement.

## What ships

`VoiceFront` plays silence on the media stream from the moment a reply is handed to it, after audio focus is granted, until the reply's first audio is written (`OutputPrimer`, `SpeechTuning.primeOutput`, default on). Stopping the reply, losing focus, a phone call or ending the call stops the primer at once, not when native synthesis returns; stopping it never waits on its writer thread, and only that thread frees its track. The same change logs every reply's timing and underruns (`spoke SpokenTiming(…)` in `RadioVoiceFront`), which is how the next measurement and any later regression will be seen.

Tests (`OutputPrimerTest`, `VoiceFrontPrimerTest`, `SentencesTest`): calls prime by default; the primer writes silence until it is closed and nothing after; its close never frees the track under a write, waits for a concurrent close, and returns at once; a reply starts one primer and stops it by its first audio; and every stop path (stop, End call, focus lost, phone call, a failed render) stops it while the renderer is still returning. The first went red for its reason before the default changed (`docs/proof/T-231/tests/red-*`). At `94552cc` all 39 unit tests pass, and `OutputPrimerTest` goes red against a primer whose writes return 0, at the assertion that it plays silence (`docs/proof/T-231/tests/green-and-mutation.log`). Whether Samsung then places the process on the big cores is Samsung's behaviour and can only be checked on the phone: that is the owed run below, not a unit test.

Costs:

- **Battery:** a silent track for the render time before the first chunk, a few seconds per reply. Negligible beside the rendering itself.
- **Audio routing:** the media output (a Bluetooth car stereo, a headset) opens a second or so earlier, carrying silence. Audio focus is already taken for the reply; nothing new is ducked. Likely helpful: Bluetooth outputs often clip the first syllable while they wake.
- **Fragility:** it relies on Samsung's undocumented placement rule. A One UI update could change it; the timing log would show it.

**Provisional, reversible:** default on before its own locked measurement. To reverse: `SpeechTuning(primeOutput = false)` as the default (one line), or set it per call.

## If the primer is not enough: the options

Even with Radio on the big cores, first audio is about 1.6 s, just over the 1.5 s aim. The options, with costs:

1. **Accept about 1.6 s and let T-219's cues cover it** (recommended, for first audio only). Hermes's cue already plays from memory the moment the bot answers, and "a reply waits for the cue playing". A cue of a second or so hides the wait. Cost: none beyond T-219; the cue also keeps Radio playing audio, which keeps it in `foreground`. It does nothing for the render deficit after first audio (rendering at 1.65 to 2.42 times real time); if that is heard as gaps, this option is not enough.
2. **Keep the output open for the whole call** (silence between replies). Removes even the half-second promotion delay, and any risk that Samsung's promotion is slower than measured. Cost: the media stream stays open for the length of the call: a car stereo shows Radio as the playing source and holds off other media apps' playback, and the audio path draws power the whole call.
3. **Samsung's "Never sleeping apps" list, or an unrestricted battery setting.** Not tested; T-212 suggested it. Cost: one setting on Burooj's phone, his call; it may not affect the `moderate` placement at all.
4. **Build speech-core from source with fewer, better-placed threads** (3 intra-op threads instead of 4 on 3 little cores, or pinning). Might take the little-core case from about 9 s to 6 or 7 s; it cannot reach 1.6 s there. Cost: a native build (Daytona, NDK 29, CMake 4.1.2), and carrying a divergence from soniqo's prebuilt library on every update.
5. **Render the bot's voice on bjslab and stream it to the phone.** It is the bot's voice, not Burooj's, so privacy allows it. First audio would be bjslab's render time for one window plus the network: likely well under 1 s at home, unknown on mobile data in a car, and nothing when there is no signal. Cost: an architecture change (a streaming audio endpoint in the cockpit plugin, an audio path in the contract, a fallback to on-phone Kokoro when offline), bjslab CPU per reply, and a dependency on the network for every spoken word. Burooj's decision.

**Recommendation:** ship the primer (this PR), measure it locked with the recipe below, and rely on T-219's cues for the wait before first audio. Do not build bjslab streaming unless the locked measurement shows replies still starting in `moderate`, **or the primer works but underruns are audible** (rendering slower than playback is something no on-phone option here fixes), or Burooj finds 1.6 s plus a cue too slow in the car.

## Owed measurements (`proof: agent`, needs the phone locked and idle)

None of these has run yet. With the phone locked, screen off and nobody using it, on bjslab, from a checkout of this branch's final commit:

```sh
export ANDROID_HOME=/home/admin/android-sdk
cockpit resources run --profile local-small -- app/build.sh assembleDebug   # signed with bjslab's debug key
cat > /tmp/plan-3.txt <<'EOF'
grant-mic
restart-call
run baseline-2 --ei replies 10 --ez prime false
run prime --ei replies 10 --ez prime true
run silent-track-2 --ei replies 10 --ez prime false --ez silent_track true
run prime-first-sentence --ei replies 10 --ez prime true --ez first_sentence true
EOF
INSTALL_OK=yes flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
  app/proof/locked-speech-probe.sh app/app/build/outputs/apk/debug/app-debug.apk /tmp/plan-3.txt out-3
python3 -I app/proof/probe-table.py docs/proof/T-231/session-1 out-3
```

About 15 minutes. Set `INSTALL_OK=yes` only once installing on the phone is agreed: it replaces the build there, and main's build is reinstalled afterwards.

- `grant-mic` grants `RECORD_AUDIO` only if it isn't already granted, and the script revokes only a grant it made.
- Volume is put back as found.
- The microphone's record (app-op access times, active recordings) is logged before and after.
- The probe stops the call by itself if the screen comes on, the phone unlocks or media volume rises.

**Pass:** all three of these.

1. The `baseline-2` control looks like session 1, a median of 7 to 9 s. Otherwise the phone was warm or different, and the run says nothing.
2. The `prime` row's median first audio is under 2 s, with its replies in `foreground` before first audio.
3. Its underruns are reported: zero, or a count to weigh against option 5. A reply that kept ahead of its playback reads 0 underruns and 0 gaps (`underruns` is read when rendering ends, so the queue running dry at the end of the stream is not counted; `gaps` and `gap_ms` come from when each chunk arrived: docs/research/2026-12-14-reply-gaps.md).

Also not run, lower value: the ADPF hint session locked for a whole run (`--ez hint true`), and `THREAD_PRIORITY_AUDIO`.
