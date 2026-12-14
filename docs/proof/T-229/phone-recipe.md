# T-229 phone proofs: not run: no ADB (phone off Wi-Fi)

Both need the S23+, which was off Wi-Fi on the night of 2026-12-13, so ADB could not reach it and nothing was installed or toggled on it. This is the recipe for later.

Before either: **keep the phone unlocked with Radio in the foreground, and check that `http://<bjslab tailnet address>:8643/cockpit/v0` answers from the phone** (see `docs/proof/T-210/phone-recipe.md`: an idle phone dozes off the tailnet, which looks exactly like an app that cannot sync). Hold the phone lock (`flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock`), set media volume to 0 first, and note every setting you touch in `/home/admin/.cache/cockpit-radio/phone-settings.log`.

Install this branch's build the usual way (`docs/dev.md`, "Installing the app on the phone"; leave out the key file so the stored device key stays). The live plugin should be the one with `log_id` (T-229 merged and deployed): without it the app still works, it just cannot tell a recreated history file.

Radio logs one line per history page under the tag `CockpitRadioSync` (positions and counts only, never message text): `adb logcat -s CockpitRadioSync`.

## What a long conversation needs

Both proofs need more history than the three pages (50 each) one connection would fetch in a moment. Check how long each bot's conversation is on bjslab (counts only):

```sh
plugin/proof/history-count.sh otto      # pages of 100 until next_before is null; prints the number of messages
```

- **Preferred:** use a bot whose conversation is already over about 160 messages. The plugin's log only began with T-210, so this may not exist yet; if it does not, wait a few days of normal use.
- **Otherwise:** seed one. The ordinary way costs model calls on a live bot (every message Radio sends starts a turn), which is spending Burooj has not approved beyond the $10 live-mode credit, so **do not** loop `DebugQueueReceiver` at Otto. Ask first.

## Proof 1: scroll back through a long conversation

1. Open Radio on the bot with the long conversation, with signal. Wait for the status line under the name to clear.
2. Drag down until the first message on screen is the oldest one loaded, and keep the finger moving past it. Note the text of the message at the top of the screen before you hit the top.
3. Expected: a pill "Loading earlier messages…" shows for a moment, older messages appear **above**, and the message you noted has not moved on screen. Repeat. The list never jumps to the bottom while older messages load.
4. Keep going to the very start of the conversation. Expected: after the oldest message nothing more loads and the pill does not come back.
5. Screen-record or screenshot to `docs/proof/T-229/scroll-back.mp4` (or `.png` before and after).
6. `adb logcat -d -s CockpitRadioSync` should show the older pages being fetched, one request each, never two for the same cursor.

## Proof 2: airplane mode in the middle of a catch-up

Needs the phone to be behind by more than two pages (over about 100 new messages since Radio last synced that bot).

1. Open the bot once with signal, so the phone is synced; close Radio completely.
2. Let more than 100 new messages arrive for that bot. On bjslab, `plugin/proof/ask-bot.sh` is one way, but each call starts a live turn: prefer a bot that is chatty by itself, or a day of ordinary use (see above).
3. Start `adb logcat -s CockpitRadioSync` (wireless ADB drops with airplane mode, so use the ADB-friendly variant of `docs/proof/T-210/phone-recipe.md` that cuts only Radio's network: `cmd connectivity set-package-networking-enabled false dev.burooj.cockpitradio`).
4. Open the bot. As soon as the log shows the first newer page, cut Radio's network. Expected: the log shows the walk stopping with a gap (`gap floor=… cursor=…`), and the newest messages are on screen.
5. Restore the network. Expected: the next catch-up's first line is a single request for the newest page, then the log carries on from the saved cursor (`resuming gap`), and **does not start again from the newest page**. The pages fetched in total equal the pages of one whole walk, plus one.
6. Scroll up through the filled range: no hole, no duplicates.
7. Undo: `set-package-networking-enabled true dev.burooj.cockpitradio` and, if it was set, `set-chain3-enabled false`.
8. Save the log to `docs/proof/T-229/catch-up-resume.log`.
