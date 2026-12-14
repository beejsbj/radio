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
| `ab-plan.sh` | prints the plan file for `app/proof/locked-speech-probe.sh` (ABAB, with the restore line first) |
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
voice speaks about 18% slower and sounds different. So `ref` isolates the graph (same voice, same pacing); `table` changes the voice and is a quality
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
`ModelManager.isValidModel` and the cache markers, then pinned by `SwappedGraphTest` (it runs `ensureModels` twice against a local server, with a stand-in
file swapped in between):

- Rules a cached model file meets: it exists; it is at least `MIN_SIZES[name]` bytes (**1,000,000** for `kokoro-e2e-realtime.onnx`); an `.onnx` file's first
  byte is `0x08`. The pinned-revision marker (`kokoro-revision.txt`) and `version.txt` / `model-set.txt` must match; a swap changes none of them. Nothing hashes a file or compares it with the size the server announces.
- **The first build was 985,749 bytes, under the floor: the app would have fetched the original back.** `make_adapter.py` now pads its graph file (metadata
  only) to 1,100,081 bytes. With the weights outside the graph (as the phone's own graph does), the 325 MB lives in `adapter_*.onnx.data`, which the manager
  does not know about and so never touches; it must sit in the same folder under that name, because the graph file names it.
- The test: a 1,100,081-byte stand-in starting `08 09 12 07` is not fetched again; a stand-in of 985,749 bytes is; one that starts `01 02 03 04` is.
- No workaround is needed in the debug build, but the swap has to be undone: a *later* download of the original is not triggered either, so the restore is
  the runner's job (below).

## Where the files are

Built once on bjslab, kept at `/home/admin/.cache/cockpit-radio/t231-adapter/` with `SHA256SUMS` (the scratch folders were deleted):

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

FP32 throughout: INT8 gained nothing on bjslab and its speech quality is unjudged. Arm A is the phone's own graph, arm B is `adapter_ref`. Optional arm C is
`adapter_table` for the voice the call speaks (the pack default is `af_heart`; confirm the call's voice first, and build with that voice's table).

Before anything: the phone locked, **charging**, battery over 50%, no Radio call running (the probe stops by itself if not), no mic grant. Run on **bjslab**
(the Mac's bash 3.2 breaks the probe's trap), under the phone lock. The installed build must be a **debug** build (the probe needs `run-as`); if it is not,
installing replaces the build on the phone and needs the agreed `INSTALL_OK=yes`. The phone's models must already be downloaded (`files/models_tts` holds
`kokoro-e2e-realtime.onnx`); run one probe first if not. Stay offline (airplane mode with Wi-Fi off is fine) so nothing downloads mid-run.

1. **Check the files.** `cd /home/admin/.cache/cockpit-radio/t231-adapter && sha256sum -c SHA256SUMS`. Check free space on the phone: `adb shell df /data` needs 1 GB.
2. **Stage them** (outside the app's storage): `adb shell mkdir -p /data/local/tmp/t231-ab`, `adb push adapter_ref.onnx adapter_ref.onnx.data /data/local/tmp/t231-ab/`,
   `adb shell chmod 644 /data/local/tmp/t231-ab/*`.
3. **Save the original and prove it is the original.**
   `adb shell run-as dev.burooj.cockpitradio sh -c 'mkdir -p files/ab-orig && cp files/models_tts/kokoro-e2e-realtime.onnx files/ab-orig/ && sha256sum files/models_tts/kokoro-e2e-realtime.onnx files/ab-orig/kokoro-e2e-realtime.onnx'`.
   Both lines must equal `313a2539…933da`. If they do not, stop: the phone has a different graph, and the A arm would not be what this note calls A.
4. **Plan and run.**
   `docs/proof/T-231/adapter-ab/ab-plan.sh adapter_ref > /tmp/t231-ab-plan.txt` then
   `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/locked-speech-probe.sh - /tmp/t231-ab-plan.txt OUT_DIR`.
   The plan is ABAB (A1, B1, A2, B2), ten replies a run plus the probe's warm-up. Its first line (`finally ...`) puts the saved graph back and removes the
   adapter's weights file when the plan ends, however it ends. Between arms it force-stops the app and restarts the call, so the next call loads whichever graph is
   there. Each swap prints a `sha256sum` and, after B, a count of the adapter's weights file among the app's memory maps (more than 0 means B really ran the adapter).
5. **If the script is killed** (Ctrl-C, a dropped SSH session), the `finally` line does not run. By hand:
   `adb shell run-as dev.burooj.cockpitradio sh -c 'cp files/ab-orig/kokoro-e2e-realtime.onnx files/models_tts/kokoro-e2e-realtime.onnx; rm -f files/models_tts/adapter_ref.onnx.data; sha256sum files/models_tts/kokoro-e2e-realtime.onnx'`
   (the hash must be `313a2539…933da`).
6. **Read it.** `python3 app/proof/probe-table.py OUT_DIR`: per run tag, first audio (median, worst), render over audio (`renderMs / audioMs`), gaps and gap
   milliseconds per reply (`GapCounter`, T-237), underruns, thermal status, memory. A1 and A2 should agree with each other, B1 and B2 with each other; if A1 and A2
   differ by more than B differs from A, the run is noise and says nothing.
7. **Clean up.** Confirm the restore's `sha256sum` printed `313a2539…933da`; `adb shell rm -r /data/local/tmp/t231-ab`; remove `files/ab-orig` (`run-as ... rm -r files/ab-orig`).
   Confirm nothing in `files/models_tts` is named `adapter_*`. The probe puts the media volume and the mic grant back itself.

**What would count as a yes:** B's median gaps per reply at 1 or fewer (A had 3 to 8 underruns a reply on the locked phone), render over audio under 1.0 (A was about 2.0), first audio no worse
than A's (about 2.8 s locked and primed). Those phone figures are from the T-231 tracker notes, not committed; the A arm of this run replaces them. Anything less, and the library change (new speech-core mode, first native build from source) is not worth starting.

**What the A/B cannot settle:** the effect of bigger chunks (the chunks stay at 28 tokens); the memory of a real library mode (this one maps a 310 MB file as external data;
bjslab saw a lower peak than the phone's graph, ARM may differ); and how the speech sounds. Nobody has listened to the adapter's output. `ref` should sound as the phone's does, because it has the
same voice vector and the same durations (lengths equal), but its weights are FP32 and the phone's pack is FP16, and that was not compared by ear or by sample.

## Unverified, and owed to the phone

- Whether ONNX Runtime on Android opens `adapter_ref.onnx` and maps its external-data file beside it when speech-core loads it by path (the phone's own graph does the same with `kokoro-e2e.onnx.data`, so I expect so).
- Whether `adb shell am force-stop` then `restart-call` makes the call load the swapped graph fresh. The plan's maps check is there to say so.
- That `run-as ... cp /data/local/tmp/...` can read the staged files on this phone (it normally can, with the files at mode 644).
- The plan's quoting: a plan line becomes `adb shell <the rest>`, and the device's shell reads the single quotes. The plan was only printed, not run.

Licence: `make_adapter.py` and `adapter_check.py` are mine. The graph and weights they wrap are hexgrad's Kokoro-82M (Apache-2.0) as exported by onnx-community (Apache-2.0);
the phone's graph is soniqo's (Apache-2.0). speech-core's source was read for its input and output names; nothing is copied.
