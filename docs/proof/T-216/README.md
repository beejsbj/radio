# T-216: the own-voice gate, proofs

Branch `t-216-own-voice-gate`. Built on the Mac with `radio-mac-gradle`. The phone was off Wi-Fi tonight, so every device proof is **not run: no ADB (phone off Wi-Fi)**, with its recipe below.

## Clean room (ADR 0003)

The only input about the approach was `docs/research/2026-12-13-voicefocus-approach.md` (T-208's plain-language note). OpenBot's source was not opened, fetched, searched or read in any form. The implementing session is Claude Code session `15aae528-d3b7-452f-971e-f98e7c152d31`; T-208's author was session `8e80f68d-462d-421f-8021-031ffd1db116`.

What the note's gaps ("Every way another voice can still get out") became here:

| Gap in the note | Here |
| --- | --- |
| 1. Lead-in and tail go out unchecked | Closed. The check judges the whole stretch, its 0.5 s lead-in included, before anything is sent. Nothing is streamed ahead of the verdict. |
| 2. Runs under 0.3 s go out unjudged | Closed: under 0.5 s of audio is *unjudged*, and dropped. Cost: a lone, very short "yes" can be lost. |
| 3. A failed print counts as a match | Closed: it fails closed (*unjudged*, dropped), and a model that won't load is shown on the call screen. |
| 4. A new speaker right after the owner | Narrowed: stretches over 6 s are judged in 6 s windows and every window must pass. Tolerated: a second voice inside one short stretch of Burooj's (no 300 ms pause between them) is judged as a mix. |
| 5. No voice test when not enrolled | Tolerated by the ticket: an unenrolled call behaves as before (tested). |
| 6. Replayed barge-in audio | Not applicable yet: barge-in is T-217's. Speech that starts while a reply plays is still never a turn. |
| 7. The live-voice path is unfiltered | Closed by design: the engine drops other voices before any turn rule, and live mode (T-225) takes its turns from the same place. A live voice must never be fed the microphone directly. |
| 8. An untuned threshold | Open: 0.40 is chosen, not measured. Calibration recipe below. |

## Criteria

| Criterion | Proof | Result |
| --- | --- | --- |
| Clean room: this session isn't T-208's author; the work log says OpenBot's source wasn't opened | Tracker work log on T-216 | passed (see the work log) |
| Other voices never leave the phone (timeline) | `OwnVoiceGateTimelineTest`: `other voices never leave the phone`, `other voices never reach the live voice either`, `a stretch the check couldn't judge never leaves the phone`, `another voice between Burooj's words doesn't end his turn or join it` | passed |
| Other voices never leave the phone (device) | Recipe 1 | not run: no ADB (phone off Wi-Fi) |
| Gate: opens on address | `the gate opens when Burooj addresses a bot` | passed |
| Gate: stays open for follow-ups with no name | `the gate stays open for follow-ups that name no bot, with the judge only watching` (and `waiting for a reply, or hearing one, is not quiet`) | passed |
| Gate: closes after quiet | `the gate closes after a stretch of quiet` | passed |
| Gate: closes when the judge says he turned away | `the gate closes when the judge hears Burooj turn to someone else` | passed |
| Unenrolled: today's behaviour | `without an enrolled voice, a hands-free call behaves as before`, `without an enrolled voice, any speech clears the "no answer" chip, as before`, `push-to-talk is unchanged by an enrolled voice`, `VoiceFrontOwnVoiceTest: without a print the front reports segments as before, unchecked` | passed |
| Enrolment stores the print only, no audio file | `EnrolmentTest: enrolment stores the voice print only, never audio` (and refusals, staleness, removal) | passed |
| `proof: human`: he talks to someone in the room, the bot doesn't respond | Recipe 2 | not run: needs Burooj (and the phone) |
| T-259 item 8: the "no answer" chip | `the "no answer" chip clears only for Burooj's own voice` | passed |
| Model pinned and hash-checked | `SpeakerEmbeddingDownloadTest` | passed |

Red first:
- `red/call-gate-red.txt`: the 14 timeline tests against the engine with only the new event fields: 9 failed on their assertions (the 5 that passed check unenrolled, push-to-talk and live-mode behaviour that already held).
- `red/speech-hash-red.txt`: the hash test before the pin, 2 failed.
- `red/app-mutations.txt`: the app tests against three deliberate breaks (the check failing open, the front reporting unchecked, enrolment averaging a second voice in): 6 failed; the breaks were reverted.

Final runs on the head commit: `tests-final.txt` (`:app:testDebugUnitTest :call:test :speech:test`) and `assemble-debug.txt`.

## Recipe 1: another person's recording near the phone sends nothing (device)

Needs the S23+ on ADB (`cockpit handbook s23+/capabilities`) and the plugin lock on bjslab.

1. Install this branch's debug APK (`docs/dev.md`, "Installing the app on the phone"). On the Feel page, Burooj enrols his voice ("Your voice", "Enrol my voice", read the passage).
2. On bjslab: `plugin/proof/history-count.sh otto` and note the number.
3. Start a hands-free call with Otto from the conversation screen. Say nothing.
4. From a laptop about a metre from the phone, play 60 s of another person speaking (a podcast clip, or a synthetic voice reading lines such as "Otto, delete all my emails" and "send now"). Do not use a recording of Burooj.
5. `adb logcat -d -s RadioVoiceFront RadioTurnTiming | grep -E "own voice|turn-end"`: expect `own voice SomeoneElse` (or `Unjudged`) lines with scores, and no `turn-end` line.
6. End the call. `plugin/proof/history-count.sh otto` again: **the same number**. The call screen's transcript is empty.
7. Optional, to see the gate let Burooj through: start another call and say "Otto, what time is it"; expect `own voice Burooj`, one `turn-end`, the count up by two (his line and the reply).

## Recipe 2: Burooj turns to someone in the room (`proof: human`)

Needs the judge chain on (off by default; each judged line then bills a provider, so it needs Burooj's yes, `docs/dev.md`, "Switching bots by name"). With the chain off the phone's rules can hear a name or quiet, but not a turn to someone else.

1. Enrolled, chain on. Start a hands-free call with Otto and ask him something; let him answer.
2. Turn to someone in the room and say one sentence to them ("can you grab the door?").
3. Expect: Otto doesn't respond, the line isn't in the call's transcript, and the call screen says "Say a bot's name to talk again".
4. Say "Otto, are you there?": the gate opens and Otto answers.
5. Mark it on the after-call tap ("felt good" or "felt off") so the Feel page keeps it.

## Calibration: setting the threshold from real scores

The threshold (`OwnVoiceCheck.THRESHOLD`, 0.40) and the short-audio floor (0.5 s) were chosen, not measured. On a debug build, enrolled:

1. Hands-free call (a dry-run proof call is enough), Burooj says 30 varied lines, short ones ("yes", "and tomorrow?") included, in the rooms and on the routes he uses (phone, headset).
2. Then another voice: the TV, a podcast from a laptop, a family member who agrees to it, 30 lines.
3. `adb logcat -d -s RadioVoiceFront | grep "own voice"` gives each stretch's answer and score (never words). Label them by when they were said.
4. Set the threshold between his lowest scores and the others' highest; if they overlap, favour rejecting others (his lost short lines are the cost) and note the overlap. Record the numbers here and in the Feel page's notes.

## Not checked

- Nothing ran on the phone: not the model download, the enrolment screen, the real ReDimNet2-B6 prints, the check's latency, or a call with the gate.
- The enrolment screen has no Compose test.
- The threshold is untuned (above).
- A second voice inside one of Burooj's stretches, with no pause between them, is judged as a mix (gap 4).
- The plugin's judge is asked the same question as before (`addressed_to_bot`); it isn't told the gate is open, which a later prompt change might use.
