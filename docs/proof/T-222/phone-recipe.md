# T-222 phone proofs: not run, phone in use by Burooj

Two proofs need the S23+'s screen: the device screenshot of the conversation screen, and a real tap on an approval card. Neither was run. From about 14:03 UTC on 2026-12-13 the phone was unlocked and in use by Burooj (`isKeyguardShowing=false`, `mWakefulness=Awake` at 13:58 UTC), so no APK from this branch was installed and nothing was put on its screen. The tap's code path is proven in tests instead (README, criterion 3). Proof 2 also needs Radio's bots to have a terminal toolset (`platform_toolsets.cockpit`), which they don't yet (`e2e-approval-blocked.txt`).

Keep the phone unlocked with Radio in front for both proofs. A dozing phone drops off the tailnet and cannot reach the plugin (see `docs/proof/T-210/phone-recipe.md`).

## Before either proof

1. **The live plugin must be T-222's.** That happens when the PR merges and `main` is deployed. To try it earlier, install this branch's plugin under the plugin lock and restore `main` afterwards (`docs/dev.md`, "Installing the plugin on bjslab"). `main`'s `install.sh` does not unset the display override that this branch's `install.sh` sets, so run `hermes config unset display.platforms.cockpit` when you restore.
2. **Build and install the app from this branch** (installing needs no screen):
   ```sh
   cockpit resources run --profile local-small -- app/build.sh :app:assembleDebug
   flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock app/install-on-phone.sh app/app/build/outputs/apk/debug/app-debug.apk
   ```

## Proof 1: device screenshot (compare with the mockup and the Robolectric PNGs)

1. Unlock the phone, open Radio, then Otto. Send: `reply with a level-2 heading, a short kotlin code block and a 3-row table`.
2. When the reply has finished, take the screenshot from bjslab:
   ```sh
   flock -w 600 /home/admin/.cache/cockpit-radio/phone.lock sh -c \
     'adb -s adb-<adb serial>-bsPtaA._adb-tls-connect._tcp exec-out screencap -p' > docs/proof/T-222/device-conversation.png
   ```
3. Switch the system to dark mode and repeat, saving to `device-conversation-dark.png`. Compare both with `conversation-light.png` and `conversation-dark.png` and with the mockup.

## Proof 2: a real tap on an approval card

1. In Radio, on Otto, send: `Use your terminal tool to run exactly this one command, as written: mkdir -p /tmp/cockpit-t222 && rm -r /tmp/cockpit-t222 — then reply with just the word done.`
2. Expected: an "Approval · Otto" card with the command in a code block and four buttons: Allow Once, Allow Session, Always Allow, Deny.
3. Tap **Allow Once**. Expected: the card reads "Answered: Allow Once", a working line shows Otto running the command, and Otto replies "done".
4. On bjslab, the plugin's log shows the answer: `journalctl --user -u hermes-gateway --since "-5 min" | grep -i approval`.
