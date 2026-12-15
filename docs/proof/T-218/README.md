# T-218: spoken approvals and questions, device recipe

Status: **not run. It needs Burooj's yes**, because it takes one real bot turn that stops for an approval. Nothing here is committed from the run except counts and outcomes (T-274): no transcript, no recording, no screenshot of a real chat.

## Before you start
1. **Deploy the plugin** from this branch: `plugin/install.sh`, then `plugin/restart-gateway.sh`. The orchestrator arranges this. Without it, a spoken "yes" still reaches Hermes Agent as a gateway control. The app's own answers go through the card routes, which T-222 already deployed.
2. **Install the app** from this branch on the S23+ (`app/install-on-phone.sh`).
3. Settings:
   - Feel page, Wake phrases: "With a headset or the car".
   - Cues: either setting. With cues on, "Needs a yes or no." plays before the approval is read.

## A. A spoken yes approves once (unlocked start)
1. Unlock the phone. Tap **Call Otto** on the home screen. The call starts unlocked.
2. Say: "Use your terminal tool to run exactly this: mkdir -p /tmp/cockpit-t218 && rm -r /tmp/cockpit-t218, then say done."
   - `rm -r` is one of Hermes Agent's dangerous patterns, so the run stops for approval.
   - This is the same harmless command as T-222's `plugin/proof/approve-run.sh`.
3. **Expect** to hear, in Otto's voice: "Otto wants to run mkdir -p /tmp/cockpit-t218 && rm -r /tmp/cockpit-t218, flagged as recursive delete. Yes or no?"
4. Say "um". **Expect:** "Sorry, was that a yes or a no? …"
5. Say "yes". **Expect:** "Approved.", then Otto's "done".
6. Check on bjslab: `test ! -e /tmp/cockpit-t218 && echo removed`.
7. Check the app's log for one answer and no transcript text: `adb logcat -d -s RadioCall | grep -c "answered otto's card by voice"` should print `1`.

## B. The ticket's tududi case
- Ask Otto, in a call started as in A, to add "buy cat food" to tududi, and say "yes" when he asks.
- Check from bjslab that the item exists: the `tududi` skill, or tududi's MCP search for "buy cat food".
- **Only if Otto's tududi tool asks for approval.** Hermes Agent asks for dangerous terminal commands. A tududi tool call through MCP may run without asking, and changing that is a change to a bot's approvals setting, which this ticket must not make. If Otto adds the item without asking, record "no approval asked" and rely on A.

## C. A call started on a locked phone answers nothing
1. Lock the phone. Connect a headset. Say "Hey Otto". The call starts locked.
2. Ask for the same command as in A, using `/tmp/cockpit-t218-locked`.
3. **Expect:** "…flagged as recursive delete. Approve it on the phone."
4. Say "yes".
5. **Expect** the directory to still exist, since the approval is still waiting: on bjslab, `test -d /tmp/cockpit-t218-locked && echo still-there`. The "yes" went to Otto as words, and the plugin hands spoken words to Hermes Agent as literal text.
6. Clean up: tap **Deny** on the card in the app. If you tap Approve instead, the command removes the directory.

## What to record here
Record only:
- A: passed or failed, the number of re-asks, and whether the directory was removed.
- B: passed, failed, or "no approval asked".
- C: passed or failed, and whether the directory was still there after the spoken "yes".
