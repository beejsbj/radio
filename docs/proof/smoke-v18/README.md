# Smoke test: Radio v18 (`0.1.18+889f0b9`) on the Mac's Android emulator

**Verdict: no crash, no ANR, no app bug found.** v18 installs, opens, reaches bjslab, loads the bot list, offers and checks updates, and runs rich chat, cards, themes and a call without a fault. Four things were not exercised on a real path, listed under "Not covered" below. The one ticket filed is a process gap, not a defect: [T-250](#tickets).

Build: `0.1.18+889f0b9` (versionCode 18), sha256 `06027945…be66`, copied from bjslab and checked before install. Device: the Mac's Android emulator (API 36, arm64, Google APIs), launched with `-no-audio`. Run on 2026-12-13, 16:05 to 16:23 local.

## Results

| # | Check | Result | What I saw |
|---|---|---|---|
| 1 | Install and first launch | **passed** | `adb install` Success; `versionCode=18`, `versionName=0.1.18+889f0b9`. Logcat cleared first; Radio opened, no `FATAL EXCEPTION`, no ANR. |
| 2 | Offline, before provisioning | **passed** | With no key: "Radio has no device key yet…" and a Try again button; the log shows one handled `BackendException$NoKey` warning. The ⋮ menu and the Notifications page open fine. [`02-no-key.png`](shots/02-no-key.png) |
| 3 | Connection | **passed** | `nc` from the emulator connected to `<bjslab tailnet address>:8643`. After provisioning the app loaded the bot list: **9 bots**, matching the API's own count. The count is from my live observation (I scrolled the list on the emulator and counted the rows, then asked the API); no screenshot of the live list is kept, so it can't be re-checked from this folder. |
| 4 | Updater: asks `/app/latest`, says current | **passed** | Menu → Check for updates: the screen's accessibility tree carried "Radio is up to date" with a Dismiss button; the server's `/app/latest` also says versionCode 18. I did not capture that banner as an image (the screen behind it lists real bots). |
| 4b | Updater: T-235 end-to-end from v17 | **not run: v17 is not kept on bjslab** | `~/.hermes/plugin-data/cockpit/app/` holds only v18. See [T-250](#tickets). |
| 4c | Updater: stand-in for 4b | **passed (partial coverage)** | A local fixture server offered v18's own bytes as "versionCode 19". The banner offered it ([17](shots/17-updater-banner-offers-newer.png), [18](shots/18-updater-after-install.png): the banner still says "Update available" because this was a same-version install, so it is **not** a success screen; the success evidence is the `INSTALL_SUCCEEDED` line in the logcat excerpt); *Update now* asked for "Install unknown apps" (granted); it downloaded 77.3 MB with progress, checked the sha256, and Android's installer returned `INSTALL_SUCCEEDED` (`lastUpdateTime` moved). With a wrong advertised checksum it refused: "The download didn't match what was published (expected checksum 0000000000…, got 06027945cf…). Radio threw it away and installed nothing" (shown only in [19](shots/19-updater-checksum-refused.png)). **Not covered:** the app coming back as a *higher* version and its "Radio updated · Now on …" banner. |
| 5 | Notifications setup | **passed (graceful); registration not run** | No UnifiedPush distributor on the emulator. The setup page says "The ntfy app isn't installed. Install it from F-Droid or Google Play, then come back." and disables its button; *Allow notifications* raised Android's permission dialog and the page ticked step 1 ([before](shots/05-notifications-nokey.png), [after](shots/05-notifications-after-allow.png)). No crash. `PUT /push` was never attempted, because there is nothing to register. |
| 6 | Off the live backend | **passed**, through a redirect (see "How fake mode ran") | **The app has no fixture mode**: `FakeBackend` is used only by unit tests, and `BuildConfig.BACKEND_URL` is baked in. With the redirect: bot list ([03](shots/03-fake-bot-list.png)); a conversation opened with synthetic history; a streamed Markdown reply (heading, bold/italic, numbered and bulleted lists, quote, inline code, link, fenced code) ([06](shots/06-chat-markdown-reply.png)); a tool line ([07](shots/07-chat-tool-line.png)); an approval card, answered, then shown as answered ([08](shots/08-approval-card.png), [answered](shots/08-approval-answered.png)); a single-choice question ([09](shots/09-question-card.png)) and a multi-select question with *Send answers* ([asked](shots/10-question-multiselect.png), [10](shots/10-question-multiselect-chosen.png), [answered](shots/10-question-multiselect-answered.png)); dark theme ([11](shots/11-dark-chat.png)) and light ([15](shots/15-rose-conversation-light.png)); offline send shows "Waiting for signal" and the message was delivered once the backend returned ([16](shots/16-offline-send.png): the bubble sits under "Waiting for signal"). The delivery evidence is the screenshot taken after the backend came back, [`16-offline-recovered`](shots/16-offline-recovered.png) (same bubble, no "Waiting for signal"); the fixture server's own log showed the `POST …/messages -> 202`, but that log is not kept, and the kept logcat excerpt has no delivery line for it (it trims the repeated outbox lines). I did not capture a mid-stream frame; I saw "Working…" in the header while it streamed. |
| 7 | Call screen, without the host mic | **passed in a dry run; the spoken-reply path partly covered** | See "The call" below. |
| 8 | Crash sweep | **passed** | Screens reachable in v18: bot list, Notifications page, ⋮ menu, a conversation (two bots), the call screen. **There is no settings screen, no voice switch and no cues switch in v18** (`docs/dev.md`: the Feel page comes later), so none was swept. Rotation (list; conversation, dark, landscape: [12](shots/12-dark-landscape.png)) and home → reopen kept the same process; 0 Radio `FATAL EXCEPTION` or ANR across the whole run. That "0" is from my own searches of the full logcat captures during the run (kept only on my machine, not in this folder); the kept excerpt is partial and cannot show it by itself. |

### The call (check 7)

How it ran without the host mic: the emulator was already launched with `-no-audio`, so it has no route to the Mac's microphone; and I never turned on the virtual microphone's host audio input. I also started the calls from a shell with the debug build's `proof_audio` option, which plays a WAV file in place of the microphone, and I **denied `RECORD_AUDIO`** when the call screen asked (it asked twice; `granted=false` throughout). The WAV was made with macOS `say` (a synthetic voice, "What is on my list for today?").

- **Models.** The first call downloaded about 334 MB into `files/models` from Hugging Face in roughly a minute, with "Getting voice ready… N%" on screen ([13](shots/13-call-getting-voice-ready.png)), then loaded them (Parakeet, Silero, Smart Turn, Kokoro). The keyword spotter is off, as documented (no `models_kws` bundle): the log says so.
- **Turn.** The on-device recogniser transcribed the synthetic phrase correctly; the turn model scored it `p=0.990` and ended the turn 579 ms after the speech. Proof calls are dry runs, so nothing was sent to any bot. The call screen showed the transcript ([14](shots/14-call-screen-ready.png)).
- **A reply spoken, with the output primer.** A proof call never follows the bot's stream, so a reply can't come from the fake backend. I used the debug `CallProbeService` instead, which speaks fixed replies through the call's own audio front (`primeOutput=true`, the calls' default). It needs the screen off and the keyguard up, so I woke the emulator's keyguard setting for the run (below). Replies 0 and 1 were synthesised and rendered (`chunks` 1 and 3, `audio_ms` 1225 and 3325, no failure). Reply 2 got no audio only because my 12-file proof audio finished and ended the call at that moment. **The first-audio times (8.0 s, 4.4 s) mean nothing**: emulated arm64 on a Mac has none of the S23+'s big cores, and the T-231 question (does a locked call move to the big cores) can only be answered on the phone. Audio goes to the emulator's null device, so nothing was audible; "spoken" means synthesised and written to the `AudioTrack`.
- **Ending.** *End call* in the UI ended it at once: the foreground service was gone, the app stayed up, same process. A call also ended by itself when its audio ran out.
- **Not run:** a real turn to a reply spoken back (a non-dry-run call opens the microphone path, so by your rule it was skipped: `not run: would open the microphone`).

## How fake mode ran

Published builds talk to `<bjslab tailnet address>:8643`, and the app only allows cleartext to that address. So I kept the address and moved what answers it:

1. [`fake-backend.py`](../../../app/proof/fake-backend.py) (stdlib Python, in `app/proof/`; it accepts any `cpr_` bearer, so it is not a reference for authentication) runs on the Mac at `127.0.0.1:18643` and speaks contract v0 with made-up data: two bots, a short history, streamed events, tool lines, approvals, questions, and (with `--apk`) an APK to offer at `/app/latest` and `/app/apk`. It never contacts bjslab. Say `tool`, `approve`, `ask` or `pick` in a message to get that behaviour.
2. In the emulator: `adb root`, then `iptables -t nat -A OUTPUT -d <bjslab tailnet address> -p tcp --dport 8643 -j DNAT --to-destination 10.0.2.2:18643` (`10.0.2.2` is the Mac). The app, key and URL are the real ones; only the far end is fake. From then on nothing from the app reached bjslab.

## What I changed on the emulator, and put back

`adb root` (now `adb unroot`); the NAT rule (deleted, none left); media volume 5 → 0 → 5; the lock-screen setting (`locksettings set-disabled`, was `true`, set `false` for the probe, put back to `true`); appearance (dark, then back to light); screen sleep/wake once. Radio is uninstalled (so its "Install unknown apps" grant, models, notification and record-audio decisions went with it). The emulator is closed from the Device panel, not shut down.

## Privacy and safety record

- **Live conversation: one slip, contained.** Early on, a press by a stale element reference opened Otto's conversation on the live backend (I was after the ⋮ menu). I backed out at once without looking at it, and sent nothing. But opening it made the app copy that conversation's history into its local database, and a later fake-mode screenshot showed it. I deleted that screenshot and the two copies I had saved from that run, wiped the app's data (`pm clear`), provisioned again, and only then took the screenshots in `shots/` (I checked all 22 of them: each is synthetic text, a settings or permission page, or the fake two-bot list). The history never left the emulator, and uninstalling removed the database. No message was sent to a live bot at any point.
- **Bot list.** The live list shows each bot's description, so I took no screenshot of it and kept none; I report only that it loaded and has 9 bots. Screenshot 03 is the fake list.
- **Microphone:** see "The call". `RECORD_AUDIO` was never granted.
- **Key.** Throwaway device `radio-emulator-smoke`, issued with `python3 -m cockpit.keys … issue` (not `issue-key.sh`), never printed, delivered through a 0600 file and `run-as` (the app consumed the drop file within a second). Revoked afterwards: `list` on bjslab shows it as `revoked 2026-12-13T21:23:26Z` (the store keeps revoked records, so it stays in `list` with that status, as the older proof keys do), and the key now gets HTTP 401. The key file is deleted on bjslab (`shred`, directory removed) and on the Mac (`rm -P`, directory removed); I searched both home directories for strays. `radio-s23`, the phone's key, is untouched and still active. Nothing touched the phone, its ADB, the gateway, Hermes Agent or any bot's settings; nothing was spent.
- **Logcat** ([`logcat-excerpts.txt`](logcat-excerpts.txt)): a partial excerpt of 195 lines, filtered to Radio's own tags plus `AndroidRuntime`, with stack frames dropped. 51 of the lines are `AndroidRuntime` lines from other short-lived processes (`am`, `uiautomator`, the automation helper), none from Radio's. All 15 `text=`/`transcript=` fields in it are redacted (they are the synthetic call phrase and its partials). The two `FATAL EXCEPTION` entries (pids 5198 and 5223) are not Radio: they are my own `uiautomator dump` colliding with the automation helper, and I stopped using it.

## Observations (none worth a ticket)

- **Offline header:** a failed connection shows raw text in the conversation header, "Can't reach the backend: Failed to …", cut off at the edge. Reads as a developer message; the message itself is honest.
- **`RadioVoiceFront: microphone loop didn't stop; leaving its recorder unreleased`** appeared when a proof call ended (twice). In a proof call the "mic loop" is the file reader, so I can't say whether a real microphone ever does this; the T-213 phone proofs would show it if so.
- **First launch** skipped 59 to 75 frames on the emulator (emulated arm64), once. Not measured on the phone.
- **Dry-run call screen** stays on "Connecting to Otto…", because a dry run never follows the bot. Debug-only.
- **Call screen asks for the microphone** as soon as it opens, even while a proof call is running.

## Not covered

1. The v17 → v18 update (4b), and the post-update "Radio updated" banner.
2. A real turn → reply spoken back, and the call on the phone's real audio (7).
3. Push registration and a push arriving (needs a UnifiedPush distributor, such as the ntfy app).
4. Anything on the S23+: the big-core effect of T-231, real-microphone hands-free turns, battery and locked-screen behaviour.

## Tickets

- **T-250**: keep the previous published Radio build on bjslab so the updater's end-to-end can be re-run (low, a process gap).

## Files

`logcat-excerpts.txt`, `shots/` (all synthetic or settings screens). The fixture server is [`app/proof/fake-backend.py`](../../../app/proof/fake-backend.py).

Screenshots are numbered after the check they belong to, so **01** and **04** are missing on purpose: no screenshot was taken at install (01), and 04 would have been the live bot list, which I did not keep (the descriptions are the bots' own text). 02 is the no-key screen, and 05 the notifications page.
