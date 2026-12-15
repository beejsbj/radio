# T-218: spoken approvals and questions, device recipe

Status: **not run. It needs Burooj's yes.** It takes at least three real, paid bot turns that stop for an approval or call a tool: one each for A, B and C (four with the optional D), plus a turn for each "done" reply. Nothing here is committed from the run except counts and outcomes (T-274): no transcript, no recording, no screenshot of a real chat.

## Before you start
1. **Deploy the plugin first, then the app.** The plugin part is #39 (merged): `plugin/install.sh`, then `plugin/restart-gateway.sh`. The orchestrator arranges this. An app with this change must not reach the phone before that plugin is live: without it, a spoken "yes" still reaches Hermes Agent as a gateway control. The app's own answers go through the card routes, which T-222 already deployed.
2. **Install the app** from this branch on the S23+ (`app/install-on-phone.sh`).
3. Settings:
   - Feel page, Wake phrases: "With a headset or the car".
   - Feel page, **Hands-free: off for A**, because A's step 5 presses Talk over the reading. Hands-free is the default, and in a hands-free call speech over a reading is dropped as the phone's own echo: nothing is answered, and the card isn't read again. Turn Hands-free back **on for B**, so the hands-free path is seen too. C and D work either way.
   - Cues: either setting. With cues on, "Needs a yes or no." plays before the approval is read.

## A. A spoken yes approves once (unlocked start)
1. Check that Hands-free is off on the Feel page. Unlock the phone, and keep the screen on until the end of A (the call answers only while the phone is unlocked with its screen on). Tap **Call Otto** on the home screen. The call starts unlocked.
2. On bjslab, make the directory first: `mkdir -p /tmp/cockpit-t218`. The command Otto runs must be one the call reads out: no `&&`, `;`, `|`, `>` or `$`. A command with any of those, or any letter outside plain ASCII, stays on the phone ("Otto needs your OK for something I can't read out. It's on the phone.").
3. Say: "Use your terminal tool to run exactly this: rm -r /tmp/cockpit-t218, then say done."
   - `rm -r` is one of Hermes Agent's dangerous patterns, so the run stops for approval.
4. **Expect** to hear, in Otto's voice: "Otto wants to run rm -r /tmp/cockpit-t218, flagged as recursive delete. Yes or no?"
5. Press Talk while it is still being read, and say "yes". **Expect** the reading to stop, then be read again from the start. That "yes" approves nothing, because it was said over the question.
6. After the reading has finished, say "um". **Expect:** "Sorry, was that a yes or a no? …"
7. After that has finished, say "yes". **Expect:** "Approved.", then Otto's "done".
8. Check on bjslab: `test ! -e /tmp/cockpit-t218 && echo removed`.
9. Check the app's log for one answer and no transcript text: `adb logcat -d -s RadioCall | grep -c "answered otto's card by voice"` should print `1`.

## B. The ticket's tududi case
- Turn Hands-free on. Ask Otto, in a call started as in A, to add "buy cat food" to tududi. Stay quiet until the question has been read to the end, then say "yes".
- Check from bjslab that the item exists: the `tududi` skill, or tududi's MCP search for "buy cat food".
- **Only if Otto's tududi tool asks for approval.** Hermes Agent asks for dangerous terminal commands. A tududi tool call through MCP may run without asking, and changing that is a change to a bot's approvals setting, which this ticket must not make. If Otto adds the item without asking, record "no approval asked" and rely on A.

## C. A call started on a locked phone answers nothing
1. On bjslab: `mkdir -p /tmp/cockpit-t218-locked`. Lock the phone and let the screen go dark (a dark screen counts as locked too). Connect a headset. Say "Hey Otto". The call starts locked.
2. Ask for the same command as in A, using `/tmp/cockpit-t218-locked`.
3. **Expect:** "…flagged as recursive delete. Approve it on the phone."
4. Say "yes".
5. **Expect** the directory to still exist, since the approval is still waiting: on bjslab, `test -d /tmp/cockpit-t218-locked && echo still-there`. The "yes" went to Otto as words. The plugin hands spoken words to Hermes Agent as literal text, and while the card is open it sends them as plain text, not as a voice message. So the busy gateway steers them into the run and does not interrupt it. **Expect** the card to still be open in the app, not closed as denied. If it closed as denied, the gateway interrupted the run (#39's assumption about `busy_input_mode: interrupt` is wrong): record that.
6. Clean up: tap **Deny** on the card in the app. If you tap Approve instead, the command removes the directory.

## D (optional, one more paid turn). The phone locks before the answer
1. Start a call unlocked, as in A. On bjslab: `mkdir -p /tmp/cockpit-t218-dark`. Ask for the same command as in A, using `/tmp/cockpit-t218-dark`.
2. While the question is read, press the side key so the screen goes dark. After it has finished, say "yes".
3. **Expect:** "The phone is locked, so I didn't answer. It's on the phone." The directory is still there: `test -d /tmp/cockpit-t218-dark && echo still-there`. The card is still open in the app.
4. Clean up: unlock, and tap **Deny** on the card.

## What to record here
Record only:
- A: passed or failed, the number of re-asks, and whether the directory was removed.
- B: passed, failed, or "no approval asked".
- A: also whether the "yes" said over the reading was ignored and the card read again.
- C: passed or failed, whether the directory was still there after the spoken "yes", and whether the card stayed open.
- D, if run: passed or failed, and whether the directory was still there.

Not covered on the device: a reading that fails to play (another app holding the audio, a Bluetooth drop). The timeline tests and `VoiceFrontSpeakTest` cover it; forcing it on the phone needs a second app to take the audio at the right moment.
