# Rendering the bot's voice on bjslab: a measurement spike (T-231, question 3)

**Status:** measured on bjslab, 2026-12-14; **corrected the same day** (see "What changed in this note"). No app or plugin code changed. Nothing was run on the phone, and nothing was sent to the live gateway. Building any of this is Burooj's call.

## The answer in one paragraph

On bjslab as it is today, rendering the bot's voice **cuts the gaps a lot and the first-audio time barely**. Under the project's own small heavy-job budget (3 CPUs, 2 GiB) and the load bjslab always carries (load average 4.2 to 12.4 on 8 logical cores through every run), the phone's own Kokoro graph, chunked the way the app's speech library chunks it, gives a median **2.5 s** to first audio per sentence (2.4 s per reply), a real-time factor (render time over audio time) of **1.3 to 1.5**, and **5 gaps a reply (worst 7)**. The same weights as a dynamic-shape graph, rendering the first clause alone, give **2.1 s** per sentence (2.8 s per reply), a real-time factor of **0.74**, and **1 gap a reply (worst 2)**. So the dynamic graph buys smooth speech, not a faster start: the locked phone with the primer already gets first audio in 2.8 s. A quiet bjslab with three dedicated cores should render in about 1.3 to 1.7 s and not stall, but that is an extrapolation: the host was never quiet. **Recommendation, one line: don't build server rendering now; if gaps matter more than the CPU, build it with a reserved CPU share and the dynamic graph, because on a shared bjslab it removes most gaps and none of the wait.** The retry lead in the first version of this note was wrong: see below.

## What changed in this note

The first version fed whole sentences (up to 126 phoneme tokens) to the phone's fixed-window graph and counted the retries that caused, then suggested the phone pays them too. **It doesn't.** The app's speech library (`soniqo/speech-core`, Apache-2.0, which I read) splits text into chunks of at most 28 phoneme tokens (hard cap 33) *before* the first call, and retries only when a chunk's audio reaches the safe limit (67,200 samples, 2.8 s). Re-run with its chunking, the phone's graph had **0 retries in the first run of each of 15 cases** (10 sentences, 5 replies), and the 5 s graph had 0 in 15. The phone's-graph rows below are from that run. The first version's "2.1 s against 4.4 s" also mixed a graph change with a chunking change; the fair control is now in the table.

## What was measured, and how

- **Model.** The phone's own: `soniqo/Kokoro-82M-ONNX` at the revision the app pins (`b561586…`, `KokoroPack.MULTILINGUAL`): `kokoro-e2e-realtime.onnx` (the short-turn graph the app uses by default, a fixed 3.0 s audio window) and `kokoro-e2e.onnx` (5.0 s), both on `kokoro-e2e.onnx.data` (FP16 storage, FP32 compute, 155 MB). Voice: `am_michael`, Otto's Kokoro voice (`plugin/cockpit/voices.py`). ONNX Runtime 1.32, CPU provider.
- **Chunking for those graphs** (`sdk_bench.py`, written from reading `kokoro_tts.cpp` and `text_chunker.cpp`): sentences, packed greedily into chunks of at most 28 tokens (56 for the 5 s graph), clauses and then words when a sentence is too big; a final chunk under 12 tokens joins the one before it if that stays within the hard cap; each chunk is one fixed-window call; a call whose audio reaches the safe limit is discarded and its text split in two.
- **A second graph, on the same weights.** The phone's graphs always compute a whole window, padded to 128 phoneme tokens. A server has no reason to pay for that, so I also ran the upstream Kokoro v1.0 export with dynamic shapes (`kokoro-v1.0.onnx` FP32 and `kokoro-v1.0.int8.onnx`, with `voices-v1.0.bin`, from the kokoro-onnx release files, MIT). Same 82M model; the export, the voice's style vector (picked by sequence length) and so the pacing differ: its audio runs 1.3 to 1.4 times longer for the same text, so its real-time factors flatter it a little and **compute milliseconds are the fairer comparison**. For this graph the text is cut into the first clause (to the first punctuation, at most 8 words) and the rest: **that is a chunking choice as well as a graph, and the two are not separated here.**
- **Text to phonemes.** My own small lookup against the model's own `us_gold.json`, `us_silver.json` and `vocab_index.json`, with punctuation kept. Two words are in neither dictionary (`comments`, `degrees`) and were dropped. Timing is not sensitive to that. **Audio quality was not judged**; nothing was played.
- **Ten sentences**, made up, 5 to 30 words (`tts_bench.py`, `SENTENCES`). Per sentence: the time until the first chunk of audio exists (the model is not streaming, so "the first 200 ms" exists when the first call returns), the total compute and the real-time factor. Median of 2 or 3 repeats after one discarded warm-up.
- **Five replies** of one to three of those sentences, rendered chunk after chunk and "played" as soon as each is ready; a **stall** is a wait of more than 50 ms for the next chunk. This mirrors the phone's `underruns` and its `gaps`.
- **Where it ran.** `cockpit resources run --profile local-small` (the only local profile: 3 CPUs, 2 GiB, no swap) on bjslab, an i7-6700HQ with 4 cores and 8 threads (from `lscpu`; not committed), in scratch folders deleted afterwards (723 MB and 296 MB downloaded, each under the 1 GB limit). **bjslab was busy the whole time**: the load average was 4.2 to 12.4, with other agents' jobs in the queue. The raw output, with each run's `uptime`, is in `docs/proof/T-231/server-tts/results.txt`. The runs were at different loads (the phone-graph run began at load 4 and ended at 11; the dynamic-graph sentence runs sat at 7 to 8; the 5 s graph ran at 10 to 12), so differences of a few tenths of a second are within the noise.
- **Threads.** ONNX Runtime threads set to 3 (the profile's CPUs) unless a row says otherwise.
- **Not measured:** the quiet-machine speed (the host was never quiet and the profile caps the job at 3 CPUs), the model's peak memory (it ran inside the 2 GiB cap), and anything on the phone.

## The numbers

Per sentence (median of repeats), first audio in ms, real-time factor, and for the phone's graph the number of chunks (each one call; retries were 0 in every case).

| # | Words | **Dynamic graph**: first audio | RTF | compute | **Phone's graph** (speech-core chunking): first audio | RTF | render | chunks |
|--:|--:|--:|--:|--:|--:|--:|--:|--:|
| 1 | 8 | 2513 | 0.73 | 2.5 s | 1895 | 1.31 | 6.3 s | 3 |
| 2 | 9 | 2563 | 0.77 | 3.8 s | 4293 | 1.83 | 7.5 s | 2 |
| 3 | 13 | 2319 | 0.75 | 4.3 s | 2277 | 1.30 | 7.0 s | 3 |
| 4 | 10 | 1880 | 0.65 | 2.9 s | 4238 | 1.96 | 9.6 s | 3 |
| 5 | 13 | 2066 | 0.68 | 3.6 s | 2554 | 1.17 | 4.9 s | 2 |
| 6 | 18 | 2088 | 0.73 | 4.9 s | 2358 | 1.11 | 6.8 s | 3 |
| 7 | 18 | 1877 | 0.74 | 5.2 s | 2564 | 1.28 | 9.1 s | 4 |
| 8 | 27 | 1330 | 0.80 | 7.0 s | 2638 | 1.44 | 13.7 s | 5 |
| 9 | 5 | 1438 | 0.66 | 1.4 s | 2268 | 1.22 | 2.2 s | 1 |
| 10 | 28 | 2059 | 0.75 | 7.9 s | 2441 | 1.27 | 16.3 s | 7 |
| **median** | | **2077** (worst 4929) | **0.74** | | **2497** (worst 4293) | **1.29** (worst 1.96) | | |

Whole replies (one to three sentences, played as they are ready), medians of 2 to 3 repeats:

| Reply | Dynamic graph: first audio | stalls (stalled s) | Phone's graph: first audio | stalls (stalled s) | chunks |
|---|--:|--:|--:|--:|--:|
| A: sentences 1+3 | 2638 | 0 (0.0) | 3154 | 5 (5.6) | 6 |
| B: 5+6 | 2869 | 0 (0.0) | 2410 | 5 (3.0) | 6 |
| C: 7+8 | 1996 | 2 (4.7) | 2104 | 7 (3.9) | 9 |
| D: 2+4+9 | 2813 | 0 (0.0) | 3152 | 5 (5.7) | 6 |
| E: 10 | 3376 | 1 (3.4) | 2152 | 6 (6.0) | 7 |
| **median** | **2813** | **1** (worst 2) | **2410** | **5** (worst 7) | |

The phone's graph under the same chunking but the 5 s window (`kokoro-e2e.onnx`, 56-token chunks, run at the heaviest load): first audio **4.8 s** per sentence (median) and 4.3 s per reply, real-time factor about **2.0** per reply, **3 stalls** a reply (worst 5). It is worse than the 3 s graph on a busy host, as the app's default assumes: a bigger window costs more per call and the first call takes longer.

Thread count, dynamic graph, FP32 (per sentence, load 5.5 to 8.5):

| Threads | First audio (median, worst) | RTF |
|--:|--|--:|
| 1 | 3883 ms (5453) | 1.34 |
| 2 | 2560 ms (5068) | 0.88 |
| 3 | 2077 ms (4929) | 0.74 |
| 3, INT8 weights | 2082 ms (3645) | 0.73 |

INT8 gains nothing under this load: the job is waiting for CPU, not arithmetic. Each added thread of the budget helps (1.34, 0.88, 0.74), and perfect scaling from one thread would be 0.45; the gap is contention. That is where the estimate of a quiet machine comes from: **about 0.45 to 0.55, first audio about 1.3 to 1.7 s. An estimate, not a measurement.**

For reference, the phone, locked, from the T-231 tracker notes (07:12Z, v33, charging; not committed): with the primer, first audio median **2.78 s** (worst 2.9), real-time factor **2.04**, **3 to 8** underruns a reply; without it, 8.9 s median. Unlocked (a silent track playing the whole run, T-231 session 2), about 1.6 s. The phone's gaps and the phone's-graph stalls here are of the same order: about one per chunk after the first.

## Why every reply stalls: a chunk costs a whole window

Reading `kokoro_tts.cpp` explains the gaps, and it is not the retries. A call of the fixed graph computes its whole 3 s window whatever the chunk holds, so its cost is nearly constant: on bjslab, 1.9 s for a 5-token chunk ("Sure,") and 2.2 to 2.6 s for a 28-token one (**these per-call timings are not in the committed output**; `results.txt` has per-sentence and per-reply figures only), while a chunk plays for under a second up to 2.7 s. At about 10.5 phoneme tokens a second, a full 28-token chunk plays for 2.7 s, but chunks come out smaller (the packing is greedy, and a short clause such as "Sure," is cut off alone): in the five replies **5 of 34 calls were 8 tokens or fewer, each a full-window call for under a second of speech**, and the average chunk held about 21 of its 28 tokens. So a reply costs about one call per chunk, each longer than the audio it makes, and the player runs dry at every chunk boundary (5 stalls on 6 chunks, 7 on 9). On the phone each call is about twice as slow, so nothing on the phone's side of the graph can make this smooth; only a cheaper call can.

## The network

- **Not logged:** no phone-to-bjslab round trip is recorded anywhere in the repository's proofs, and the S23+ has been offline on the tailnet for hours (not touched, as ordered).
- **Proxy:** Mac to bjslab, `ping -c 20` over the tailnet name: **2.9 / 4.7 / 7.9 ms** (min/avg/max), a direct path on the home LAN.
- **Estimate for the phone:** on home Wi-Fi about the same, 5 to 15 ms. Away from home, on cellular and a direct tailnet path, I'd expect 30 to 80 ms, and 50 to 150 ms if it falls back to a relay. These are expectations, not measurements.
- **Why it hardly matters.** A render takes 1.3 to 3 s and the network adds under 0.15 s. The risk is not the round trip but a path that drops for seconds, and a cold start of a path (a few hundred milliseconds when the phone's radio wakes).

**Expected first audio after the bot's first clause arrives** (the same moment the phone has the text today): server render + the network 0.05 to 0.15 s + a small playback buffer (about 0.2 s).
- **Per sentence:** 2.1 s render, so about **2.4 s busy**, about 1.6 to 2.0 s quiet (estimate).
- **Per reply:** 2.8 s render, so about **3.2 s busy**.
- The phone's locked, primed figure is 2.8 s, so under today's load the server is level with it on first audio, and only a reserved or quiet host would beat it.

Before that clock starts, the same two things cost the same in either design: Burooj's turn ending and being recognised on the phone (0.5 to 1.7 s in the smoke run's `latencyMs`, `docs/proof/smoke-v18/logcat-excerpts.txt`), and the bot's own first sentence (the model's time; not measured here). The server design touches neither.

## The smallest design (no code)

The aim: the bot's voice rendered by bjslab as its sentences stream, played by the phone, with on-phone Kokoro as the fallback.

1. **Where it lives.** A separate **renderer process** that the plugin supervises, not code inside the gateway: it holds the 0.3 to 1 GB model and burns CPU, and the gateway's event loop must never wait for it. It starts on demand, idles out, runs at a low `nice` value and one render at a time (two at most). The plugin hands it text, it hands back audio.
2. **What it renders.** The plugin already sees every bot message grow (`message.delta`, and `message.completed`) and already knows the bot's Kokoro voice (`platforms.cockpit.extra.voices`, `voices.py`). It cuts the growing text into clauses and sentences (one shared splitter, so the phone and the plugin agree on boundaries) and queues each finished clause. Only a message in direct mode that the phone asked to hear is rendered, so a typed chat costs nothing.
3. **How the phone gets it.** Over the existing authenticated contract, as a small addition: a new event `speech.ready` on the bot's event stream (`message_id`, `index`, `text`, `duration_ms`, `format`) and a `GET /cockpit/v0/bots/{bot}/speech/{message_id}/{index}` that returns the audio for that piece: **PCM16, 24 kHz mono** first (48 KB/s: a 10 s reply is about 480 KB), Opus later if data matters (about 3 to 4 KB/s, an estimate). Per-piece fetching makes resume trivial: a missed piece is just asked for again. Old phones ignore the event and speak for themselves; clients ignore unknown events by contract.
4. **What the phone does.** On `speech.ready` for the reply it is speaking, it fetches the pieces in order and plays them through the same `AudioTrack` and the same primer. **If piece N is not ready N seconds after piece N-1 would have ended, it speaks piece N itself with on-phone Kokoro** from then on (it has the text), and ignores later server pieces for that message so the two voices don't interleave. The phone's own Kokoro stays loaded and downloaded; nothing is removed.
5. **What is cached.** (a) A disk cache of rendered pieces on bjslab keyed by voice and a hash of the text, small and short-lived, because bots repeat themselves. (b) **Pre-rendered openers**: a few dozen short, very common first clauses per bot ("Sure.", "Okay.", "On it.", "Let me check.") rendered at install; they play with no render time at all. That is the one trick that could beat a quiet machine's first-audio time, and it is cheap. (c) On the phone, pieces already fetched are kept for the life of the message so Replay is free.
6. **Failure modes.**
   - *bjslab busy:* the renderer's queue grows; the phone's per-piece deadline (above) trips and it falls back. The plugin should refuse to queue past a depth (say two replies) and say so in the event stream, instead of falling further behind.
   - *Network drops mid-reply:* the pieces already fetched play; the rest fall back to the phone. The plugin's work is dropped when the phone's stream disconnects.
   - *Gateway restart or the stream resuming* (`after=<seq>`): `speech.ready` replays like any event, and a render is keyed by message and index, so it is idempotent.
   - *The bot is interrupted* (`message.deleted`, a new turn): queued pieces are cancelled and the phone stops, as it does for its own speech.
   - *A different voice mid-reply* if the fallback fires: the server's dynamic graph and the phone's fixed one sound slightly different (see "A second graph"). Listen to a fallback before shipping it.
7. **ADR 0002.** This changes who speaks the bot's reply; it does not change who starts a hand-off. The renderer only reads text the plugin already forwards to the phone and returns audio. It never calls the judge, never starts a run, and feeds nothing back to the live voice. Live mode (GPT-Live) does not use any of it.
8. **Privacy.** The audio is the bot's voice. The text is the bot's reply, which already passes through bjslab; no recording or transcript of Burooj's own speech is involved, and the audio travels only over the authenticated tailnet contract. The renderer's logs must carry no text, as the plugin's don't.

## Costs

- **CPU on bjslab.** A reply costs about 0.74 render-seconds per audio-second on 3 CPUs, so a 10 s reply is **about 22 core-seconds**, in a few seconds' burst. bjslab already runs at load 4 to 12 on 8 threads with weak 2016 laptop cores. The renderer would compete with the Hermes gateway itself, the other agents' builds and tests, and Burooj's services. Run unreserved, it makes first audio slower exactly when the host is busiest, and it can slow the agents' jobs. To work, it needs a reserved share (a systemd `CPUWeight` or pinned cores), which means the heavy-job queue gives something up.
- **Memory.** The model (a 326 MB FP32 file for the dynamic graph, 155 MB FP16 for the phone's graphs) plus the runtime; the spike ran inside a 2 GiB cap. Peak not measured. Idle-out frees it.
- **Battery.** Not measured. The phone stops running a model on its CPU, which is the expensive part, and keeps its Wi-Fi or cellular radio awake to receive audio and its audio output; I'd expect a gain on a long call but have no number, and the radio has a cost of its own on cellular.
- **Data.** PCM16 at 24 kHz is 48 KB/s: about 0.5 MB for a 10 s reply, 10 MB a day at 20 such replies. Opus would make that under 1 MB a day (an estimate). On cellular, only the first matters.
- **Reliability.** A second moving part in every spoken reply. The fallback covers it, at the price that it must always be tested, and the phone must keep its on-phone model and its 155 MB download.
- **Work.** A renderer and its supervisor, a splitter shared by both sides, one event and one endpoint in the contract, the phone's piece player and the fallback switch, the openers cache, and tests for each failure mode above.

## Leads on the phone itself (not verified there)

- **The retry lead is dead.** There are no overflow retries to cut: speech-core pre-splits to 28 tokens, and none happened in 30 cases (15 per graph) run with its chunking.
- **Orphan chunks.** The greedy packing leaves very short chunks ("Sure,", a 5-token tail), each a full-window call. In the five replies the fewest calls any packing could use is 29 (the token totals divided by 28), against 34: **at best about 15% fewer**, about one fewer stall a reply. The app can pass the library pieces it will keep whole (a piece of at most 28 tokens is one chunk), but it has no phonemizer to count tokens; characters are a rough guide (about 0.95 token a character in these sentences), and a piece that turns out to be 29 tokens is split again, so the saving would need a safety margin and a phone run. A small, unproven gain.
- **A cheaper graph call is the real lever**, and it is not on the phone: the dynamic-shape export's cost grows with the text, where the fixed graph's does not. Whether the phone can use it is scoped in the next section.

## Scoping: the dynamic graph on the phone (no code, nothing run on the phone)

**Can the phone use it?** Yes, but as a library change, not a model swap. speech-core's Kokoro synthesiser (`src/models/kokoro/kokoro_tts.cpp`, Apache-2.0) is written to the fixed graph's contract: it feeds `input_ids`, `attention_mask`, `ref_s`, `speed` and `random_phases`, pads the ids to 128, reads back `audio`, `audio_length_samples` and `pred_dur`, and takes one 256-float vector as a voice. The dynamic export wants `input_ids` with no padding, a `style` vector chosen by the token count out of a 510-row table per voice, and `speed`, and returns the waveform only. The window is not baked into the library as one number; it is baked into this contract and into the chunk budgets (28 and 56 tokens) that follow from it. So the library needs a new mode. Radio ships speech-core as a prebuilt AAR (`app/speech/build.gradle.kts` says so, with a `shortcut:` note that the first change to speech-core means building it from source: NDK r29, CMake 4.1 and the ONNX Runtime headers, more than bjslab's 2 GiB slot, so Daytona).

**Smallest change that is real:**

| Part | Change | Size (estimate) |
|---|---|---|
| speech-core | a dynamic KokoroTts mode: no padding, a per-length style row, its own chunk budget (the point of it), the waveform output | the large part: C++ in a library Radio has never built |
| JNI | a new TTS id in `create_tts` (`jni_bridge.cpp`) | a few lines |
| Kotlin | a `TtsModel` entry, a `ModelManager` file list and minimum sizes, a setting, the fallback to the current pack | small |
| Build | the first native build from source, in CI | a one-time cost, and the real risk |

**Files** (Hugging Face `onnx-community/Kokoro-82M-v1.0-ONNX`, Apache-2.0, pinned to revision `1939ad2a8e416c0acfeecc08a694d14ef25f2231`; Kokoro's weights are hexgrad's, Apache-2.0):

| File | Bytes | Note |
|---|---|---|
| `onnx/model.onnx` (FP32) | 325,532,232 (310 MiB) | the one I measured |
| `onnx/model_quantized.onnx` (INT8) | 92,361,116 (88 MiB) | gained nothing under load on bjslab; quality not judged by ear |
| `onnx/model_q8f16.onnx` | 86,033,585 | not measured |
| `onnx/model_fp16.onnx` | 163,234,740 | not measured |
| `voices/<name>.bin` | 522,240 each | 510 rows by 256 floats; about 9 voices is about 4.7 MB |

The extra download is **about 315 MiB with FP32, about 93 MiB with INT8**, on top of the 155 MB the phone already holds (kept as the fallback). Wi-Fi only, like the other model downloads. The library reads one style vector, so a mode that picks a row by token count also needs the per-voice file in this larger form (the current `ModelManager` rejects a voice file that is not 1,024 bytes on purpose, so the dynamic voices need their own check).

**A cheaper way to find out first (speculative; I have not tried it).** Wrap the dynamic graph in a small ONNX adapter that speaks the fixed graph's contract: slice `input_ids` by the mask length, rename `ref_s` to `style`, ignore `attention_mask` and `random_phases`, report `audio_length_samples`, give a dummy `pred_dur`, and pad `audio` to at least the 72,000 samples speech-core's capacity check expects. Pushed over the cached `kokoro-e2e-realtime.onnx` in a debug build, it needs no native build and no app change. `ModelManager` should leave it alone: a cached file passes on size (the floor for that name is 1,000,000 bytes), and a swap leaves the revision marker (`kokoro-revision.txt`) alone, which is what `dropStaleKokoroFiles` compares; I read that code, I did not run it. What it cannot show: the chunks stay at 28 tokens, so it tells us what a cheaper call is worth, not what bigger chunks would be, and one style vector for every length changes the pacing a little. If its gaps do not drop, the library change is not worth it. Validate the adapter on bjslab first (ONNX Runtime, same inputs, compare against the dynamic graph's audio) before it goes near the phone.

**Memory and heat on a locked S23+ (estimates, not measured):**

- Memory: ONNX Runtime holds FP32 weights either way, so steady state should be near today's (about 310 MB of weights, with smaller activations because nothing is padded). Loading may peak about 300 MB higher for a moment while the file is read. INT8 might hold about 200 MB less; its quality is unknown.
- Speed: the dynamic graph took about 0.6 times the fixed graph's time per sentence on bjslab (2.5 s in 2 calls against 6.3 s in 3). On the phone's little cores that might bring the real-time factor from about 2.0 to about 0.7 to 1.2. That is a guess from a different CPU; it could be off by a factor of two either way, and below 1.0 is what removes gaps.
- Heat: less compute per reply should mean less heat, not more. The T-212 and T-231 locked runs showed thermal status 0 throughout with the heavier graph. An INT8 model might run 1.3 to 2 times faster than FP32 on the S23+ (its big cores support int8 matrix instructions) but under Samsung's little-core pinning there is no measurement.

**Device-runner recipe for an A/B (after 2 am; the phone is the runner's, not mine):**

1. On bjslab, under `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock`, with the phone charging, locked, and no mic grant. Run `app/proof/locked-speech-probe.sh` on bjslab (the Mac's bash 3.2 breaks its trap). It refuses to run unless the phone is locked, holds media volume at 0 and never opens the mic.
2. Build a debug APK with the primed-output setting at its default. Keep it installed for both arms.
3. Save the original: `adb shell run-as <debug package> sha256sum files/<tts dir>/kokoro-e2e-realtime.onnx` and copy it to the runner's scratch. The directory name is whatever `ttsModelDirName` gives for the short-turn Kokoro pack; read it from the app, do not guess it.
4. Arm A is the original; arm B is the wrapped graph pushed over that path with `run-as`. Check the sha256 after each swap. Stay offline for the run as well, in case the read above is wrong and a download starts.
5. Plan, ABAB order, at least 10 replies per arm (`run A1 --ei replies 10`, swap, `run B1 --ei replies 10`, swap back, `run A2`, `run B2`); put the `finally adb ...` line that restores the original file first in the plan so it runs whatever happens.
6. Read with `app/proof/probe-table.py`: first audio (median and worst), render divided by audio (`renderMs / audioMs`), gaps and gap milliseconds per reply (`GapCounter`, T-237), underruns, and thermal status. Same replies in both arms, because the probe's replies are fixed.
7. Switch back: restore the saved file, confirm its sha256, and reinstall the normal build if one was replaced. Nothing here touches the live gateway or a key.

What the A/B can settle: whether a cheaper call fixes gaps on the locked phone. What it cannot: the effect of bigger chunks, memory under the real library mode, or the quality of INT8 speech.

## Recommendation

- **Do not build server rendering now.** On bjslab as it is, it removes most gaps (about 5 a reply down to 1) and none of the first-audio time, at the cost of a service that fights for the same CPUs as everything else. The quiet-host numbers that would make it clearly worth it are an estimate.
- **If Burooj wants the stutter gone and accepts the cost:** build it with a reserved CPU share, the dynamic graph, per-clause pieces, pre-rendered openers and the phone fallback, in that order of value. Measure again on a quiet window first (a night run, as T-231's locked measurements were), because every number here carries bjslab's daytime load.
- **On the phone:** the dynamic graph is the lead worth a phone run, through the wrapped-graph A/B above, before anyone builds speech-core from source. The orphan-chunk packing might save about 15% of the calls; it needs a phone run too.

## What would change this

- A quiet-host run that confirms about 0.5 for the real-time factor (it would make the server design clearly better on gaps and on first audio).
- A phone run of the dynamic graph (it would say whether the phone can be fixed without a server).
- A phone-to-bjslab round trip measured from the phone on cellular.

Licensing (ADR 0003): all code here is mine (`tts_bench.py`, `sdk_bench.py`); the model files are Apache-2.0 (soniqo, hexgrad) and MIT (the kokoro-onnx release files); I read speech-core's Apache-2.0 source to learn how it chunks, and wrote the benchmark's chunker from that description, not by copying it. `sdk_bench.py`'s chunking **follows speech-core's algorithm closely** (`src/models/kokoro/kokoro_tts.cpp` and `text_chunker.cpp`, Apache-2.0, as read on its default branch on 2026-12-14; the commit was not recorded), and its header says so.
