# T-231: the dynamic Kokoro graph behind the phone's own contract (adapter A/B), prepared, not run on the phone

Follows `docs/research/2026-12-14-server-tts-spike.md` ("Scoping: the dynamic graph on the phone"). The question: if a Kokoro graph whose cost
grows with the text replaced the phone's fixed 3 s window, would the locked phone stop stuttering? Radio cannot load that graph as it is
(speech-core's input and output names are baked into the prebuilt library), so `make_adapter.py` wraps it in a few ONNX nodes that speak the
fixed graph's contract. Dropped over the cached `kokoro-e2e-realtime.onnx` in a debug build, it needs no native build and no app change.

**Nothing here was run on the phone, sent to the live gateway, or paid for.** bjslab numbers are from synthetic text (the ten made-up sentences in
`../server-tts/sdk_bench.py`), through `cockpit resources run --profile local-small` (3 CPUs, 2 GiB), on a host at load 5 to 9 on 8 cores.

## What is here

| File | What it is |
|---|---|
| `make_adapter.py` | wraps `onnx-community/Kokoro-82M-v1.0-ONNX` `onnx/model.onnx` in the fixed graph's inputs and outputs; writes the graph and its weights file |
| `adapter_check.py` | `parity` (does it give the dynamic graph's audio?) and `time` (per-chunk render time, against the phone's graph) |
| `ab-run.sh` | runs the A/B on the phone with every swap guarded and the original always put back (the only supported way) |
| `ab-plan.sh` | prints the plan file for `app/proof/locked-speech-probe.sh` (ABAB, hash-guarded swaps) |
| `test-ab-guards.sh` | tests of those guards on a fake phone and a fake probe |
| `results.txt` | the raw bjslab output (job ids and host paths removed) |
| `../../../../app/speech/src/test/kotlin/audio/soniqo/speech/SwappedGraphTest.kt` | proof that the model manager keeps a swapped graph (see below) |

Two builds: **`ref`** passes the voice vector straight through (`ref_s` becomes the dynamic graph's `style`); **`table`** bakes the voice's 510-row table in and
picks row `n-2` (n = ids including BOS and EOS), which is how the dynamic graph is meant to be used.

## Validation on bjslab

**1. Its audio is the dynamic graph's audio.** 33 chunks (the ten sentences, chunked as speech-core does, 28 tokens at most), the adapter fed the padded
inputs speech-core sends, against the dynamic graph fed the same ids and the same style directly:

| | `ref` | `table` |
|---|---|---|
| audio length equal | 33 of 33 | 33 of 33 |
| max absolute sample difference | **0** (worst chunk) | **0** |
| dynamic graph against itself, run twice (noise floor) | 0 (it is deterministic) | 0 |
| padding after the valid samples all zero | 33 of 33 | 33 of 33 |
| `audio` tensor size (speech-core needs at least 72,000) | 72,000 minimum | 72,000 minimum |

Tolerance: none needed. The adapter embeds the dynamic graph unchanged and the graph is deterministic, so the two outputs are identical to the bit; any
nonzero difference would be a bug. (Parity was first run on the build before the file was padded past the model manager's size floor, then again on the
padded build that the timings and the phone would use; the numbers are the same.)

**2. Length against the phone's graph.** The same chunks through the phone's own `kokoro-e2e-realtime.onnx` (voice row 0): `ref` gives **exactly** its
`audio_length_samples` on all 33 chunks (ratio 1.000). `table` is **1.02 to 1.38 times longer, median 1.18**: with the style meant for each length the
voice speaks about 18% slower and sounds different. So `ref` keeps the voice and the pacing (it does not isolate precision: the phone's pack is FP16, the adapter's weights FP32, see the recipe); `table` changes the voice and is a quality
decision for ears, not a speed comparison. The A/B uses `ref`.

**3. Render time per chunk** (3 threads, two rounds of fixed / adapter, 2 repeats a chunk, first call discarded; 33 chunks, 5 replies; "stalls" are simulated
from the render and audio times: playback starts when the first chunk is done, and a stall is a later chunk not done when the audio before it has played out):

| | phone's graph (round 1 / 2) | `ref` adapter (round 1 / 2) |
|---|---|---|
| per-chunk render, median | 2361 / 2575 ms | **1422 / 1436 ms** |
| per-chunk render, range | 2001 to 5824 / 1983 to 4695 ms | 775 to 2049 / 758 to 1933 ms |
| real-time factor, median (worst) | 1.30 (3.03) / 1.34 (2.36) | **0.73 (1.40) / 0.76 (1.05)** |
| first audio per reply, median | 2312 / 2268 ms | **1215 / 1421 ms** |
| stalls per reply, median (worst) | 5 (8) / 5 (8) | **0 (1) / 0 (1)** |
| render per reply, median | 16.5 / 16.8 s for 10.8 s of audio | **8.9 / 8.3 s** |
| load time | 4.3 / 4.4 s | 1.2 / 1.1 s |
| peak resident memory | 634 / 636 MB | 490 / 489 MB |

The host was never quiet (load 5 to 9 on 8 cores), which is why the ranges are wide. On bjslab the adapter renders a chunk in about 60% of the time and
turns "5 stalls a reply" into "0 or 1". The phone will differ: other cores, ARM, little-core pinning when locked, ONNX Runtime's Android build. These
numbers say the adapter is worth a phone run; they do not predict the phone's.

**4. Does the model manager leave a swapped file alone?** Yes, if the file clears two checks, and the adapter's first build did not. Read from
`ModelManager.isValidModel` and the cache markers, then pinned by `SwappedGraphTest` (it runs `ensureModels` with the app's settings twice against a local server, with a stand-in
file swapped in between, and checks the folder is `files/models`):

- Rules a cached model file meets: it exists; it is at least `MIN_SIZES[name]` bytes (**1,000,000** for `kokoro-e2e-realtime.onnx`); an `.onnx` file's first
  byte is `0x08`. The pinned-revision marker (`kokoro-revision.txt`) and `version.txt` / `model-set.txt` must match; a swap changes none of them. Nothing hashes a file or compares it with the size the server announces.
- **The first build was 985,749 bytes, under the floor: the app would have fetched the original back.** `make_adapter.py` now pads its graph file (metadata
  only) to 1,100,081 bytes. With the weights outside the graph (as the phone's own graph does), the 325 MB lives in `adapter_*.onnx.data`, which the manager
  does not know about and so never touches; it must sit in the same folder under that name, because the graph file names it.
- The test: a 1,100,081-byte stand-in starting `08 09 12 07` is not fetched again; a stand-in of 985,749 bytes is; one that starts `01 02 03 04` is.
- No workaround is needed in the debug build, but the swap has to be undone: a *later* download of the original is not triggered either, so the restore is
  the runner's job (below).

## Where the files are

Built once on bjslab, kept at `~/.cache/cockpit-radio/t231-adapter/` with `SHA256SUMS` (the scratch folders were deleted):

```
31fd840fe91f50bec8f97c9e08f6cafcfba4ddeb188bd43b94352099e9d0ac12  adapter_ref.onnx       (1,100,081 bytes)
40d61b1a16f0f4a37888e0988556b118fe68a1e89cb9257a9e8df908426acd81  adapter_ref.onnx.data  (324,576,080 bytes)
973eac58df004d5794bb80118ada6843acba4b71c372342669a3f18c1514a0a0  adapter_table.onnx
276654e55e15b3f02f271a1fe4b79e4765e5de520cd0074c5993eff860608244  adapter_table.onnx.data
```

To rebuild: `onnx-community/Kokoro-82M-v1.0-ONNX` at revision `1939ad2a8e416c0acfeecc08a694d14ef25f2231`, `onnx/model.onnx` (325,532,232 bytes) and `voices/<voice>.bin`,
a virtualenv with `onnx`, `onnxruntime` and `numpy`, then
`python make_adapter.py model.onnx adapter_ref.onnx --style ref` (and `--style table --voice-table voices/<voice>.bin`). The phone's original graph at the app's pin is
`soniqo/Kokoro-82M-ONNX` revision `b561586381f1b212a8d6bd2a46483e04f54f4ebf`, `kokoro-e2e-realtime.onnx`, sha256
`313a2539eeb9983e2146a46494950132d64d8b63480bf64614c43137319933da`.

## Recipe for the device runner (after 2 am; the phone is the runner's, not mine)

FP32 throughout: INT8 gained nothing on bjslab and its speech quality is unjudged. Arm A is the phone's own graph, arm B is `adapter_ref`. An optional arm C is
`adapter_table` for the voice the call speaks (the pack default is `af_heart`; confirm the call's voice first, and build with that voice's table).

**Where the call loads its graph:** `files/models/kokoro-e2e-realtime.onnx` (`SpeechModels` calls `ModelManager.ensureModels` with the app's settings, and that returns
`files/models`; `SwappedGraphTest` asserts it). `files/models_tts` is the speech-only download path, which the call does not use. Everything below uses `files/models`.

Before anything: the phone locked, **charging**, battery over 50% (`ab-run.sh` checks these two itself since T-347, and stops with exit 10), no Radio call running (the probe stops by itself if one is), no mic grant. Run on **bjslab**
(the Mac's bash 3.2 breaks the probe's trap), under the phone lock. The installed build must be a **debug** build (the probe needs `run-as`); if it is not,
installing replaces the build on the phone and needs the agreed `INSTALL_OK=yes`. The phone's models must already be downloaded (`files/models` holds
`kokoro-e2e-realtime.onnx`); run one probe first if not. **Leave the network and ADB as they are.** ADB reaches the phone over Wireless debugging, so Wi-Fi must stay
on, and the swap needs no offline mode: the padded adapter passes `isValidModel`, so `ensureModels` does not fetch with the network up (`SwappedGraphTest`).

One command runs it, and puts the phone back:

```
flock -o -w 1800 $HOME/.cache/cockpit-radio/phone.lock docs/proof/T-231/adapter-ab/ab-run.sh OUT_DIR
```

`ab-run.sh` (read its header; every check stops it with a message and an exit code):

1. checks the adapter files against `SHA256SUMS`, that `files/models/kokoro-e2e-realtime.onnx` hashes to the pinned original `313a2539…933da`, and that no earlier run left
   `files/ab-orig` behind (exit 2, 4 or 3);
2. saves the original to `files/ab-orig` **and hashes the saved copy against the pin**, then pushes the adapter to `/data/local/tmp/t231-ab` and hashes it there;
3. runs the plan (`ab-plan.sh`) through `app/proof/locked-speech-probe.sh`. The plan is ABAB (A1, B1, A2, B2), ten replies a run plus the probe's warm-up. Every swap is
   `sha256sum`-guarded on both sides (the saved original must match the pin before anything is copied; the live file must match the adapter's hash after) and prints
   `AB_SWAPPED_OK`; every restore is guarded the same way and prints `AB_RESTORED_OK`. Between arms the plan only ends and restarts the call (`restart-call`: ending the call
   closes the voice and frees the speech pipeline, so the next call loads the graph that is there; no force-stop);
4. **whatever the probe's exit code, and on Ctrl-C, SIGTERM and a closing SSH session**, copies the original back, removes the adapter's weights file, and compares the live
   graph's hash with the pin. A mismatch prints `RESTORE FAILED` and exits 9, leaving `files/ab-orig` in place;
5. counts the markers in the probe's log **as whole lines** (the probe also prints each plan command, and every swap and restore command contains its own marker text): two `AB_SWAPPED_OK` and exactly two `AB_RESTORED_OK` (the restore between B1 and A2, and the plan's `finally` line; with only one, a lost restore could leave A2 running on the adapter), else exit 8 ("an arm did not run as planned; this is not an A/B").

The probe's own `finally` line is kept as a second restore, but the probe skips it when it exits early (for instance `exit 4` from `restart-call` if a call record is still
there), which is why the wrapper restores too. The probe ignores adb exit codes, so the markers and the wrapper's hash checks are what fail closed.

**Always end with `ab-run.sh --restore`.** It is safe to run last, every time. With a saved copy (`files/ab-orig`), it checks the copy against the pin, copies it back and checks the
live graph against the pin. With no saved copy and the live graph at the pin, it says "the phone is as found" and exits 0. With no saved copy and a live graph that is **not** the pin,
it exits 9, says what hash is there, and changes nothing. A killed run (`kill -9`, a power cut at bjslab, a runner timeout that escalates to KILL) is the one path that skips the
restore, so this closing step is what catches it. After a kill, also check the media volume against `phone-settings.log`: the probe puts it back on every catchable exit, and after a KILL
it stays at 0, which is the safe direction. A run that dies after the swap leaves about 310 MB behind (the adapter's weights in `files/models`, and the staged copy in `/data/local/tmp/t231-ab`) until `--restore` removes them. Re-running `ab-run.sh` without `--restore` after a kill is refused (exit 3), so a second run can never save the adapter as "the original".

**Manual restore** (the saved copy is gone, and the live graph is not the pin, which `--restore` reports as exit 9): fetch the pinned original, check it, and copy it in. The phone's
own graph is never deleted to get there.
`curl -L -o kokoro-e2e-realtime.onnx https://huggingface.co/soniqo/Kokoro-82M-ONNX/resolve/b561586381f1b212a8d6bd2a46483e04f54f4ebf/kokoro-e2e-realtime.onnx`; `sha256sum` must print
`313a2539…933da`; `adb push` it to `/data/local/tmp/t231-ab/`, `chmod 644` it, then
`adb shell run-as dev.burooj.cockpitradio sh -c 'cp /data/local/tmp/t231-ab/kokoro-e2e-realtime.onnx files/models/kokoro-e2e-realtime.onnx; rm -f files/models/adapter_ref.onnx.data'`, and run
`ab-run.sh --restore` again (it should say the phone is as found).

**Read it.** `python3 app/proof/probe-table.py OUT_DIR`: per run tag, first audio (median, worst), render over audio (`renderMs / audioMs`), gaps and gap milliseconds per
reply (`GapCounter`, T-237), underruns, thermal status, memory. A1 and A2 should agree with each other, B1 and B2 with each other; if A1 and A2 differ by more than B differs from
A, the run is noise and says nothing. `ab-run.log` in OUT_DIR holds the markers and, after each B, a count of the adapter's weights file in the app's memory maps: **above 0 says
the adapter was loaded; 0 does not prove it was not** (ONNX Runtime may read external data into a buffer instead of mapping it), so B's timing against A's is the other signal.

**What would count as a yes:** B's median gaps per reply at 1 or fewer (A had 3 to 8 underruns a reply on the locked phone), render over audio under 1.0 (A was about 2.0), first audio no
worse than A's (about 2.8 s locked and primed). Those phone figures are from the T-231 tracker notes, not committed; the A arm of this run replaces them. Anything less, and the
library change (new speech-core mode, first native build from source) is not worth starting.

**What the A/B cannot settle:**
- **Precision is mixed in with the graph.** The phone's pack stores FP16 weights (`kokoro-e2e.onnx.data` is 162,013,184 bytes at the pin) and the adapter's are FP32, so the bjslab speed-up
  (about 40% less time a chunk) is not all the removed window: on x86, FP16 weights cost casts. "`ref` isolates the graph" holds for voice and pacing, not for precision. The phone A/B
  settles it. B also holds about twice the weight bytes in memory on a phone that was already short of it, so read B's memory figures with that in mind.
- The effect of bigger chunks (the chunks stay at 28 tokens), the memory of a real library mode, and how the speech sounds. Nobody has listened to the adapter's output. `ref` should
  sound as the phone's does (same voice vector, same durations), but that was not compared by ear or by sample.

The guards are tested without a phone: `test-ab-guards.sh` runs `ab-run.sh` against a fake phone (a folder) and a fake probe that prints each plan command as the real probe does.
29 checks: a full run (the adapter live during B, the original during A and afterwards); a graph that is not the pin; an early probe exit; a damaged saved original; a re-run after a
killed run; `--restore` in each state (a saved copy, a damaged copy, an unchanged phone, a foreign graph with no copy), with no message advising a delete; tampered adapter files; both
swaps refused (must exit 8, never 0); a `cp` that writes wrong bytes on a restore and on a swap (the phone-side hash checks); a dropped adb call on the saved-original check in a killed run's
state; a lost B1-to-A2 restore (A, B, B, B: exit 8); the messages after a dropped call (they say to re-run `--restore`, and that the adapter may be live); and `pidof -s`. As a check that each can fail, a guard was removed from a copy of the scripts for each case, and the cases it should turn red did: counting markers as raw
lines (3 cases red), `--restore` failing on an unchanged phone (1), advising a delete (1), the restore's post-copy hash (1), the swap's post-copy hash (1), plain `pidof` (1), the wrapper's marker
check, the unconditional restore, the refusal of an existing `ab-orig` and the plan's swap guard (each, as in round 2). **Removing the start-of-run pin check alone leaves every case green, by design:**
the fail-closed existence check and the save's refusal to overwrite a copy stop the same double fault (a killed run's state plus a dropped adb call); removing all three turns the dropped-call case red.

## Unverified, and owed to the phone

- Whether ONNX Runtime on Android opens `adapter_ref.onnx` and its external-data file beside it when speech-core loads it by path (the phone's own graph does the same with `kokoro-e2e.onnx.data`, so I expect so).
- Whether `restart-call` alone gives a fresh model load: it follows from `CallRuntime` closing the voice, which I read and did not run. The markers and the B-against-A timing are the evidence.
- That `run-as ... cp` can read the staged files in `/data/local/tmp` on this phone (it normally can, at mode 644).
- That the plan's lines survive the probe's word-splitting and adb's re-joining on a real phone and its shell (the fake adb joins and re-parses them the same way, with no double spaces and no glob characters; a real `toybox` `sha256sum` and `cut -c` are assumed).

Licence: `make_adapter.py` and `adapter_check.py` are mine. The graph and weights they wrap are hexgrad's Kokoro-82M (Apache-2.0) as exported by onnx-community (Apache-2.0);
the phone's graph is soniqo's (Apache-2.0). speech-core's source was read for its input and output names; nothing is copied.
