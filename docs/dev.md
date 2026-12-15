# Building, testing and installing Radio

There are two parts: the `cockpit` platform plugin for Hermes Agent (`plugin/`), and the Android app (`app/`). They meet at contract v0 ([docs/contract/v0.md](contract/v0.md)). The plugin tests write the scripted fixtures in `contract/fixtures/v0/`, beside streams captured from the live plugin, and the app tests read both (see that folder's README).

On bjslab, heavy commands go through the job queue (`cockpit resources run`), and every phone step holds the phone lock. Each section below gives the command as CI or an agent runs it.

## Plugin tests

One command, from the repository root:

```sh
plugin/test.sh
```

- With Hermes Agent at `~/.hermes/hermes-agent` (or `HERMES_AGENT_DIR`), it runs every test, including the adapter tests that load the plugin through Hermes Agent's own plugin discovery and routing. It uses Hermes Agent's virtualenv, and installs a pinned pytest into `plugin/.testdeps` with `uv`.
- Without Hermes Agent, it runs only the contract, key-store and event-hub tests.
- `COCKPIT_RECORD_FIXTURES=1 plugin/test.sh` rewrites `contract/fixtures/v0/` from the tests. Without it, a test fails when its output differs from the recording. Commit changed recordings with the change that caused them, then run the app tests.

On bjslab:

```sh
cockpit resources run --profile local-small -- plugin/test.sh
```

## App build and tests

One command, from the repository root:

```sh
app/build.sh testDebugUnitTest assembleDebug
```

- It needs JDK 17 and an Android SDK with `platforms;android-37.1` and `build-tools;36.0.0`. Point at the SDK with `ANDROID_HOME`, or with `sdk.dir` in `app/local.properties` (not committed).
- Every version is pinned in `app/gradle/libs.versions.toml`, and the wrapper pins Gradle 9.6.0 by checksum.
- `gradle.properties` fits the build in bjslab's 2 GiB queue slot: a 768 MiB heap, Kotlin compiling inside Gradle's own process, one worker, and a 512 MiB test JVM (Robolectric needs more than the 256 MiB that was enough before). Larger Gradle heaps were OOM-killed there.
- `build.sh` runs `./gradlew --no-daemon --max-workers=1` with `-Dorg.gradle.jvmargs=` set to `gradle.properties`'s value. Gradle prefers `~/.gradle/gradle.properties` to the project's, and bjslab's sets `-Xmx2g`, so a plain `./gradlew` there gets a 2 GiB heap and a cold build is OOM-killed in the slot. A command-line `-D` wins over both files.
- The unit tests run the backend client against MockWebServer serving the contract fixtures, and the conversation reducer against the fake backend loaded from the same fixtures, including a reply captured from Hermes Agent. `ConversationScreenTest` draws the conversation screen with Compose under Robolectric (API 34: Robolectric runs API 35 and later only on Java 21) and feeds it that captured reply one event at a time.
- The debug APK lands in `app/app/build/outputs/apk/debug/app-debug.apk`.
- **One debug key, kept outside the repo (T-233).** Every debug build, on every host, is signed with the same key, so any debug APK installs over any other and over the Radio already on the phone. The key is **not in the repository**: it is the keystore bjslab's `~/.android/debug.keystore` holds (PKCS12, alias `androiddebugkey`, password `android`), and a public repo would let anyone sign an APK that Android accepts as an update to Radio, with Radio's data and device key.
  - **Where it lives.** `~/.cockpit-radio/debug.keystore` on a build host, mode 600. On the Mac: `mkdir -p ~/.cockpit-radio && ssh bjslab 'cat ~/.android/debug.keystore' > ~/.cockpit-radio/debug.keystore && chmod 600 ~/.cockpit-radio/debug.keystore` (don't overwrite the Mac's own `~/.android/debug.keystore`; other projects use it). On bjslab the same file is `~/.android/debug.keystore`: `export RADIO_DEBUG_KEYSTORE=$HOME/.android/debug.keystore`, or copy it to `~/.cockpit-radio/`. To use another path, pass `-Pradio.debugKeystore=PATH` or set `RADIO_DEBUG_KEYSTORE`.
  - **Missing key.** An assemble or install task fails at once with a message saying where to get it. Tests don't need it.
  - **Daytona.** The runner never uploads files named `*.keystore`, `*.jks`, `*.p12`, `*.pem` or `*.key`. Stage a copy in the upload root under another name (untracked, not ignored by git), and point the sandbox at it: `RADIO_DEBUG_KEYSTORE=$PWD/signing/debug-key.bin sh -c 'cd app && ./gradlew assembleDebug'`. `signing/` is in `.gitignore`, and the build refuses to run while git tracks anything under a `signing/` folder or any `*.keystore`, `*.jks`, `*.pkcs12`, `*.p12`, `*.pfx`, `*.bks`, `*.jceks`, `*.pk12`, `*.p8`, `*.pem` or `*.key` (`app/check-tracked-keys.sh`, tested by `app/test-check-tracked-keys.sh`). Still: never stage it inside a checkout you will commit from.
  - **Guard.** `.gitignore` ignores `*.keystore`, `*.jks`, `*.pkcs12`, `*.p12`, `*.pfx`, `*.bks`, `*.jceks`, `*.pk12`, `*.p8`, `*.pem`, `*.key` and `signing/`. Every build runs `checkNoTrackedKeys` (`app/check-tracked-keys.sh`), which fails while git tracks any of those names (any case, any odd characters in the name) or anything under a `signing/` folder, and also fails, with a plain message, when it can't look (git missing, an unreadable index, a `.git` git can't use such as a dangling link, `GIT_DIR` pointing nowhere, no temporary directory in a checkout; an unusable `TMPDIR` is refused on Linux and falls back on macOS). `GIT_DIR` overrides the folder's own `.git`: the guard then checks the repository `GIT_DIR` names. Git decides what is a checkout, so a subfolder, a `git worktree` and a submodule are all read. It skips only where git says there is no repository and no `.git` of any kind exists here or above, such as a Daytona upload. `app/test-check-tracked-keys.sh` tests it; `app/proof/mutate-check-tracked-keys.sh` breaks it twenty-three ways and checks the test notices each.
  - **Check a build.** `apksigner verify --print-certs app-debug.apk` should show certificate SHA-256 digest `8063da543d9e65ccf8ec4267e0710439f67af51d4990720f0ae36bef236a98ca` on every host. If the key is ever rotated, only the file (and this digest) changes.
- **Gradle download.** `gradle-wrapper.properties` points at Gradle's GitHub release (`github.com/gradle/gradle-distributions`), the same zip the pinned checksum covers, because `services.gradle.org` is blocked on Daytona. The daytona-run runner's own URL rewrite only looks at a wrapper at the upload root, and this one is in `app/`.
- The app talks to the backend URL in this machine's `cockpit.backendUrl` (below). Build against another backend with `-Pcockpit.backendUrl=…` or `COCKPIT_BACKEND_URL`.

## Machine-local settings (T-274)

Values that must stay out of the repository live in one private file per host: `~/.cockpit-radio/local.properties` (override the path with `COCKPIT_RADIO_CONFIG`), mode 600, never committed. These values are bjslab's tailnet address, the phone's ADB name and Bitwarden secret ids. The app's Gradle build reads it; scripts read it through `tools/local-config.sh KEY`, which fails loudly, naming the key and the file, when either is missing (tested by `tools/test-local-config.sh`).

| Key | Used by | Hosts |
| --- | --- | --- |
| `cockpit.backendUrl` | the app build (`BACKEND_URL`, the generated `network_security_config.xml`, `assets/cockpit-backend-url.txt`); `plugin/install.sh` listens on its host; `publish-app.sh` checks APKs against it; `plugin/proof/*.sh` | bjslab, Mac |
| `radio.adbSerial` | `app/install-on-phone.sh`, `app/proof/*.sh` (`ANDROID_SERIAL` overrides) | bjslab, Mac |
| `bws.ntfyTokenSecretId` | `plugin/install.sh` (`COCKPIT_NTFY_TOKEN_SECRET_ID` overrides), `plugin/proof/ntfy-publish-check.sh` | bjslab |
| `bws.deviceKeySecretId` | `plugin/proof/history-check.sh`, `history-count.sh` | bjslab |
| `bws.organizationId`, `bws.infrastructureProjectId` | `plugin/store-key-in-bws.py`, `plugin/provision-ntfy.sh` | bjslab |

- **Filling it.** On bjslab and the Mac the file already holds all six (written 2026-12-14). For a new host, copy it: `mkdir -p ~/.cockpit-radio && ssh bjslab 'cat ~/.cockpit-radio/local.properties' > ~/.cockpit-radio/local.properties && chmod 600 ~/.cockpit-radio/local.properties`. The values: the backend is `http://<bjslab tailnet address>:8643/cockpit/v0` (`tailscale ip -4` on bjslab); the ADB name is what `adb devices` lists for the phone; the Bitwarden ids come from `bjs-bws secret list <project>` on bjslab. Ids are pointers, not secrets, but they stay out of the repo.
- **Without it.** A build still works (CI, tests, Daytona) but talks to the placeholder `http://cockpit-backend.invalid:8643/cockpit/v0` and warns. `plugin/publish-app.sh` refuses that APK, and refuses any APK whose `assets/cockpit-backend-url.txt` isn't this machine's `cockpit.backendUrl`, so a Radio that can't reach its backend is never offered as an update. A Daytona or cloud build meant for the phone passes `-Pcockpit.backendUrl=…` or `COCKPIT_BACKEND_URL`.
- **Cleartext.** `res/xml/network_security_config.xml` is generated from the URL (`backendFiles` in `app/app/build.gradle.kts`): plain HTTP is allowed to the backend's host alone, and only when the URL is `http`.

On bjslab:

```sh
export ANDROID_HOME=/home/admin/android-sdk
cockpit resources run --profile local-small -- app/build.sh testDebugUnitTest assembleDebug
```

## Installing the plugin on bjslab

Every install, config change and restart holds the plugin lock.

```sh
lock="flock -w 1800 /home/admin/.cache/cockpit-radio/plugin.lock"
$lock plugin/install.sh
$lock plugin/restart-gateway.sh T-207 "load cockpit plugin"
```

- `install.sh` copies `plugin/cockpit/` to `~/.hermes/plugins/cockpit/` and writes the commit it came from to `INSTALLED_FROM` there, **last**, only after every step has succeeded (so a failed install leaves the old value, and the file is proof of a good install only together with the install's own exit status 0). It enables the plugin, writes `platforms.cockpit` to `~/.hermes/config.yaml` (listen on the host of `cockpit.backendUrl`, port 8643), and runs `sync-routes.sh`. It refuses to run when Hermes Agent's core checkout has changes, and checks the core again afterwards. It never touches the core.
- `restart-gateway.sh` restarts the gateway only when no run is active, and appends a line to `/home/admin/.cache/cockpit-radio/gateway-restarts.log`.
- `uninstall.sh` undoes the install: it disables the plugin and its platform, removes the `cockpit-*` routes from `gateway.profile_routes` (keeping every other route), removes only the two display keys `install.sh` wrote (`display.platforms.cockpit.tool_progress` and `.live_status`, and `tool_progress` alone in each bot profile) so a `display.platforms.cockpit` setting made by hand survives, and removes the plugin's files. It copies `config.yaml` to `config.yaml.bak-<time>-cockpit-uninstall` first. Device keys are kept. Its test runs it against a throwaway copy of a config with a stub `hermes`, because the real `hermes config set gateway.*` also nudges the running gateway.

**Failures are not hidden (T-246).** Removing a key goes through `plugin/unset-config-key.sh`, which treats only Hermes Agent's "Config key not set" as success. `hermes` missing from `PATH`, or an unreadable config, fails `uninstall.sh` and `profile-display.sh --remove` with the reason on stderr. A profile name is matched against the folder `~/.hermes/profiles/<name>` exactly, which is how `sync-routes.py` writes it; Hermes Agent also normalises the name it is given (case, say), so a hand-written route that differs only in that way would be skipped with a message.

**Missing and failing profiles (T-246).** `profile-display.sh` (run by `install.sh`) visits each profile a cockpit route names. A route naming a profile with no folder under `~/.hermes/profiles/` is reported on stderr and skipped, and the rest are still done; a crash in `sync-routes.py`, or a `hermes config set` that fails, makes it exit non-zero. `install.sh` reports that failure only after its check that Hermes Agent's core is unchanged.

**Hermes' config backups are left alone (T-246).** Each `hermes -p <bot> config set` can leave a copy of that bot's `config.yaml` in `<profile>/backups/config/` (`config.yaml.good.<time>`). Hermes Agent owns that folder: it skips a copy identical to the newest, and keeps the newest five per reason (plus at most one older, larger `good` copy, spared in case a shrinking write would otherwise rotate out the last full-size config), so it can't grow without limit. The scripts don't delete from it, because those copies are the profile's recovery points and the cleanup would mean guessing at another program's files.

**A new bot needs a route.** Hermes Agent runs a message in a bot's profile only when `gateway.profile_routes` says so. `sync-routes.sh` writes one route per served profile (`cockpit-<bot>`). After adding a profile, run it again and restart the gateway. Until then, Radio gets `503 bot_not_routed` for that bot.

## The plugin's data is private (T-257)

Everything the plugin keeps under `~/.hermes/plugin-data/cockpit` (`history.db` with its `-wal` and `-shm` files, `devices.json`, `push.json`, `uploads/`, `feedback/`, `app/`) is for the gateway's user alone: **folders 700, files 600**, whatever the process umask.

- **New data.** Every writer goes through `plugin/cockpit/private.py`: a folder it makes is 700, a file 600, and the database file is made 600 before SQLite opens it (SQLite gives its side files the database's mode), and a history database that is a symbolic link is refused with an error rather than opened, because SQLite would follow it and make the target with the umask's mode. When the adapter starts it also makes the plugin's own data folder 700, because Hermes Agent makes that one, with the umask; a `device_store`, `upload_store` or `feedback_store` set in the configuration can sit anywhere, so its folder keeps its own mode (the files the plugin writes in it are still 600; each is said once at startup, without the path). A folder or file that is already there is left as it is, except the data folder, the history database and its side files. No helper changes the mode of what a symlink points at: a link inside the data folder is left alone, and `make_file` makes no file through one, dangling or not. (Between the check and the `chmod` a path could still become a link; `~/.hermes` is 700 and the `admin` group has no other members, so nothing races it, and `private.py` says when to make that airtight.)
- **Existing data.** `plugin/install.sh` runs `plugin/tighten-data.sh ~/.hermes/plugin-data/cockpit`: folders to 700 and files to 600 under that folder, changing no content, owner or timestamp, following no symlink, and touching nothing outside it (not `plugin-data/` itself, which other plugins share). It runs in `install.sh` right after the new code is copied in and before any step that can stop the install; a failure of it is printed at once, with the hint to re-run it, and the later steps still run; if a later step then stops the install, that message is already out, and if none does, the install exits non-zero at the end (a profile-display failure's status takes precedence when both fail). **`install.sh` and `restart-gateway.sh` are two separate commands**: run them one after the other, never chained with `&&`, or a failure to tighten would skip the restart. To run it by hand: `plugin/tighten-data.sh ~/.hermes/plugin-data/cockpit`. **Running it again is always harmless**, and it fixes anything an older plugin wrote since: a publish between the install and the gateway restart, say, by the old code, leaves a 644 APK until the next run. A trailing slash is fine, a symlinked data folder is refused, a file that vanishes is skipped, and a folder it cannot change is listed and fails the exit status only after everything else is done.
- **Who reads the app folder.** Only the gateway: `/cockpit/v0/app/latest` and `/app/apk` are served by the plugin itself, behind the device key, and no web server, container or other service reads that path. So `app/` is private too. **Publish as the gateway's user** (`admin` on bjslab): `plugin/publish-app.sh` writes 600 files there, which another user could not publish over or read.
- **Check the modes** (names and modes only, no content): `stat -c '%a %n' ~/.hermes/plugin-data/cockpit ~/.hermes/plugin-data/cockpit/*`.

## Stopping one turn (T-301)

`POST /cockpit/v0/bots/{bot}/turns/{turn}/stop` (`docs/contract/v0.md`, "Stopping one turn") stops one running turn and nothing else. A call's take-back (T-298) and a barge-in stop (T-217) call `Backend.stopTurn(botId, turnId)`; the `turnId` is the one from the turn's `TurnStarted`.

- **What it does.** `CockpitAdapter.stop_turn` checks the id against `turn_ledger.py` (the turn must be the one running for that bot, or one that finished), then calls Hermes Agent's own `interrupt_session_activity` for that turn's session. The running turn watches for that signal every 200 ms (the voice-interrupt path, `gateway/run_turn.py`) and interrupts its agent softly. It does **not** send `/stop`, which also ends the session's subagents and background processes, and it never cancels the session's task or drops its queue. What a caller can rely on is in `docs/contract/v0.md`, "Stopping one turn".
- **Which run an id covers.** A queued follow-up runs inside the same processing task as the turn before it, so the plugin retires that turn's id when the runner takes the follow-up off the queue (`CockpitAdapter.get_pending_message`); a message with an id then gets its own turn id and `turn.started` from Hermes Agent's follow-up hooks. **Two things the id does cover that a caller might not expect:** a typed text message sent to a busy bot in interrupt mode joins the running turn (it is redirected into it, not queued) and has no id of its own, so the running turn's id stops it too; voice turns never join. And three narrow paths still run a follow-up under the earlier id, without passing through `get_pending_message` and without hooks: an interrupt's own text, a leftover `/steer`, and a wake promoted from the overflow list. None is on Radio's normal route. The tests drain the queue the way the runner does (`_dequeue_pending_event`), with and without the hooks. A failed stop does not publish `status: idle`; only one that took effect does.
- **The one non-public piece.** The session key comes from `BasePlatformAdapter._event_session_key`, a protected method: Hermes Agent's published plugin list has no way to build the key. `shortcut:` in `adapter.py`; a test pins that the key it gives is the one the gateway guards. If a Hermes Agent update moves it, stopping answers 503 `stop_unavailable` (and logs once); nothing else changes.
- **Not run against a real turn.** The tests play the gateway's turn with a stand-in that watches `has_pending_interrupt` as the real one does. That the real agent stops, and its reply is discarded, is read in the source and proved only by the live recipe in `docs/proof/T-301/README.md` (a real bot turn: Burooj's yes first).
- **Deploy.** The plugin change needs `plugin/install.sh` and `plugin/restart-gateway.sh` (as under "Installing the plugin on bjslab"); the app does not call the route until a caller is wired.
- **Undo.** Revert the commit, then install and restart. Until the app calls the route, nothing else notices.
## Every bot answers a call in short spoken style (T-297)

A **voice turn** (a turn in a call) and a **voice message** reach the bot with Hermes Agent's own per-turn ephemeral system prompt set: `plugin/cockpit/spoken_style.py` holds the note ("This turn is spoken aloud. Answer like a phone call: one to three short sentences, plain words, no lists, headings, markdown, links, code or emoji. ..."), and `CockpitAdapter.send_text` puts it in the event's `channel_prompt`. Hermes Agent applies that at API call time and never writes it to the transcript, so the transcript and Radio's history hold only what Burooj said. It is stored with the session, though (see "Stored with the session" below). A typed message has no `channel_prompt`, so the bot keeps its written style.

- **Why this route.** The bot's profile is not touched, and no `spoken-style` plugin is installed in any profile. That matters because Hermes Agent keeps one plugin manager per profile home (read in `hermes_cli/plugins.py`, not run), so a hook the cockpit plugin registered would most likely run only in the gateway's own (default) profile, not in `otto`, `rose` or the rest; and an installer that copied a plugin into each profile would miss a bot added later. The channel prompt rides the event the cockpit plugin already builds, so a bot added later (and a profile that has never had a plugin) gets it with its route. Nothing here is Hermes Agent's core, and no `hermes` command runs.
- **Otto.** His own `spoken-style` plugin (`~/.hermes/profiles/otto/plugins/spoken-style`, Burooj's, not part of this repo) still adds its own short-style note ("one to three short sentences… offer to post it in text") to the user message on every spoken turn. **Since T-311 that is not harmless.** On a turn that asked for depth, Otto gets the long note in the system prompt and his plugin's short note after his words, which is later in the request and nearer what he answers (Hermes Agent appends a `pre_llm_call` hook's text to the user message, `agent/turn_context.py`). The long note says outright that any limit of that kind doesn't hold this turn, but whether the model obeys it over the later note is not checked: only a real call shows it. Removing or adapting Otto's copy is Burooj's call, because it is a profile change; until then, depth on request may still come back short with Otto. No route inside the cockpit plugin puts its note after his. `MessageEvent.channel_context` is put *before* his words (`gateway/run_inbound.py` prepends it), so Otto's note would still come last. A cockpit `pre_llm_call` hook never runs on his turns: each profile loads only the bundled plugins and its own (`hermes_cli/plugins_discovery.py`), and the cockpit plugin isn't one of Otto's (#44 round 2, Opus). The clean fix is the profile change, Burooj's call.
- **Cost.** The note sits in the system prompt for a spoken turn only, and that prompt is part of the cached agent's signature. So each switch between a voice turn (or voice message) and a typed message makes Hermes Agent rebuild the bot's cached agent: the whole conversation is sent uncached once, and the time to build the agent lands on that turn. The turn that pays is the **first answer of a call** after a typed message, which is the answer where delay matters most; a chat that mixes voice messages and typed ones switches often. Inside a call (all voice turns) the prompt stays steady and nothing is rebuilt. Neither the delay nor the cost is measured yet: the live recipe (`docs/proof/T-297/README.md`, step 3) times it. The cache-safe alternative (Otto's hook adds the note to the user message) can only be installed per profile, which is the gap this route closes: the price of covering every bot, and one added later, without touching a profile.
- **Stored with the session.** The note is kept out of the transcript but Hermes Agent stores it in two places (the session's routing entry as its prompt pin, and the admission record) so that turns the gateway starts on its own, such as a background process finishing, a delegation completing or a restart's resume, reuse the last human turn's channel prompt. Two consequences, neither a privacy matter (what is stored is the fixed note, never Burooj's words): after a call, a follow-up the bot posts to the chat by itself is in spoken style (including "offer to post it in text" inside a text chat) until the next typed message; and after the undo below, a session whose last human turn was spoken keeps the note on those turns, across restarts, until that session's next message. A spoken follow-up after a call is accepted as wanted; if it is not, the fix is a Radio-side change, not a profile one.
- **Check (no paid turn).** `plugin/test.sh cockpit/tests/test_spoken_style_hermes.py` walks a fake profile tree (the default profile and eight profiles, none with a plugin) and shows each gets the note on `voice_turn` and `voice_message`, and none on typed text.
- **Check live (a real bot turn each, so Burooj says yes first).** `docs/proof/T-297/README.md`.
- **Undo.** What #33 added to live behaviour is two lines in `plugin/cockpit/adapter.py` (the `spoken_style` import and the `channel_prompt=channel_prompt_for(kind)` argument in `send_text`); the rest (`spoken_style.py`, the checker, its tests, the proof README, and a `KIND=` option in `ask-bot.sh`) is not loaded by the gateway. Later pull requests edit those other files, so a whole-commit `git revert` of `097df4b3` conflicts, and even reversing #33's patch fails on a changed comment next to the second line. The undo therefore deletes exactly those two lines. In the checkout the plugin is installed from, with `$lock` as under "Installing the plugin on bjslab":
  1. `git fetch origin`, then `git status --short` must print nothing. If it prints anything, stop and tell Burooj; install nothing.
  2. `git switch --detach origin/main` (a detached HEAD, so no branch is made and nothing needs deleting).
  3. `sed -i -e '/^from \.spoken_style import channel_prompt_for$/d' -e '/^ *channel_prompt=channel_prompt_for(kind),$/d' plugin/cockpit/adapter.py`, then check three things: `grep -c channel_prompt_for plugin/cockpit/adapter.py` prints `0` (it also exits 1: that is fine); `git diff --stat` names only `adapter.py`, with 2 deletions; and `python3 -m py_compile plugin/cockpit/adapter.py` prints nothing and exits 0. If any is not so (the code has moved), stop: take the way out in step 7 and ask; do not improvise an edit on bjslab.
  4. `git commit -am "undo spoken style (local, not pushed)"`. Check that `git status --short` prints nothing. `spoken_style.py` stays in the tree, unused (a comment in `send_text` still mentions it): harmless.
  5. Install, with the exit status captured, never through a pipe (a pipe hides it): `out="$($lock plugin/install.sh 2>&1)"; status=$?; echo "install exit $status"; printf '%s\n' "$out" | tail -5`. The first line must say `install exit 0`, and the last line printed must be `installed cockpit plugin from <git rev-parse HEAD> ...`. If either is missing, **do not restart**: go to step 8. The files may already be copied; `INSTALLED_FROM` is written last, so it still names the commit before this attempt, which means the files on disk can be newer than `INSTALLED_FROM`, and any gateway restart before the next good install loads them. **`install.sh` runs `hermes plugins enable` and `hermes config set` for the plugin's own keys, and re-applies `display.platforms.cockpit.tool_progress off` in each routed bot's profile; `restart-gateway.sh` runs `hermes gateway restart`.** These are the documented install steps; they never touch a bot's approvals setting or Hermes Agent's core, and running them twice is harmless. Then `$lock plugin/restart-gateway.sh <ticket> "undo spoken style"; echo "restart exit $?"`.
  6. Check the last line of `/home/admin/.cache/cockpit-radio/gateway-restarts.log` says `restarted` (and `restart exit 0`). A busy gateway refuses the restart (the log then says `not restarted`) and keeps running the old code, whatever `INSTALLED_FROM` says. If it says `not restarted`, wait until the gateway is idle, run the restart again, and check again; do not go on until it says `restarted`. Voice turns then reach each bot with no note, as before; Otto's own plugin carries on; a session's leftover note goes at that session's next message. `INSTALLED_FROM` now names the local revert commit: that is the undo, and only for as long as it is wanted.
  7. **The way out before step 5** (nothing was installed, so install nothing and restart nothing): `git fetch origin`; if step 3 left the edit uncommitted, `git restore --source=HEAD --staged --worktree -- plugin/cockpit/adapter.py` (that one path); `git switch main` (git warns that it leaves the revert commit behind: that is expected, the commit stays in the reflog and no branch holds it); `git merge --ff-only origin/main` (refuses, and so stops you, if `main` has diverged); then `git rev-parse HEAD` equals `git rev-parse origin/main` and `git status --short` prints nothing. The live gateway is untouched.
  8. **Re-apply** (after step 6, or after an install that failed in step 5): do step 7's commands, then install the same way as step 5 (first line `install exit 0`, last line `installed cockpit plugin from <sha>`, where `<sha>` is `origin/main`), restart, check the log's last line says `restarted`, and check `~/.hermes/plugins/cockpit/INSTALLED_FROM` names that commit. If this install fails too (no `install exit 0`, or no `installed cockpit plugin from` line): **stop, do not restart, and report** what it printed; the gateway keeps running what it loaded before. Never leave the live gateway on the local revert, nor on a local-only revert of the revert, because `INSTALLED_FROM` would then name a commit no one else has.

  This was run once from start to finish in a scratch clone of `main` plus this change (git, `sed`, `py_compile` and `install.sh` for real against a throwaway Hermes home; stub `hermes` and `systemctl`, the first restart refused as a busy gateway does): `docs/proof/T-297/undo-dry-run.txt`.

## A turn can ask for a longer or a shorter reply (T-311)

Calls stay short by default (T-297). When Burooj asks for depth ("walk me through how the backup works", "explain it", "in detail", "the long version"), that turn's reply may be as long as the explanation takes; when he asks for less ("briefly", "the short version", "in one sentence"), it is one sentence. The next turn is back to the usual style: nothing carries over.

- **Who decides, and when.** `ReplyLengthRules` (in `:call`) reads the turn's own words as the engine sends it (`CallEngine.dispatch`), so no judge is waited on and no network round trip is added to a turn. It reads clause by clause, and the last ask wins ("the long version, no wait, the short version" is short). A refusal cancels only the ask it governs ("don't explain", "not in detail"; but "I don't get it, explain" is long), and reported speech only an ask in someone else's clause ("Sam asked me to explain it"; but "the log says it failed, explain why" is long). A reminder's or note's content and "tell me more later" ask for nothing. The judge's vocabulary has the question (`JudgeQuestion.ReplyLength`, answered `Short`, `Usual` or `Long`); the call doesn't ask it, and `FallbackJudge` answers it by the same rule. Provisional (T-311): asking the judge would cost a wait on every turn; to use it, ask before dispatch and send its answer instead.
- **On the wire.** `CallAction.SendVoiceTurn.replyLength` becomes the send's `reply_length` (`"long"`, `"short"`, or nothing for the usual style; `CallRuntime.replyLengthOnWire`), on a voice turn only. Typed text never carries it (the plugin refuses it there with 400), so a typed message never picks up voice styling. See `docs/contract/v0.md`.
- **In the plugin.** `spoken_style.channel_prompt_for(kind, reply_length)` gives the turn `LONG_SPOKEN_NOTE` or `SHORT_SPOKEN_NOTE` in place of the usual note, on that turn's channel prompt (Hermes Agent's per-turn ephemeral system prompt, as in T-297). No bot's profile, persona or lasting instruction changes, and the notes name nobody.
- **Costs, named.**
  - *A rebuild on each switch, twice.* The channel prompt is part of the cached agent's signature (T-297, "Cost"), and Hermes Agent joins it onto the system prompt at API time. A long or short turn changes it, so Hermes Agent rebuilds the bot's cached agent and sends the system prompt, the tool schemas and the whole call so far uncached, on that turn **and again on the next usual turn**. That second one is the ordinary question right after an explanation, so Burooj will likely hear it as a slower answer. Only calls with a turn that asked pay. Not measured: T-310 should time "the first usual turn after a long one" as its own row.
  - *A cheaper route, not built.* Keep the channel prompt steady and put only the length note in the event's `channel_context`, which Hermes Agent prepends to the user message: the cached prefix then holds and nothing is rebuilt. It does nothing for Otto: the note would sit *before* his words (`gateway/run_inbound.py`), and a profile's own note, appended after them, still comes last. The price: the fixed note is written into the transcript and history, which breaks "the transcript holds only what Burooj said" (T-297), and the field is meant for backfill. Burooj's trade-off; don't change it without measuring.
  - *Stored with the session.* Hermes Agent pins the last human turn's channel prompt for turns it starts on its own (a background process finishing, a delegation, a restart's resume). So a background follow-up right after a long turn may also come long. It ends at Burooj's next turn.
- **Stopping a long explanation.** Talk (or, hands-free, speaking over it once lane A's barge-in lands) stops it as it stops any reply; `ReplyLengthTimelineTest` covers this in the engine. **Not checked on the phone:** a real long reply interrupted in a real call.
- **Check (no paid turn).** `:call:test` (`ReplyLengthTimelineTest`, `ReplyLengthRulesTest`), the app's `HermesBackendTest` and `ReplyLengthWireTest`, and `plugin/test.sh cockpit/tests/test_reply_length.py`.

## Radio never turns on Hermes Agent's `/voice` (T-260)

Hermes Agent's `/voice` mode makes the gateway speak replies through its own paid speech provider, and Radio speaks replies on the phone itself. The plugin answers `/voice` in `send_text` (`plugin/cockpit/voice_guard.py`) so the gateway never runs it for a Radio chat; the contract note is in `docs/contract/v0.md`. **Three Hermes Agent mechanisms act after that check and could turn other text into `/voice`:** `quick_commands` aliases in a profile's config, `command:<name>` hook rewrites, and `pre_gateway_dispatch` rewrites. None is configured today. Before adding one that could produce `/voice` for a cockpit chat, read that note. To see whether any chat has a voice mode set (read-only): count the entries of `~/.hermes/gateway_voice_mode.json` whose key contains `cockpit`; there should be none (`docs/proof/T-260/state-check.txt`).

## Attachments and the share menu (T-223)

What it is and how it travels: `docs/contract/v0.md`, "Attachments". The pieces:

- **Plugin:** `plugin/cockpit/attachments.py` (types, limits, the store), the multipart branch in `server.py`'s `post_message`, and `adapter.py`'s `_attach`, which hands the files to Hermes Agent's own media cache and sets the message event's `media_*` fields. Uploads are in `~/.hermes/plugin-data/cockpit/uploads/` (`extra.upload_store`, `extra.attachment_days`). A new install needs no setup: the folder is made on first use, and the purge starts with the gateway. The plugin's Hermes-backed tests (`test_attachments_hermes.py`) run only where Hermes Agent is importable, so run them on bjslab, as under "Plugin tests".
- **App:** `attachments/` (the policy, the stager that copies the file and has `ImageScrubber` rewrite every still image, the share-intent parser), `store/ConversationStore.kt`'s `attachment` table, and the outbox, which sends the files with the message and deletes the phone's copy once the backend has the message. `RadioGraph` sweeps `files/outgoing` at startup for any file no queued message holds (older than an hour).
- **Share target:** a share of text, a link, images or a PDF to Radio opens a bot picker (`SharePickerScreen`); `file://` addresses and addresses of Radio's own providers in a share are dropped (`ShareIntents`), because another app could use them to make Radio read its own files; the chosen bot's composer gets the text and files, and nothing is sent until Burooj taps send.
- **Camera:** the "Camera" item uses `ACTION_IMAGE_CAPTURE` through a `FileProvider` into `cache/camera/`, so Radio asks for no camera permission.

To try it by hand on the phone (only with Burooj's yes to drive it):

1. Attach: in a conversation tap the paperclip, pick **Photo**, choose a picture; its preview shows above the composer with an × to remove it. Send. The photo shows in the conversation, and the bot's reply describes it.
2. Share: in Chrome, **Share** a page, choose **Radio**, then a bot. The link is in that bot's composer; send it.
3. Bad signal: turn on airplane mode, send a photo (the bubble says "Waiting for signal"), turn it off, and watch the message deliver once.

## Publishing the app build (T-235)

After a merge to main is deployed, publish main's debug APK, so Radio's "Check for updates" finds it. On bjslab, in a checkout at the merge commit:

```sh
export ANDROID_HOME=/home/admin/android-sdk
cockpit resources run --profile local-small -- app/build.sh assembleDebug
plugin/publish-app.sh app/app/build/outputs/apk/debug/app-debug.apk
```

- `publish-app.sh` reads the version out of the APK (`aapt2`), the SHA from `HEAD`, and refuses an APK built from another commit, older than the published one, of another package, or not signed with the shared debug key (`apksigner`; the key's public digest is in the script, `COCKPIT_SIGNER_SHA256` overrides it after a rotation). It copies the APK (named with its checksum, so republishing a version is one atomic swap) and `latest.json` into `~/.hermes/plugin-data/cockpit/app/` (`COCKPIT_APP_DIR` overrides); the running plugin serves from there, so it needs no gateway restart. The plugin code itself (the two routes) still arrives with the usual `plugin/install.sh` and gateway restart.
- Check it with the device key: `GET /cockpit/v0/app/latest` should show the merge's SHA.
- **Merge subagents:** run this after deploying, as the last step of every merge to main that changes the app. Build from a full clone of main (`git fetch --unshallow` first if it is shallow: the build refuses a shallow clone, whose count is its depth).
- **Version numbers (`app/git-version.sh`):** `versionCode` is the number of commits on main the build contains. On a branch it is the count where the branch left `origin/main`, not the branch's own, so a branch build put on the phone for a proof never outranks main's next build (Android refuses a lower `versionCode` over a higher one, and Radio can't be uninstalled without losing its models). `versionName` carries HEAD's short SHA either way. `app/test-git-version.sh` tests the rule. Daytona uploads and other `.git`-less builds pass `-Pcockpit.versionCode=N -Pcockpit.sha=SHA`.

## Device keys

```sh
plugin/issue-key.sh radio-s23 /home/admin/.cache/cockpit-radio/radio-s23.key
```

This issues the device's key, writes it to a new 0600 file for provisioning, and stores it in Bitwarden as `COCKPIT_RADIO_DEVICE_KEY`. It never prints the key. Issuing again for the same device revokes the earlier key.

To list or revoke, from `~/.hermes/plugins`:

```sh
python3 -m cockpit.keys --store ~/.hermes/plugin-data/cockpit/devices.json list
python3 -m cockpit.keys --store ~/.hermes/plugin-data/cockpit/devices.json revoke radio-s23
```

Revocation takes effect on the next request, with no restart.

## Installing the app on the phone

From bjslab, under the phone lock:

```sh
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
  app/install-on-phone.sh app/app/build/outputs/apk/debug/app-debug.apk /home/admin/.cache/cockpit-radio/radio-s23.key
rm /home/admin/.cache/cockpit-radio/radio-s23.key
```

The script sets media volume to zero, installs the APK, and drops the key into the app's private files with `run-as`. The app moves the key into its keystore-backed vault on start and deletes the drop file, and the script checks that it did. Leave out the key file to reinstall without reprovisioning.

## Checking the live plugin by hand

```sh
plugin/proof/ask-bot.sh /path/to/keyfile otto "reply with just the word ready"
```

This sends one message and prints the bot's events until the turn completes. Keep prompts short: these are Burooj's live bots.

## Calls (T-211)

A call is push-to-talk in direct mode: tap **Talk**, speak, tap **Send**. The phone recognises the speech, sends the transcript to the bot as a voice turn (contract: `kind: "voice_turn"`), and speaks the bot's reply. Open one from a conversation's call button.

- **Modules.** `app/call` is the call engine, pure Kotlin with no Android; `./gradlew :call:test` runs its timeline tests (seam 1) on a plain JVM. `app/speech` is soniqo's speech SDK, copied (see `app/speech/UPSTREAM.md`); the app's audio front (`voice/VoiceFront.kt`) and call runtime (`calling/`) sit on both.
- **Models.** Not in the repository. The first call downloads about 340 MB from Hugging Face into the app's private files, `files/models` (Silero VAD, Parakeet-EOU 120M, Kokoro 82M, and Smart Turn v3.2 for hands-free turns; licenses in `app/speech/NOTICE`), and the call screen shows the progress. On a metered network it asks first. An interrupted download resumes where it stopped, and ending the call doesn't stop it. Later calls load the models from there. They can also be pushed over ADB instead (`app/speech/UPSTREAM.md`).
- **No audio is kept.** In a push-to-talk call the microphone runs only while Talk is on; in a hands-free call (the default) it runs for the whole call, until it ends or something interrupts it. Either way, samples pass through memory to the recogniser (and, hands-free, the turn model and the keyword spotter) and are dropped. Only the transcript leaves the phone.
- **Locked phone.** `CallService` is a foreground service (microphone and media playback) with a silent notification, so a call keeps going with the screen off. Started from the app it holds the microphone; started by intent from a shell it holds media playback only, and the first press of Talk in the app adds the microphone.
- **Start a call from a shell** (no screen needed):

  ```sh
  adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
    -a dev.burooj.cockpitradio.action.START_CALL --es bot otto --es name Otto
  adb shell dumpsys activity services dev.burooj.cockpitradio   # the running call
  adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
    -a dev.burooj.cockpitradio.action.END_CALL
  ```

- **The locked-phone proof** runs all of that on bjslab under the phone lock, refusing to run unless the phone is locked and on Wi-Fi:

  ```sh
  flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
    app/proof/call-locked-proof.sh app/app/build/outputs/apk/debug/app-debug.apk
  ```

## Voices (T-212)

In direct mode the phone speaks each bot's reply in that bot's own voice, so Otto and Rose can be told apart by ear. Two speech engines sit behind the same speech SDK interface (`voice/VoiceEngine.kt`), and each bot has a voice in each.

- **Which engine speaks.** `VoiceEngine.Default`, set from the bake-off table in [docs/research/2026-12-13-voice-bakeoff.md](research/2026-12-13-voice-bakeoff.md). The Feel page's **Voice engine** switch chooses it for calls started from the app (T-214); to try one on a single call from a shell, add `--es engine kokoro` (or `supertonic`) to the `START_CALL` intent above. The first call on an engine downloads that engine's models.
- **Which voice a bot speaks in.** The backend decides. The bot list carries `voice: {"kokoro": …, "supertonic": …}` for each bot (`docs/contract/v0.md`), and the call picks the active engine's id when it opens. A bot with none is spoken in the engine's default voice.
- **Changing a bot's voice.** The picks that ship are `PROVISIONAL` in `plugin/cockpit/voices.py`. To change one without a code change, set it in `~/.hermes/config.yaml` on bjslab and restart the gateway (plugin lock, restart log, as above):

  ```yaml
  platforms:
    cockpit:
      extra:
        voices:
          rose: {kokoro: bf_emma, supertonic: F5}   # either engine may be left out
  ```

  The ids must be in the plugin's catalogue (`KOKORO_VOICES`, `SUPERTONIC_VOICES`); anything else is ignored and logged as "ignoring a voice in the plugin's configuration". A new voice means extending the catalogue and, for Kokoro, `VoiceAssets.KOKORO_ENGLISH_VOICES` in the app.
- **Kokoro's English voices.** The SDK downloads one voice per language, so only `af_heart` is English. `VoiceAssets` fetches the other eight English presets (1 KB each) from the same Hugging Face revision when a Kokoro call opens. A voice that is missing on the phone (offline at the first call, or a voice the plugin names that the app doesn't have) is spoken in the engine's default voice and logged once (`RadioVoiceFront`); it never fails the reply.
- **Supertonic's models.** Fetched only when a call is set to speak with Supertonic, after the same metered-network prompt, which states about 555 MB. They are pinned to a Hugging Face commit and checked against SHA-256 (`app/speech/UPSTREAM.md`, change 2).
- **Hearing the samples.** The bake-off renders a line per bot in each engine to WAV files (see the research note for where they are). `python3 app/proof/make-sample-spec.py` writes the list from the plugin's voice table.
- **Running the bake-off again** (debug build, phone locked, media volume 0, nothing plays):

  ```sh
  python3 app/proof/make-sample-spec.py > /tmp/samples.json
  flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
    app/proof/bakeoff-locked-proof.sh app/app/build/outputs/apk/debug/app-debug.apk /tmp/samples.json out-dir
  ```

  It installs the APK, starts `VoiceBenchmarkService` by `am start-foreground-service`, waits for it, and pulls back `results.json` and the WAVs. `app/proof/bakeoff-table.py out-dir/results.json` prints the table.

## Delivering messages when Radio is closed (T-228)

A message Burooj sends is queued on the phone first (T-210), then delivered by the **outbox**. Two things run it, and never at once:

- **The in-app runner** (`OutboxRunner`, in the view model's scope) delivers while Radio is open, retrying after one to thirty seconds. It stops with the screen.
- **The background worker** (`OutboxWorker`, WorkManager) delivers when Radio is closed. Sending, retrying a failed message, and stopping the app with something still queued each ask for one pass (`WorkManagerOutboxScheduler`, unique work `outbox-drain`, `NetworkType.CONNECTED`).

How it behaves:

- **One drain at a time.** Both use the one `Outbox` of the process (`RadioGraph`), whose lease (a mutex) lets one drain run; the other waits, then finds the queue empty. A drain cancelled mid-send lets the lease go, and the message, still queued, is sent again under the same id, which the plugin answers as a duplicate.
- **A network is not the tailnet.** The `CONNECTED` constraint only says the phone has some network. The plugin is on the tailnet, so a pass that can't reach it ends with `Result.retry()`: WorkManager runs it again after a wait that grows by 20 seconds each time (linear, so a long outage doesn't push the next try hours away; Android caps it at five hours). The message stays queued and is never marked not sent. Only a refusal that can never succeed (an unknown bot) marks it, as before.
- **Logcat.** The worker logs `Delivered the queue` or `Can't reach the backend yet, will try again` under the tag `CockpitRadioOutbox`.

Phone proof, with the phone locked (debug builds have a receiver that queues a message from a shell, because there is no screen to type on):

```sh
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
  app/proof/background-send-proof.sh app/app/build/outputs/apk/debug/app-debug.apk
```

It force-stops Radio, queues "test from Radio's background sender, no reply needed" to Otto, waits for the worker's log line, and asks the plugin's history route (`plugin/proof/history-check.sh`) whether the message is there exactly once.

## Hands-free turns (T-213)

Calls are hands-free by default: the microphone stays on for the whole call and the call engine decides when each turn ends. Push-to-talk is still there: start a call with `--ez hands_free false`.

- **How a turn ends.** After each short pause (300 ms of silence), Smart Turn v3.2, the turn model, judges from how the speech sounds whether Burooj has finished. A pause it calls complete ends the turn; one it calls unfinished keeps the turn open, for up to 3 s of pause. Saying "send now" (or tapping **Send now**) ends the turn at once; "hold on" keeps it open through any pause until he speaks again, for up to 30 s of silence. A phone call or another app taking the audio stops the microphone and sends what was heard; the chip says **Mic off**, and tapping **Send now** starts it again. The pause slider, the fallback method, ends a turn after a fixed pause instead (1.2 s by default). The settings are `CallSettings` in `app/call`; the Feel page exposes them (T-214, below). **A late "hold on" holds only until he speaks again (changed by T-219, on purpose).** When the hold acts after Burooj's next stretch has already started (the spotter's hit or the transcript ending in "hold on" arrives late), the hold is released when that stretch proves to be speech, so the turn ends at the normal pause; before, the hold ran on for up to 30 s after he had carried on. This is closer to "until he speaks again"; it is pinned by `HandsFreeTurnsTimelineTest` ("a late hold on after Burooj has carried on…", red on main's rule: `expected:<8861> but was:<35861>`). Rules: `app/call/.../HandsFreeTurns.kt`; timelines: `HandsFreeTurnsTimelineTest`.
- **How long it takes.** In hands-free calls the recogniser transcribes while Burooj speaks, so only the last moment is left at a pause, and the turn model runs once that pause's transcript is in (side by side, the two slowed each other several-fold). A command phrase counts when the keyword spotter hears it, or when Burooj says it on its own after a pause. A transcript that only ends in one ("tell Rose to hold on") waits up to 1 s for the spotter, which lags by about 650 ms, and without it the words stay in the turn: losing Burooj's words is worse than missing a command (provisional). A late hit never reaches into the next turn. On the S23+, with synthetic speech and the phone locked, a finished turn ended a median 1.9 s after the speech (p90 2.2 s), and about 0.6 s at the start of a call; `docs/proof/T-213/README.md` has the breakdown.
- **While a reply plays,** speech and command phrases are ignored, so the bot's own voice coming back is never taken as a turn. Barge-in (T-217) replaces this.
- **The turn model** is soniqo's audio-in export of pipecat's Smart Turn v3.2 (`soniqo/Smart-Turn-v3.2-ONNX` at `b48fdbe2`, int8, 11.1 MB, BSD-2-Clause). The app downloads it with the other speech models (`SpeechModels`), for push-to-talk calls too, so there is one model set and one shared download. It runs on ONNX Runtime's Java API (`onnxruntime-android` 1.27.0), the same release soniqo's native library is built with, so the APK keeps one `libonnxruntime.so` (`pickFirsts` in `app/app/build.gradle.kts`).
- **The keyword spotter** is soniqo's streaming spotter running sherpa-onnx's GigaSpeech keyword-spotting Zipformer (`sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01`, Apache-2.0). Its files are rearranged into the layout soniqo's spotter reads and pushed to the phone; the app does not download them. Without them, hands-free calls still work, and the command phrases count only when said on their own after a pause (the log says `keyword spotter off`). To build and push, on bjslab:

  ```sh
  app/models/kws/build-bundle.sh /tmp/radio-kws
  flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/push-private-files.sh /tmp/radio-kws models_kws
  ```

  The bundle is about 14 MB on the phone. With Smart Turn (11.1 MB), T-213 adds about 25 MB to the speech models.
- **The latency proof** plays synthetic speech into a real call in place of the microphone (debug builds only, `--es proof_audio DIR`, never sending a turn to the bot) and logs the time from the end of the speech to the end of the turn. Make the audio with Kokoro voices on any machine, then run the proof on bjslab with the phone locked:

  ```sh
  uv run --with kokoro-onnx --with scipy python -I app/proof/turn-latency/make_utterances.py kokoro-v1.0.onnx voices-v1.0.bin /tmp/utterances
  flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock \
    app/proof/turn-latency/turn-latency-proof.sh app/app/build/outputs/apk/debug/app-debug.apk /tmp/utterances /tmp/radio-kws > proof.log
  python3 -I app/proof/turn-latency/summarise.py proof.log /tmp/utterances/utterances.tsv
  ```

  Kokoro's model files are `kokoro-v1.0.onnx` and `voices-v1.0.bin` from `thewh1teagle/kokoro-onnx`'s `model-files-v1.0` release.

## Scrolling back and catching up (T-229)

A conversation opens on the newest page of history; scrolling up to the top loads the next older page, until the conversation's start (`Conversation.hasOlder` goes false). The message being read stays where it is while older ones arrive above it (`ConversationScreen`: items are keyed by id, and only a change to the last message scrolls the list to the end).

- **Catch-up saves per page.** `ConversationSync.catchUp` fetches whatever is newer than the **watermark** (the newest position stored), then resumes the **gap**: the range below the watermark that an interrupted walk had not yet reached, kept as `(floor, cursor)` beside the watermark. After every page the page and its progress are stored in one transaction (`ConversationStore.apply(page, progress)`), so a connection that dies at any point is resumed by the next, which costs one look at the newest page plus the pages not yet fetched. One gap is kept: a second walk cut short widens it over what is stored already (refetching that is harmless: pages merge by message id).
- **A log id.** Every history page and `GET /cockpit/v0` carry `log_id`, made when the plugin's `history.db` is created. If a page's `log_id` differs from the one a bot was synced against, the file was made afresh and its positions start over: the phone forgets its stored positions and sync progress (the messages stay) and syncs again from the newest page. A page with no `log_id` never counts as a change.
- **The store's access.** One lock covers reads and writes (`SqlDatabase` is one connection); `radio.db` is opened lazily on the store's worker thread (`ConversationStore.opening`), never on the main thread that builds `RadioGraph`. The schema is version 3 (`gap_floor`, `gap_cursor`, `log_id` on `sync_state`); an older database is upgraded in place.
- **Logcat.** Each history page logs its positions and counts, never text, under `CockpitRadioSync`.
- **Phone proofs:** `docs/proof/T-229/phone-recipe.md`. `plugin/proof/history-count.sh BOT` counts a bot's messages on the live plugin (run on bjslab).

## Switching bots by name, and the judge (T-215)

Mid-call, "Rose, what's for dinner" moves the call to Rose: that turn and the ones after it go to her conversation, and her replies are spoken in her voice. "Tell Rose's sister I'm late" stays with the bot the call is with. The call engine decides (`CallEngine`, ADR 0002), and asks the judge only when a turn names another bot; a turn that names none is sent at once.

- **Who judges.** The plugin's judge chain (`POST /cockpit/v0/judge/addressed`, `plugin/cockpit/judge.py`) when it answers; otherwise the phone's own rules (`AddressingRules` in `:call`). The phone falls back when the plugin can't be reached, answers 503 `no_judge`, or takes longer than 3 s; the engine falls back itself after 4 s.
- **The chain is off by default,** so out of the box the phone's rules judge every line. Each provider either bills (the paid Gemini key, Jev through OpenRouter) or, on the free Gemini key, lets Google train on Burooj's words. To turn it on, once Burooj has said yes to that, add one line in `~/.hermes/config.yaml` on bjslab and restart the gateway (plugin lock, restart log, as above):

  ```yaml
  platforms:
    cockpit:
      extra:
        judge_chain: [gemini-paid, jev]   # any subset, in any order; omit to turn it off
  ```

  Leave the free key (`gemini-free`) out: Google trains on what it is sent, so in the chain it would get Burooj's real lines whenever the billed providers fail (the paid key had no credit on 2026-12-02). It is for measuring on synthetic lines only, and the plugin refuses it in the chain unless `judge_allow_training_provider: true` is also set.

  Each provider gets 1 s (`judge_timeout`, in seconds, changes it), and the whole chain 2.5 s, half a second under the 3 s the phone waits for it, so a late provider's answer still reaches the phone; a provider left with no time is not asked. The chain moves to the next provider only when one fails, never because an answer is unsure. The keys come from the gateway's environment: `GEMINI_API_KEY` (paid) and, only if the free key is allowed, `DECIDE_GEMINI_API_KEY`; Jev runs `~/.local/bin/jev`, whose launcher finds the OpenRouter key itself. The gateway logs which provider answered and how long it took, never the line.
- **Measuring a judge.** `contract/judge/` holds the labelled set (synthetic lines only). `:call:test` measures the phone's rules on it; `plugin/judge-eval.py gemini-free` measures a provider and refuses the billed ones without `--allow-billing`. Results: `docs/proof/T-215/quality/`.

## The own-voice gate (T-216)

Once Burooj enrols his voice (Feel page, "Your voice"), a hands-free call sends only his own speech, and only while he is talking with a bot. Without an enrolment, and in push-to-talk, calls are as before.

- **Enrolment.** He reads a fixed passage (about 15 s) on the call's microphone setup. The reading stays in memory; Radio keeps only the voice print, a 192-number JSON file with the model it came from, in no-backup storage (`no_backup/own_voice/voice-print.json`). "Remove my voice" deletes it. The voice model, soniqo's ReDimNet2-B6 (MIT, 51.2 MB, hash-pinned in `ModelManager`), downloads at the first enrolment: at once on Wi-Fi, only after a yes on mobile data.
- **The check** (`voice/OwnVoice.kt`, `VoiceFront`). Each stretch of speech is printed once transcribed and compared with the print; stretches over 6 s are judged window by window, and every window must pass. Under 0.5 s of audio, a model that won't load, a failed print or a print from another model count as "unjudged", which the gate treats as someone else: it fails closed, and a model that won't load says so on the call screen. The threshold, `OwnVoiceCheck.THRESHOLD`, is 0.40 and provisional; tune it with the recipe in `docs/proof/T-216/README.md`. Debug builds log each answer with its score (`adb logcat -s RadioVoiceFront | grep "own voice"`); release builds log the answer and its time only. Neither logs words.
- **The gate** (`OwnVoiceGate` in `:call`). Someone else's stretch is dropped where it arrives: no turn, no judge question, no transcript line, no mark. Each of his own turns goes to the judge: the gate is open from the call's start, closes when the judge hears him turn to someone in the room or after `gateQuietMs` (60 s) of quiet, and once closed only a line that calls a bot by name opens it ("Say a bot's name to talk again" on the call screen). With the judge chain off, the phone's rules cannot hear him turn away, only names and quiet.
- **The judge stays out of the way while the conversation flows** (T-298, `JudgeQueue` in `:call`). With the gate open, a turn that names no other bot is sent the moment it ends, and the judge is asked about it at the same time. Waiting for the judge first: a turn that names another bot, one said while the gate is closed, a "bye", and any line said while the bot still works on one of the call's turns (the gateway's `busy_input_mode: interrupt` would hand that turn over to it). Verdicts apply in the order the lines were said, however they come back. A reply waits for its turn's verdict (at most 4 s), and never cuts another reply: it waits for that one to end. A "meant for the room" answer takes the turn back: its line leaves the call screen, its reply is never spoken, and the gate closes. A line sent at once gets its "heard you" at its verdict, so never for a line taken back (with the chain on, up to 2.5 s later than before). **The trade-off, with the chain on:** the line to the room has already reached the bot before the judge can say so. Its run is stopped at the take-back, by its id (T-301's route, `StopBotTurn`; a turn not yet started is stopped when its `turn.started` comes; a 404, 503 or 501 is logged, never retried; the stop goes out on the scope that outlives the call, so an "Otto, bye" in the same seconds doesn't cancel it), but until then the bot may have acted on it (tools that need no approval, memory), and its conversation keeps the line. If the bot is busy with work from elsewhere (Telegram, a scheduled job), Radio can't see it, and the line interrupts that work as any voice turn would. **Where the stop doesn't reach:** a call that ends before the run has started (no `turn.started` comes to a call that's over), and a 503 `stop_unavailable` (not retried); a typed message sent to the bot in those seconds joins the room line's run (contract v0), so the stop ends it too. At the end of a call, a held line whose verdict is in goes by that verdict, so a line judged "for the room" never leaves the phone. A named line said right after a take-back gets its own turn (voice turns never join a running one, contract v0); a reply that still comes under the taken-back turn's ids is never spoken. With the chain off (the default) nothing changes but the wait: the phone's rules never hear a turn away. Timelines: `FlowingTurnsTimelineTest`, `FlowingTurnsOrderTimelineTest`; device recipe: `docs/proof/T-298/README.md`.
- **Costs.** The check adds about one print per stretch to the time before a turn is sent (the model card says about 250 ms per 6 s window on a desktop CPU; not measured on the S23+). With the gate, the judge is asked about every turn, not only those naming another bot; since T-298 a flowing turn is not held for that answer, so the judge adds nothing to its time. **With the chain off, nothing is billed. With it on, every hands-free turn is a billed judge call**, the lines said while the gate is closed included.
- **Fails closed, in order** (rounds 2 and 3). Each transcript is checked against its own stretch's audio, by its place in line, and against every other stretch still waiting for a transcript: it passes only if all are his, so a slip in the pairing usually loses a line of his. That is not a guarantee: another voice can still pass as his in two cases (its transcript arrives more than 5 s after its pause; or his transcript never arrives and the other voice's arrives while its own stretch is still open). Neither has been seen on the phone, and closing them would lose more of his lines, so it is Burooj's decision (T-283). The 5 s limit cuts both ways: against 10 s, case 1 is reachable from a shorter delay, and case 2's window (his unpaired stretch still waiting) shrinks from 10 s to 5 s. Waiting stretches are let go after 5 s (`StretchAudio.STALE_MS`, provisional; the log gives a count each time, never content), at most 4 keep their audio, and the gate shutting or the call ending lets go of it. The audio held is at most about 9.6 MB (4 waiting stretches of 30 s as 16 kHz floats, 7.7 MB, and the 1.9 MB capture buffer that is always allocated), and 1.9 MB more while each stretch whose transcript is in is being checked. A stretch over 30 s (said on the call screen, only when its first 6 s are his, which is one voice print rather than five; another voice's is just dropped), one heard while the gate was shut, or a transcript with no stretch is unjudged. A keyword-spotter hit inside another voice's stretch, or within 2 s after it, does nothing. A voice print that won't read shows "Voice print damaged, enrol again" on the Feel page.

## Voice messages (T-224)

Burooj records a message in the conversation screen, outside a call, and sends the words (never audio). The bot's answer comes back as a **voice reply** and is spoken.

- **Recording.** The mic button beside the attach button: tap to start and tap to stop, or hold and let go. "Send now" (spoken, or from the keyword spotter) sends too. With the "Listen for Hey <bot>, message:" switch on (off by default; it keeps the microphone on, with the phone's indicator showing, while the conversation is in front: the microphone goes off the moment it is paused, not only stopped), saying the phrase starts a recording and every other word is dropped as it is recognised. The rules are `VoiceMessageRecorder` in `:call`, played by timeline tests; `VoiceMessageRuntime` wires it to a hands-free `VoiceFront`.
- **A recording that doesn't end in a send** (the screen is left or backgrounded, the microphone is taken, a minute of quiet) is put in the composer as a draft. It is never sent unasked.
- **Wire.** `kind: "voice_message"` on the send; the plugin hands Hermes Agent the transcript as a voice-type event, and marks the answer `kind: "voice_reply"` on the stream, in history and in the push (`"voice": true`). See `docs/contract/v0.md`, "Voice messages". **Deploy the plugin before the app:** a plugin from before T-224 refuses the new kind with a 400.
- **Queueing, and a busy bot (a decision, reversible).** Voice messages are stored like typed ones (kind kept in the `message.kind` column) and leave the outbox in the order made, while the phone is offline or the send is waiting. What happens when one arrives while the bot is **busy** is Hermes Agent's business, and a voice message follows the gateway's busy-input setting **exactly as a typed message does** (Radio mirrors Telegram). On the live gateway that setting is `display.busy_input_mode: interrupt`, so a voice message sent while a bot is working **interrupts the running turn**, as typing does, and the message is then handled in order. A side effect to know: Hermes Agent's "busy" acknowledgement goes out through the adapter during the interrupted turn, so if that turn was itself answering a voice message, the acknowledgement is marked as a voice reply and spoken. The alternative, not built: the plugin holds a voice message until the bot is idle and only then hands it over (so it never interrupts, and queued turns wait). The test that covers queueing, `test_replies_to_messages_queued_behind_a_running_turn_...`, uses a stand-in gateway, so it proves the order and the reply forms, **not** Hermes Agent's real busy handling.
- **Playing replies.** Open screen: a new voice reply is spoken by itself on a headset (wired, USB, Bluetooth, hearing aid) or with "Speak voice replies on the phone's speaker" on; otherwise it has a play button. Radio closed: the push is spoken by `ReplyPlaybackService` under the same rule, or the notification plays it when tapped. If Android refuses a background service start, the notification plays it on tap. **A reply plays by itself only if it arrives live**: made after the screen came on (its time against the phone's clock, with 5 s of slack for the two clocks), while no call runs, and not already heard. What catch-up, history, scrolling back, a stream replay or an earlier visit brings in is older than the screen and gets a play button. A voice reply a push spoke or announced is remembered as heard (`heard_reply` table, ids only), so it survives a restart. During a call a voice-reply push is a plain notification: nothing starts and nothing plays on tap.
- **Speech models.** Recording and speaking use the call's models. They are never downloaded from here on a metered network; the screen says to start a call once on Wi-Fi.
- **Privacy.** No audio file is written, not even a temp one. Transcripts are not logged by the app or the plugin (a plugin test checks the log). Nothing here stores a transcript beyond the conversation itself.
- **Proofs on the phone** (`not run` until Burooj has the phone on): `docs/proof/T-224/README.md`.

## The Feel page, feedback and timings (T-214)

The **Feel page** (the bot list's **Feel** button, or **Feel settings** in the tap after a call) holds the switches calls run with: **Talking** (hands-free or push-to-talk), **End of turn** (the turn model or a pause) with the **Pause** slider, and the **Voice engine**. They are kept in the app's private preferences (`feel/Feel.kt`, `FeelStore`) and apply from the next call; `--ez hands_free` and `--es engine` on a `START_CALL` intent still override them for one call. A later ticket adds its switch as a field of `FeelSettings`, a key in `FeelStore`, a contract name in `feelSettingsForFeedback` and an entry in `FeelPage.sections`; the screen draws it from there.

How a call's feel reaches bjslab (contract: `POST /cockpit/v0/feedback`):

- **The tap after a call.** When a call that got as far as talking ends, Radio asks "How did the call with Otto feel?" over whatever is on screen: **Felt good**, **Felt off**, or **Not now**. The tap goes with the call's settings.
- **"Radio, that felt off".** Said during a call, in either kind of call and even while a reply plays, it marks the moment with the call's settings and the last 30 s of transcript (`CallEngine`, `FeltOff`). The phrase never reaches the bot while its turn is unsent: it comes off the turn with any lead-in words ("Okay, Radio, …", "Hey Radio …"), even split by a short pause, and the rest of the turn still goes. "Radio" as a thing ("on the radio, that felt off") is Burooj's words (T-261; the rules are in `docs/contract/v0.md`). It counts from the transcript; the keyword spotter also hears it once the bundle is rebuilt with the third phrase (`app/models/kws/build-bundle.sh`, then push it as under T-213).
- **Timings.** Every turn records when Burooj stopped speaking, when the turn ended, when it was sent and when the reply's first audio played; the call sends them all when it ends. Logcat shows the numbers only: `RadioTurnTiming: turn-timing endOfTurnMs=… firstAudioMs=… outcome=…`.

Records are retried for about 40 s if bjslab can't be reached, then dropped (a `shortcut:` in `CallFeedback.kt`). A dry-run proof call sends nothing unless started with `--ez proof_feedback true` (debug builds).

**On bjslab** each record is one JSON file, mode 600, under `~/.hermes/plugin-data/cockpit/feedback/<UTC day>/`, deleted after 30 days (`feedback_retention_days` under `platforms.cockpit.extra` changes it). No audio is ever taken: the intake refuses audio bodies and audio fields with `415 audio_refused`. To look:

```sh
python3 plugin/feedback-report.py --since 2026-12-14          # grouped by arrangement; no transcripts
plugin/proof/feedback-no-audio.sh ~/.hermes/plugin-data/cockpit/feedback
```

How an agent turns the records into tracker tickets: [feedback-grouping.md](feedback-grouping.md). Phone proofs: `docs/proof/T-214/README.md`.


## Starting and ending calls (T-220)

**Ways in.** Every one ends in `CallService` with `ACTION_START` and the default bot (Otto), except a wake phrase, which names its bot. None starts a hand-off (ADR 0002): a call only opens, and the call engine starts hand-offs once it is open.

- **A wake phrase.** "Hey Otto", "Hey Rose" and so on, one per bot, and "Hey Radio", "Hey Cockpit", "Hey CPR" and "Hey Hermes" for Hermes. `app/models/kws/wake-phrases.json` lists them; `build_bundle.py` turns each into the spotter's tokens in the bundle's `keywords.json`, with the bot's id, so the phone has no phrase list of its own. A new bot is heard once it is added to that file and the bundle is rebuilt and pushed (below).
- **The side key, headset buttons and car buttons.** Radio is an `ACTION_ASSIST` and `ACTION_VOICE_COMMAND` activity (`StartCallActivity`). The assistant role accepts either that or a `VoiceInteractionService`, which also needs a session service and a recognition service of its own; the activity is the smaller of the two and is all the side key needs. Radio never asks for the role. The Feel page has a button that opens Android's "Default digital assistant app" screen (the role is not requestable with the role dialog), and reads the role back with `RoleManager`. Check it with `adb shell cmd role get-role-holders android.app.role.ASSISTANT`. Choosing Radio takes the side key away from Android's own assistant.
- **The quick-settings tile** ("Radio call"): add it from the tile editor. Tapping it opens `TileStartActivity` (not exported, a transparent window, so Radio counts as in front when the call's microphone service starts) and finishes; while a call is open the tile is lit and tapping it ends the call.
- **The lock-screen button.** One quiet notification, public on the lock screen, with "Start call". It is the wake service's own notification while that runs ("Listening for wake phrases" or "Ready"), and is posted plain otherwise (when Radio starts, and after a restart or an update). Pressing it starts a microphone service from a notification, which Android allows from the background. The action sets `setAuthenticationRequired(true)`, so on a locked phone Android shows the keyguard and starts nothing until Burooj has unlocked it (`StartEntryPointsTest` checks the flag). Android's own default is "the system decides", which is no promise, so the flag is explicit. Hide it by long-pressing it, or from the "Quick start" channel in Android's settings.

**When wake phrases are heard (Feel page, "Wake phrases").** By default only while a headset or the car is connected (a wired, USB, Bluetooth hands-free or LE Audio headset, which all have a microphone, a Bluetooth car kit that presents as one, or car mode; earbuds that only play music, wired headphones and hearing aids do not count). The test is by output type (`Headsets.kt`), so a watch or a speakerphone that takes calls counts as a headset today, because Android reports it as Bluetooth hands-free (`BLUETOOTH_SCO`): `shortcut:` that is by output type, not by what the device is; upgrade with `BluetoothClass` (needs `BLUETOOTH_CONNECT`) if the headset recipe shows it matters. "Always on" listens whenever Radio can; "Off" never does. **Locked phone (a decision, reversible):** with a headset or the car connected, and under "Always on", Radio listens while the phone is locked, and anyone near the microphone can say "Hey Otto" and start a call with the default bot (an ordinary Radio call; it can speak and hear, and it reads approvals and questions out but never answers one: those still need the phone, T-218). Starting a call by voice from a locked phone in the car is the point, so the default keeps it. The Feel page says so next to the switch (`FeelWakeTest` pins the text). **Notification required:** wake listening never holds the microphone without its notification (it is what says the microphone is open). `WakeService.refresh` feeds `ListeningPolicy` a `notificationShown` (`QuickStart.blockedReason` is null); with the "Quick start" channel or the app's notifications blocked in Android settings the policy closes the capture and the service stops, and the Feel page says why. The service hears Android's own block broadcasts (`ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED`, `ACTION_APP_BLOCK_STATE_CHANGED`) and looks again at once, so a block made while it runs (a long-press on the notification) releases the microphone then, not at the next event. **Swiping it away** (Android 14 and later lets an ongoing notification be dismissed): while wake listening is on and running it comes back at once (its delete intent, `QuickStartReceiver.ACTION_DISMISSED`); when the switch is Off, or the service has stopped, nothing is listening, the notification is only the lock-screen button, and the swipe stands. From the moment the service stops itself until Android destroys it, nothing reopens the microphone, whatever changes meanwhile; a start in that window (Off, then on again at once) is the running service again, listening with its notification and bringing it back after a swipe (T-293). When Android refuses the microphone, or a capture fails, the notification says "Paused: microphone unavailable" and the service tries again after 2 s, 10 s, 30 s, then every 2 minutes; a failure reported late by a capture already replaced changes nothing. To stop listening, use the Feel page or block the notification. The switch applies at once. `ListeningPolicy` (in `:call`) is the one place that decides, and `WakeListener` is the only code that opens the capture, so with no headset and the default setting the microphone is not captured at all: the policy says no and nothing creates an `AudioRecord`. `WakeListeningTest` checks both, and `MicCaptureSitesTest` fails if a third place in Radio starts creating an `AudioRecord`. While a call is open it has the microphone, and wake listening is shut. Android's microphone indicator shows whenever the capture is open; Radio does not hide it. No audio leaves the phone or is kept, and the log carries counts only (`RadioWake wake-hit n=3`, `wake-listening-stopped listenedS=… wakes=…`), never the phrase.

**The foreground service.** `WakeService` is a foreground service of type `microphone`. Android 14 and later refuses to start one from the background, so it starts when Radio is in front (the app opening, the Feel switch changing) and then stays up while the switch is not Off, with the microphone closed when no headset is connected. That is on purpose: only a running process hears a headset connect (an `AudioDeviceCallback` needs no extra permission), and a call started from the pocket by a wake phrase opens its microphone under this service's capability. The cost is one quiet notification all day (the lock-screen button above). After a restart the service is not running until Radio is opened once: Android does not allow a microphone service to start from the boot broadcast. Only the plain notification comes back.

**Battery (an estimate, not measured).** With no headset and the default setting: none beyond the idle service. Listening costs the open microphone, which keeps the CPU out of deep sleep, plus the keyword model (3.3 M parameters, streaming, 16 kHz). For a phone like the S23+ expect roughly one to three points of battery per hour of listening, so "Always on" is a real cost across a day and the headset default is cheap. Measure it with `adb shell dumpsys batterystats --reset`, an hour of listening with the screen off, then `adb shell dumpsys batterystats dev.burooj.cockpitradio`.

**Ending a call.** "Bye" ("goodbye", "ok bye Otto", "thanks, bye for now": a turn that is only a farewell; never sent to the bot), the End button or the tile, or ten minutes with nothing said to a bot. In a hands-free call, with a voice enrolled (T-216), a "bye" goes through the own-voice gate like any other turn, so a goodbye to someone in the room does not end the call. The trade-off: a bare "bye" the judge hears as meant for the room does not end the call either, and the call then ends by itself after ten minutes with nothing said to a bot. **With no voice enrolled (or in push-to-talk) a "bye" from anyone ends the call, as before.** The quiet is counted from the call's start, each turn sent and each reply's end, and never while a turn is waiting for its bot, a reply plays, or a phone call holds the call (the engine's `PhoneHold` event: a long phone call does not use up the ten minutes).

**Forgotten calls (T-293, decisions, provisional).**
- **What restarts the quiet:**
  - a turn sent and awaited;
  - a reply playing;
  - the press of Talk, and a push-to-talk turn being recognised;
  - in a hands-free call with no voice enrolled, the turn being said;
  - with a voice enrolled, any stretch the own-voice gate admits as Burooj's, even a line not for a bot (a "that felt off" mark, a line the judge keeps back).
- **What holds the end off without restarting it:** speech the gate hasn't judged yet, and a turn waiting for the judge.
- **What doesn't count at all:** talk in the room that the gate turns away.
- **Push-to-talk with Talk left on:** the front reports nothing between the press and the release, so the engine can't tell talk from a forgotten Talk. Talk on holds the end off for 30 minutes of live time after the press (`TALK_ON_CEILING_MS`), and then the call ends. A phone call's hold pauses that clock, as it pauses the quiet (#27 round 3). Words still in the front at that moment are lost. The alternative, not built: have the front report speech starts in push-to-talk, which also touches the "that felt off" marker rules.
- **A phone call that holds the call:** after two hours (`HOLD_CEILING_MS`) the call ends, with no warning.
- **Known, and left as they are:**
  - A hands-free call with no voice enrolled, in a room where people talk, never idles out: each stretch goes to the bot as a turn.
  - A reply whose playback never reports finished keeps the call open (as on main).
- **To reverse:** `CallEngine.idleEnd`, and the `lastActiveAt` lines marked T-293 in `CallEngine`.

The timer needs the engine's ticks, which the runtime sends every second.

**The in-app updater.** Its call hold reads `Calls.active`, true from the moment `CallService` accepts any start (wake phrase, side key, tile, button) until the call ends, so an install cannot replace the process while a call is still looking up its bot's voice.

**The wake phrases in the keyword bundle.** Rebuild, on a machine with `uv`, then push:

```sh
app/models/kws/build-bundle.sh /tmp/radio-kws      # downloads and checks the sherpa-onnx model, adds wake-phrases.json
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/proof/push-private-files.sh /tmp/radio-kws models_kws
# WakeService reads the bundle once, when it starts: start it again so it hears the new phrases (T-293).
flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock sh -c 'adb shell am force-stop dev.burooj.cockpitradio && adb shell am start -n dev.burooj.cockpitradio/.MainActivity'
```

Without that restart a running wake service keeps the bundle it started with until Radio's process ends. The build is reproducible (the model's SHA-256 is pinned in the script) and `check_bundle.py` runs on the result. A bundle built before T-220 has no wake phrases: wake listening then never opens the microphone (the log says `wake phrases off`), and the call's own spotter is unaffected. The spotter's threshold (`WakeSpotter`, 0.3) is provisional and untuned: only a headset hour of normal talk will say how often it wakes by mistake.

## Spoken approvals and questions (T-218)

When the call's own bot asks for an approval or asks a question, the call reads it out in that bot's voice and takes Burooj's next turn as the answer, if he began it after the reading finished; that turn never goes to the bot (`SpokenApprovals` in `:call`, the engine's hooks in `sendTurn`, `playback` and `whenQuiet`; `SpokenApprovalsTimelineTest`, `SpokenApprovalsUnitTest`).

- **What is said.** An approval is read from its command, never from Hermes Agent's prompt text (which names Hermes): "Otto wants to run rm -r /tmp/x, flagged as recursive delete. Yes or no?" (`SpokenApprovals.approvalWords`). A command longer than 120 characters, on several lines, or with any character outside ASCII letters, digits, spaces and `/ . _ - : = , @ + ' "` (a pipe, `;`, a redirect, `&`, `$`, a backtick, `*`, `~`, or a look-alike letter such as Cyrillic "х"…) isn't read out at all ("Otto needs your OK for something I can't read out. It's on the phone."): Burooj must hear all of what he approves, a symbol read aloud is noise, and a look-alike letter would name a path other than the one he heard. Provisional (T-218); the other way is to speak symbols as words. A question: "Otto asks: Which shift should I log today? Afternoon 12-5, Evening 5-9, or Full day?" After the card closes with the call's answer: "Approved.", "Denied." or "Got it: Evening 5-9." Everything is said as the bot that asked.
- **Only an answer to what he heard.** The answer must be speech that began after the reading played out whole (playback reported it started, then finished; the audio front reports a reading that failed, for want of the audio or a lost output, as stopped, never finished): push-to-talk from the press, hands-free from the turn's first stretch with words. A turn begun before the card was read out goes to the bot, as he meant it. One begun over the reading (Talk pressed into it, cutting it) is kept in the transcript, sent nowhere, and the card is read again. A reading that never played, was cut off, or was ducked under another app (a navigation prompt asking to play over it: the audio front stops a reading then, `Speak.cutIfDucked`, while a reply ducks and plays on) is read again once the call is quiet and 4 s have passed (`SpokenApprovals.REREAD_PAUSE_MS`), so it doesn't talk over what cut it; each of these counts as one of the two re-asks, so a car whose navigation keeps talking hears the card three times at most, then "I'll leave that one on the phone." (T-345). A turn he begins after a reading was cut by something else (a late reply, the output going) but before it is read again goes to the bot, unless it reads as an answer to the card (a clear yes or no, or a choice it names): that is kept in the transcript, sent nowhere, and the card is read again, since he never heard it whole (T-345; before, every such turn was sent nowhere). In a question's answer, two different options named by number ("option two or option three") name none, and the card is asked again (T-345). The call reads nothing over his turn or over another line: the cards' lines wait until nothing plays and he isn't mid-turn, one at a time, so "Approved." never cuts the next card's reading; the next card waits for the last answer's close (10 s at most).
- **A clear yes or no.** The answer goes to the judge (`JudgeQuestion.YesOrNo`). The plugin's chain doesn't answer that question, so the phone's rule decides (`YesOrNoRules`): a closed set of words only. A yes is made of yes, yeah, yep, yup, sure, ok, okay, approve, "do it", "go ahead", "go for it"; a no of no, nope, nah, don't, deny, cancel, stop, "do not", "not now"; either may add please, thanks or "thank you". Anything else is unclear: a dismissal ("fine, forget it", "go away"), a condition ("sure, after lunch"), a question whose "?" speech-to-text dropped ("are you sure", "you sure", "is that okay"), a filler before "okay" ("oh okay", "hmm okay": provisional, as often "I see" as "go ahead"), a name ("yes, go ahead Otto"), "okay google", both ("yeah no"), a hedge, "always". Unclear is asked again twice, then "I'll leave that one on the phone." A question whose choices are only Yes and No takes a clear yes or no by the same rule ("yes please read it again" is unclear). Any other question's answer is the one choice it names (`choiceIn`: its words, a word no other choice has, "the first one", or "option 2"), or his words for a question without choices. An answer that rules a choice out ("not the evening", "anything except work") names none and is asked again.
- **Once or deny, never more.** Voice sends `once` or `deny` (`CallRuntime.approvalChoice`); `session` and `always` change what the bot may do from then on, and stay a tap. A multi-select question stays on the phone.
- **Still the same card.** An answer is sent only while its card is still open and still the one asked: one answered on the phone, expired, or replaced while the judge decided is never answered. A refusal (Hermes Agent's gate, a closed card, no signal) is said: "That didn't go through. It's on the phone."
- **A call started on a locked phone answers nothing.** `CallService.phoneLocked` reads the keyguard and the screen as a start is accepted (shown, PIN needed, or a dark screen count as locked; so does unknown) and the engine gets it on `CallStarted.startedLocked`; such a call reads cards out ("…Approve it on the phone.") and its turns go to the bot as usual. The runtime refuses an approval from it too. **And at the answer:** the runtime sends a spoken answer only if the phone is unlocked with its screen on at that moment (`CallRuntime.mayAnswerByVoice`, the same `phoneLocked` check); otherwise nothing is sent, the call says "The phone is locked, so I didn't answer. It's on the phone.", and the card stays open. So a call started unlocked can't approve once the screen has gone dark, and a hands-free call in the car with the screen off answers no card by voice (T-309 story 28; provisional, the orchestrator's call: to reverse, drop the `lockedNow` check in `CardAnswers`, which `CardAnswersTest` covers). **Said up front (T-345):** the runtime checks the lock every second and tells the engine of a change (`CallEvent.PhoneLocked`), so a card read while the phone is locked or dark is read as "…Approve it on the phone." (a question: "…Answer it on the phone."), without "Yes or no?", rather than wasting his answer. A lock that comes in the second before the answer is still caught at the answer.
- **Spoken words are never gateway controls** (#39). The plugin hands a voice turn or voice message to Hermes Agent with `allow_gateway_control=False`, so a bare spoken "yes" or "always" can't approve through Hermes Agent's typed-reply route, and the next spoken line doesn't answer an open question by itself (a free-text question is answered through the card route, by a call that may). While one of the bot's cards is open, a spoken line goes in as plain text instead of a voice message: in `busy_input_mode: interrupt` the gateway interrupts a run for a voice message, and an interrupted approval wait returns deny; text it steers into the run or queues, and the card stays open. Typed text keeps the gateway's behaviour. **The cost:** any spoken line the call doesn't take as an answer (a card it won't read out, a locked call, speech over a reading) reaches the bot as ordinary words, never as the card's answer.
- **Deploy order.** The plugin goes live before an app with this reaches the phone (#39 is the plugin part).
- Only the call's own bot's cards are read; another bot's wait on the phone. A run waiting on a card, read out or only announced, isn't given up on as unanswered, for at most `CARD_WAIT_MS` (330 s: Hermes Agent's 300 s approval wait and half a minute for the close): a close event that never arrives can't keep the run, and the call, open for ever.
- **Held cards (for T-298).** `SpokenApprovals.hold(bot)` / `release` keep a bot's cards unread and unanswered while the judge may still withdraw the turn their run belongs to. Nothing calls it yet; T-298 does.

## Cues (T-219)

Cues are **off until switched on** (Feel page, "Spoken cues"). With them on, Hermes speaks short cues by ear: "Heard you.", "Working on it.", "Done.", "Switching to <bot>.", "Needs a yes or no.", "Switching to direct mode.", "No signal." They are pre-rendered, never spoken on demand.

- **Which event plays which cue.** The call engine decides (`CallAction.PlayCue`, tested in `CuesTimelineTest`): heard you when a turn is sent; working at the first tool a turn starts; done when that turn's reply is ready (only after a working); switching when the judge says Burooj addressed another bot; needs a yes or no on an approval request; switching to direct mode when live mode is lost; no signal when the network goes or a turn gets no answer.
- **Rendering.** `CueLibrary` renders them with on-phone Kokoro (the models the call already uses; no download, no paid service) into `files/cues/<cue>.<hash>.wav`. The hash covers engine, voice and text, so a changed voice renders again and removes the old file. "Switching to <bot>" is one clip per bot, from the bot list. Rendering happens when the app opens, when a call starts and when the voice or bot list changes, never when a cue is due; a cue not rendered yet is skipped.
- **Voice.** `RadioSettings.cueVoice` is the one place the cue voice is chosen. Empty is the engine's default voice, until T-212 picks Hermes's.
- **Switch, off by default.** `RadioSettings.cuesEnabled` is **off** on a fresh install: cues are opt-in, because they are experimental (the known limits below, and they may talk over Burooj on speaker). A phone that had the switch stored as on before this (the proof script leaves it on) gets it off once, at the first run of this version (`cues_default_off_1`); a switch-on after that sticks, and `cue-latency-proof.sh` puts back the value it found. The "Spoken cues" switch is on the Feel page (the bot list's Feel button), in `FeelScreen`'s `cues` slot; turning it on works from the call in progress (the runtime tells the engine), and the debug proof script sets it on itself. A test (`CuesSwitchTest`) holds that a fresh install plays no cue in a call. **What can sound in a real call today:** "heard you", "switching to", "no signal" (a turn nobody answered) and "needs a yes or no" (before an approval is read out, T-218). "Working" and "done" can't yet, because `RunEvents.kt` doesn't pass tool events to the engine; they play in the engine's tests and the debug script (T-249 wires them).
- **Playback.** `CuePlayer` plays from memory at the device's output rate on a low-latency track, through the call's audio path. Each cue logs `cue_played` (and `cue_presented`) to logcat tag `RadioCue` with `System.nanoTime` stamps.
- **Time a cue on the phone** (debug build only; the call service is exported only there, behind the shell's DUMP permission):

  ```sh
  adb shell am start-foreground-service -n dev.burooj.cockpitradio/.calling.CallService \
    -a dev.burooj.cockpitradio.action.DEBUG_CUE --es event heard_you   # needs an open call
  # events: heard_you working done switching needs_yes_or_no switched_to_direct no_signal
  # settings: -a ...DEBUG_SETTING --ez cues false --es cue_voice af_heart|default --es bots otto:Otto,rose:Rose
  ```

  The whole proof, under the phone lock, with media volume held at 0: `app/proof/cue-latency-proof.sh APK OUTDIR [RUNS]`, then `python3 app/proof/cue-latency-table.py OUTDIR/cue-latency-logcat.txt`.

Hands-free (T-213) keeps the microphone open while a cue sounds, so the recogniser may hear a cue. The player tells the engine what a cue says and when it sounds (`CallEvent.CueSounding`, which names its cue; the engine takes the earlier of when it asked for the cue and when the report is stamped). The engine takes a cue's own words out of a stretch of speech that began after the cue did (`CueEcho`): all of it when it is the cue's phrase (same number of words, each the word or a near mishearing starting with the same letter: "hurt you"), or else the cue's exact words at its start or end ("heard you wait" keeps "wait"). Everything else he says is his, however long it runs. A stretch that is only the cue's words, or that the recogniser wrote nothing for while it began inside a cue's window, does not clear a waiting "hold on" and does not move the pause (a turn model verdict on an echo's pause can't match his); only a stretch that carries his words does. A partial echo, though ("you" during "hold on"), carries a word that is not the cue's whole phrase, so it counts as his words, by design: it joins his turn and can clear the hold. A turn made only of short stretches (at most 4 words; the longest cue has 5, "Needs a yes or no.", which is matched whole on its own) that began while a cue sounded is **quiet**: sent without "heard you", its tools play no "working" or "done", and a refusal or timeout plays no "no signal" either. A quiet turn plays no cue at all, so a leak that comes back with every cue cannot chain through any cue (each loop would cost a backend turn). The price: a real request of four words or fewer that begins while a cue sounds gets no cues. Real requests of five words or more keep their "heard you". A command phrase ("send now", "hold on") heard while a cue sounds, or up to 0.6 s after, is ignored unless said in speech that began before the cue. A cue that never reports its end stops counting after 4 s.

Known limits (T-249, tune on phone logs): a partial echo ("you") reaches the bot once as a turn, and that quiet turn plays no cue, so it cannot loop (that turn's own cues can leak once more: a real turn has its cues, and each leaks once); "here you" or "hear you" said alone as a whole stretch, or "work on it" for "Working on it.", is taken for the cue; "I heard you" loses "heard you"; a one-word cue ("Done.") is taken out only when it is exactly the stretch. Also (Haiku, T-249): real phrases with the cue's word count and near-matching words starting with the same letters are dropped whole if they start during that cue ("sending to Rose" during "Switching to Rose.", "no sign", "switch to direct mode"); "done the depot is ready" sends a stray "done" during "Done."; a real "no" during "Needs a yes or no." gets no "heard you" (a turn made only of speech heard in a cue's window is quiet); an echo that starts after his transcript and the spotter's hit for "hold on" arrives more than 0.6 s after the cue ended (Opus S2e) still splits his turn, because the hit is no longer inside the cue's window.

An interruption (a phone call, another app's audio) holds the cues, so none plays over someone else's audio, and a cue the worker had already taken doesn't play either. **Choice (Opus 3 on a0b8a54):** the cues come back when a phone call ends (the audio mode returns to normal) or when Burooj opens the gate again. After another app takes the audio they stay held until he opens the gate, because Radio drops its focus request when its reply stops, so there is no signal for "focus regained". Not yet proven on the phone: whether the echo canceller already keeps a cue out of the microphone, and the mode/gate wiring in `VoiceFront` (native audio, no unit test). Known follow-up: a cue's words can leak into a push-to-talk turn (T-249).


## Live mode (T-225)

In live mode a fast speech-to-speech model, the live voice, chats with Burooj. The live voice is Radio, the app: not a bot and not a Hermes Agent profile. Burooj's speech is still recognised on the phone and passes the same gate as in direct mode (the own-voice check, then the judge's "to whom"); only an admitted turn reaches the live voice, and it goes as text. His voice never leaves the phone. The live voice answers aloud, from what the bots' read-only summaries tell it, and each exchange is kept in Radio's own conversation in the plugin's log (ADR 0004), never in a bot's history or Hermes Agent session. Nothing read back yet: no route serves Radio's conversation until a client needs it.

**The bot isn't reachable from a live call yet.** Nothing said in live mode reaches the bot: hand-offs are T-226's, started by the call engine (ADR 0002), and the live voice never starts one. Until then the live voice is told to say plainly that nothing was done and that Burooj can ask the bot in direct mode, and the Feel page says the same.

**Off on both sides by default.** The plugin has no live voice until it has a key, and the Feel page's **Mode** switch is **Direct** until Burooj picks Auto or Live. Direct never asks for a credential (`LiveStart`, tested). Auto is live whenever the backend can mint a credential within 4 s and direct otherwise; Live says so, with the "switching to direct mode" cue, when it can't be. Ending a call while it waits for its credential ends it at once. A call that loses live mode mid-way (credit, quota, key, network, or the live voice not starting a reply within 8 s of being free to) carries on in direct mode, between turns, never mid-sentence, and every turn the live voice didn't answer in words goes to the bot instead. With a key present but the credit spent, Auto starts live, loses it on the first turn and plays the "switching to direct mode" cue on every call: remove the key when the credit is gone.

**The key never reaches the phone.** The plugin reads the provider key from `COCKPIT_LIVE_OPENAI_KEY` in the gateway's environment, or from Bitwarden by `key_secret_id` (the id lives in `~/.hermes/config.yaml` on bjslab, never in this repository). It is deliberately not `OPENAI_API_KEY`, which other tools on bjslab use, so the wrong key isn't picked up by accident. For each call the plugin mints a short-lived client credential (`POST /cockpit/v0/live/credential`, `docs/contract/v0.md`), good for opening sessions for 60 s, at most 4 a minute for each device, and the phone opens the provider's WebSocket with that alone. A session already open goes on after the credential lapses. The mint limit bounds credentials, not sessions: each credential can open any number of sessions in its minute. **The real cap on spending is the account behind the key** (next paragraph).

**What leaves bjslab.** Each Auto or Live call start sends the bots' memory summaries to OpenAI inside the credential request, before a word is said, even if the call stays silent: the call's bot's `MEMORY.md` and `USER.md` ("About Burooj"), up to 4,000 characters each bot, and those of `context_bots`. Then each admitted turn goes as text, and the live voice's replies come back. The provider shows the session, instructions and summaries included, to the phone, which keeps none of it.

**Before going live: an organization that holds only the $10 (Burooj).** OpenAI's prepaid credit belongs to the organization: every project in it draws on the same balance, and a separate key or variable doesn't separate the money. Before buying the credit:

1. **Recommended: a separate OpenAI organization** for live mode, with nothing else in it. Put only the approved $10 of prepaid credit on it, and make the live key there. **OpenAI's purchase dialog suggests $10 and has Use auto-reload (OpenAI's auto recharge) on by default: switch it off in that dialog before confirming**, then check that it is off on the billing page. This is the setup where the $10 comes closest to a fixed ceiling. It is not exact: the balance can go a little below zero before the provider stops answering, and that overrun is taken from the next purchase.
2. *Second best:* a project for live mode in an existing organization, with a **$10 hard spend limit** turned on. Project limits are monthly: they reset each month, so the project can spend $10 again every month, and it shares the organization's balance with every other project.
3. Either way, store the live key in Bitwarden as the secret `key_secret_id` names.

With the separate organization, live mode can't spend other tools' credit, they can't spend its $10, and a stolen device key can spend about that $10 (plus the small overrun above), and no more while auto recharge stays off.

```yaml
platforms:
  cockpit:
    extra:
      live:
        persona_name: Radio         # what the live voice calls itself; the default
        context_bots: []            # whose summaries it gets besides the call's bot's: bot ids, or all; none by default
        model: gpt-realtime-2.1     # the default
        voice: marin                # the default
        ttl_seconds: 60             # how long a minted credential can open sessions, 60-3600
        key_secret_id: <Bitwarden secret id>   # or COCKPIT_LIVE_OPENAI_KEY in the gateway's environment
```

Restart the gateway after changing it (plugin lock, restart log, as above). A bad value keeps its default and is logged as a problem with `live`.

- **Spending.** Minting a credential costs nothing; a session's replies bill the key's project. The only approved spend is the $10 of prepaid OpenAI credit for live mode, with no top-up. With the credit gone, the provider refuses, and calls go direct.
- **Talking over the live voice.** Speech that starts while the live voice is talking is dropped, as it is during a direct reply, with or without a voice print: it can't be told from the live voice coming back through the speaker. With a voice print enrolled, such speech used to become a turn. Cutting the live voice off by talking over it is barge-in (T-217).
- **Known gaps (follow-ups).** After the call moves to another bot, the live voice still knows only the first bot's summary (T-226 passes the new one). The live voice takes no audio focus: it can talk into a phone call or over navigation prompts, and over a card read out in a bot's voice (T-339). Radio's conversation can miss an exchange after a network failure; it is best-effort.
- **Provider (provisional).** The OpenAI Realtime API (`gpt-realtime-2.1`), because it mints short-lived client credentials (`/v1/realtime/client_secrets`) and GPT-Live, as documented on 2026-12-15, does not: its phone path is a server-side WebRTC exchange. To change it, add a provider beside `OpenAIRealtime` in `plugin/cockpit/live.py` and a matching session in the app (`calling/LiveSession.kt`, `LiveProtocol.kt`).
- **Logs.** The plugin logs a mint's outcome and time, the app the turn's length in characters and the refusal's reason: never what was said, a summary, or the credential.
- **Phone proofs:** `docs/proof/T-225/README.md`. Most need the $10 of credit; the recipe marks the ones that don't.
