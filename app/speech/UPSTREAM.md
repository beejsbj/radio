# soniqo speech-android, copied

- **Source:** https://github.com/soniqo/speech-android, tag `v0.0.29`, commit `63a49400d825070b6e26ba4bd4b5e13aba98e407` (2026-12-04).
- **License:** Apache-2.0 (`LICENSE` here). Attribution and bundled components: `NOTICE`.
- **Copied:** `sdk/src/main` (Kotlin SDK, manifest, JNI bridge source) and `sdk/consumer-rules.pro`, unchanged. The copy is commit `9992b38` on this branch. Not copied: the demo apps, the SDK's tests, and the `speech-core` submodule (`cc2a5a438ea1fbc2cbd14164eed635d6a3835b74`).
- **Changed here:** divergences in `src/` are listed below. `build.gradle.kts` and `src/test` are ours.

## Divergences from upstream

### 1. Interrupted downloads resume

`ModelManager.ensureModels` (and `plannedModelBytes`, which mirrors it) uses the `hadMarkers` guard that upstream's own `ensureLlmModels` and `ensureResumableSet` already use, and writes its markers (`version.txt`, `model-set.txt`, `precision.txt`, `kokoro-revision.txt`) before downloading instead of after. Upstream wrote them only once the whole set had arrived, so a first download cut short left no markers, and the next call wiped the finished files and the `.tmp` partials and fetched everything again from byte 0. Now an interrupted download resumes by Range. `src/test/kotlin/audio/soniqo/speech/ModelResumeTest.kt` covers it. Carry this change forward on every update until upstream makes it; each changed spot is marked "Cockpit Radio change".

### 2. Supertonic is pinned and hash-checked (T-212)

Upstream fetches `Supertonic-3-LiteRT` from `main`, lists none of its files in `EXPECTED_SIZES` or `MIN_SIZES`, and checks no hash. Here `ModelFile` has an optional `sha256`, and the Supertonic files carry `SUPERTONIC_REVISION` (commit `5bca7922d0fe6dc4f0bcf523b222c6ae78308e5a`, the head on 2026-12-13, last changed 2026-08-30) and `SUPERTONIC_SHA256` (the Hugging Face LFS hashes for the six graphs, each confirmed by hashing the downloaded file, and hashes computed from the downloaded JSON files). `downloadFile` checks a file's hash on its `.tmp` before renaming it into place (T-244: it used to check after the rename, so a crash in between left an unchecked file that the size check alone accepted), deleting a mismatch and failing the download without retrying. `EXPECTED_SIZES` and `MIN_SIZES` gain all 18 Supertonic files, so the metered-network prompt for a Supertonic call says about 555 MB (Supertonic's own folder also holds the 155 MB speech-recognition models) instead of 159 MB. `src/test/kotlin/audio/soniqo/speech/SupertonicDownloadTest.kt` covers it. Each changed spot is marked "Cockpit Radio change". Carry it forward on every update, and re-pin when moving to a newer Supertonic export (list the commit's files at `https://huggingface.co/api/models/soniqo/Supertonic-3-LiteRT/tree/<commit>`; a file's `lfs.oid` is its SHA-256).

### 3. A partial file the server can't resume is discarded (T-258)

`downloadFile` answered HTTP 416 (a `Range` that starts at or past the end) with a plain failure and kept the `.tmp` file, so a file whose whole body had arrived but not yet been checked and renamed (a download stopped there: Radio stops a download from its progress callback when the network turns metered) failed on every later try, for ever. Now a 416 for a resume discards the `.tmp` and retries from byte 0. `src/test/kotlin/audio/soniqo/speech/ModelStopTest.kt` covers it, with a server that answers 416 as Hugging Face does. The spot is marked "Cockpit Radio change". Carry it forward on every update.

Not changed: a Supertonic file already on the phone is not hashed again. Only files fetched by this build are checked; the readiness check still uses the size floors.

### 3. The speaker-embedding model is hash-checked (T-216)

The own-voice gate uses upstream's `SpeakerEmbedder` (ReDimNet2-B6, MIT, 51.2 MB), which upstream already pins to commit `e911e3f063899805f3d94ee5d1db53fff8e9f3e8` but does not hash. Here its two files carry `REDIMNET_SHA256`: the graph's Hugging Face LFS hash, and the licence file's hash computed from the file at that commit. A mismatch deletes the file and fails the download, as for Supertonic. `src/test/kotlin/audio/soniqo/speech/SpeakerEmbeddingDownloadTest.kt` covers it. The changed spot is marked "Cockpit Radio change".

### 4. The event log line carries no message text (T-282)

`src/main/cpp/jni_bridge.cpp`, `dispatch_event`: upstream logs each pipeline event at INFO with `text='%.60s'`, which put the first 60 characters of every transcript and reply in logcat. Here the line logs `text_len=%zu` (`event.text.size()`) in place of the text. The file has a modification notice at the top. `src/test/kotlin/audio/soniqo/speech/NativeLogTest.kt` covers it. The app build does not compile this copy's C++ (see "How it builds"), so the change reaches a phone only when the native libraries are built from source. Upstream's prebuilt `libspeech_android.so` in the 0.0.29 AAR still has the old format string. Carry this change forward on every update.

### 5. Source-only speech check (T-283)

The separate `Native speech` workflow compiles this JNI bridge and the pinned
Apache-2.0 [speech-core](https://github.com/soniqo/speech-core/tree/cc2a5a438ea1fbc2cbd14164eed635d6a3835b74)
with [Radio's patch](native-ci/speech-core.patch). Each changed file carries a
modification notice. The check builds only an arm64-v8a library for API 31.
It never packages or uploads it. The app still uses the T-284 path below.

The [source manifest](native-ci/sources.sha256) covers core and its notices,
ONNX Runtime 1.27.0 headers (MIT), and utf8proc 2.11.0 (MIT and Unicode data
licenses). Core supplies the LiteRT 2.4.1 headers. The checked 0.0.29 AAR
supplies the three runtime libraries listed in NOTICE and an ABI reference.
Only the reference is prebuilt for `libspeech_android.so`. Update the commit
pins and file hashes together. Build inputs must come from licensed sources.

The runner uses its installed NDK r29 and SDK CMake 4.1.2. After fetching,
it isolates the tests, configuration and build in a fresh network namespace.
The host test pauses between checking the queue and reading the detector.
The first stretch closes and the next one begins during that pause. Every
decoder sample must still match the sealed first stretch.

Before the first start, a Parakeet-EOU TranscribeOnly client can explicitly
enable `nativeEnableSourceBoundSpeech`. It must serialize capture and lifecycle,
pass the current `nativeInputGeneration` to `nativePushSourceBoundAudio`, and
reject callbacks from stale openings. The synchronous `onBoundSpeech` callback
keys start (1), end (2), final (4) and failure (12) by generation and stretch.
Only the final borrows the sealed samples. Consume them before returning.
The bridge clears the Java array on return. Handle missing callbacks with a
deadline. No app client opts in here.

## How it builds

The Kotlin layer compiles from this copy. The native libraries (`libspeech_android.so`, `libonnxruntime.so`, `libLiteRt.so`, `libc++_shared.so`, arm64-v8a only) come from soniqo's published `audio.soniqo:speech:0.0.29` AAR, the build of the same tag. The `extractSoniqoNative` task checks the AAR's SHA-256 before unpacking it. Only the separate native check compiles `src/main/cpp`.

### The prebuilt binary is modified (T-284)

`libspeech_android.so` in the packaged app is **not** byte-identical to the AAR's. soniqo's 0.0.29 binary logs the first 60 characters of every transcript and reply to logcat (the format string `text='%.60s'` in the JNI bridge's event line), and this module's own fix to `jni_bridge.cpp` (T-282) never reaches the phone because the bridge is not compiled here. So `extractSoniqoNative` rewrites those 12 bytes in the library after unpacking it: `text='%.60s'` becomes `text='%.0s' ` (the same length, so nothing in the ELF file moves; `%.0s` consumes the argument and prints nothing). The change is 4 bytes in one place in each library.

- The build fails unless the original string occurs **exactly once** in each `libspeech_android.so` it unpacks (`buildSrc/.../NativeLogPatch.kt`, tested by `src/test/kotlin/audio/soniqo/speech/NativeLogPatchTest.kt`), so an AAR upgrade that moves the string, doubles it or fixes it stops the build and someone looks again.
- `:app:verify<Variant>SpeechLogPatched` reads each built APK back, scans every `lib/<abi>/libspeech_android.so`, and fails unless the original is absent and the patched string is present once. It runs after `package<Variant>`, so `assembleDebug` runs it.
- This is the Apache-2.0 section 4(b) statement that the binary was changed. `NOTICE` says it too. Proof: `docs/proof/T-284/`.
- `shortcut:` the patch stands in for building the native code from source. Upgrade path: build `speech-core` and the bridge from source (above), where `jni_bridge.cpp` already logs `text_len`, then delete the patch step in `build.gradle.kts`, `NativeLogPatch.kt`, its test, and the APK check in `app/app/build.gradle.kts`.

To build the native code from source instead: add `speech-core` at the commit above, run soniqo's `setup.sh` (ONNX Runtime 1.27.0, LiteRT 2.4.1), install NDK `29.0.14206865` and CMake `4.1.2`, and restore upstream's `externalNativeBuild` block. That needs more memory than bjslab's 2 GiB job slot; use Daytona.

## Models

Downloaded on the phone at the first call by `ModelManager.ensureModels` into the app's private files (`files/models`), about 330 MB: Silero VAD v5, Parakeet-EOU 120M INT8, and Kokoro 82M with its dictionaries and eight voices. The call screen asks before downloading on a metered network. Nothing is committed. To pre-load them without the phone's own download, push a filled `models` directory with `adb push` and `run-as`; `docs/proof/T-211/review-fixes/models-pushed.md` records how it was done for Burooj's phone and how to remove it. Licenses are in `NOTICE`.

## Updating

Copy the new tag's `sdk/src/main` over `src/main`, bump `soniqoSpeech` in `gradle/libs.versions.toml`, and update the SHA-256 in `build.gradle.kts`, this file and `NOTICE`. The build then runs the binary patch above: if it fails because `text='%.60s'` is missing or appears twice, read the new binary's event log line (`strings -a libspeech_android.so | grep "event type"`) before changing the patch. If the new release no longer prints transcript text, delete the patch instead.
