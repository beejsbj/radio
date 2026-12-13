# T-210 phone proofs: not run, phone locked, needs Burooj

Both device proofs need the screen and airplane mode, and the phone was locked behind its secure lock screen on the night of 2026-12-13 (`isKeyguardShowing=true`). Nothing was toggled on the phone. This is the morning recipe. **Run it with the phone unlocked and Radio open** (next section).

## Run both proofs with the phone unlocked and Radio open

The phone cannot reach the plugin (`<bjslab tailnet address>:8643`) while it is idle and locked: it dozes off the tailnet, even though the plugin answers from bjslab. On the night of 2026-12-13 that looked exactly like an app that could not sync. So for both proofs keep the screen on and unlocked, keep Radio in the foreground, and, before starting, check from the phone's browser or from bjslab (`adb shell`, with media volume at 0 first) that `http://<bjslab tailnet address>:8643/cockpit/v0` answers. If it does not, nothing below proves anything about Radio; wake the phone and the tailnet first. This is also a reminder for T-221: nothing on the tailnet can be assumed reachable while the phone dozes.

## Before either proof

1. The live plugin must be T-210's. Once the PR is merged, the merge subagent deploys `main`. To try it earlier, install this branch's `plugin/` under the plugin lock (`docs/dev.md`, "Installing the plugin on bjslab"; log the restart in `gateway-restarts.log`; restore the previous commit afterwards).
2. Build and install the app from this branch, with the phone unlocked or not (installing needs no screen):
   `cd app && cockpit resources run --profile local-small -- ./gradlew --no-daemon --max-workers=1 assembleDebug`, then, under the phone lock, `app/install-on-phone.sh app/app/build/outputs/apk/debug/app-debug.apk`. No key file is needed: `adb install -r` keeps the app's private files, so the stored device key stays.
3. Unlock the phone and open Radio, then Otto, **once with signal**, and wait until the status line under "Otto" disappears. That is the first sync: the newest page of history is now stored on the phone. (A bot that has said nothing since the plugin restarted shows no status line either: the stream reports itself open as soon as it connects.)

## Proof 1: Otto opens from the phone's copy in airplane mode (screenshot)

1. Close Radio completely (recents, swipe it away).
2. Turn airplane mode **on** with the quick-settings tile. (If wireless ADB is how bjslab reaches the phone, airplane mode also cuts ADB; so take the screenshot with the phone's own buttons, or use the ADB-friendly variant below.)
3. Open Radio. The bot list shows the bots; tap Otto.
4. Expected: Otto's earlier messages are on screen at once, with "offline: showing what's on this phone" under the name. Nothing spins first.
5. Screenshot to `docs/proof/T-210/otto-offline.png`.

## Proof 2: an offline send is delivered once

1. Airplane mode on, Radio open on Otto, as above.
2. Type `offline test 1` and send. Expected: the bubble appears at once under the older messages with "waiting for signal…".
3. Airplane mode **off**. Within about 30 seconds the note disappears (the app also reacts to the network coming back at once).
4. Check what the plugin has, on bjslab (the key file path is where `plugin/issue-key.sh` put it; never print the key):
   ```sh
   key=$(cat /path/to/radio key file)
   curl -s -H "Authorization: Bearer $key" \
     "http://<bjslab tailnet address>:8643/cockpit/v0/bots/otto/history?limit=10" \
     | python3 -c 'import json,sys; m=json.load(sys.stdin)["messages"]; print([x["text"] for x in m if "offline test 1" in x["text"]])'
   ```
   Expected: `['offline test 1']`, one entry. Save the output to `docs/proof/T-210/offline-send-history.txt`. Otto will reply to it; that is fine.

## An ADB-friendly variant (untested on this phone)

Airplane mode drops wireless ADB. The phone is on Android 17 and `cmd connectivity` offers `set-package-networking-enabled`, which blocks one app's network and leaves ADB alone:

```sh
S=adb-<adb serial>-bsPtaA._adb-tls-connect._tcp
adb -s $S shell cmd connectivity set-chain3-enabled true
adb -s $S shell cmd connectivity set-package-networking-enabled false dev.burooj.cockpitradio   # "no signal" for Radio only
# ... screenshot / send as above ...
adb -s $S shell cmd connectivity set-package-networking-enabled true dev.burooj.cockpitradio    # signal back
adb -s $S shell cmd connectivity set-chain3-enabled false                                         # undo
```

Under `flock -w 1800 /home/admin/.cache/cockpit-radio/phone.lock`, with media volume at 0 first, and log both toggles in `/home/admin/.cache/cockpit-radio/phone-settings.log`. This is a faithful "no signal" for Radio, not the literal airplane-mode toggle the ticket names, so the ticket's own wording is only met by the first recipe.
