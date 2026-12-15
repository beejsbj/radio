# T-283: follow-ups to the own-voice gate (T-216)

Synthetic data only. No phone was touched; every device proof is **not run: device run after 2 am by the device runner**.

This supersedes three statements in `docs/proof/T-216/README.md` (left as written there, since that is another ticket's proof):

- "A slip costs one of his lines, never someone else's sent" was too strong. A slip usually costs a line of his, and two cases still let another voice pass as his (item 3).
- "A stretch that has waited 10 s is let go" is now 5 s (`StretchAudio.STALE_MS`, provisional).
- "4 × 1.9 MB at worst" leaves out the always-allocated 1.9 MB capture buffer: about 9.6 MB at rest (item 4).

## Proofs

| Item | Proof | Result |
| --- | --- | --- |
| 5. A phone call's hold doesn't close the gate | `OwnVoiceGateTimelineTest`: `a phone call longer than the quiet time leaves the gate open when the call comes back` (90 s hold, 60 s quiet time), `hands-free switched on after the quiet time has passed leaves the gate open` | red on main's code (gate closed at the first tick; no turn sent), green with `gate?.heard(at)` in `openHandsFreeGate` |
| 1. A slip heals during continuous talk | `StretchAudioTest`: `continuous talk after a missing transcript is paired again within one stretch` (5 s stretches after a missing transcript) | red on main's code (every transcript one stretch off), green at `STALE_MS` = 5 s |
| 2. "Too long" only for his voice | `VoiceFrontOwnVoiceTest`: `another voice's stretch that is too long is dropped without the too-long message` (new), `a stretch too long to check says so` (his; existing, stays green); `StretchAudioTest`: `a stretch longer than the audio kept for it keeps its first part and is marked too long` | the other-voice test was red on main's code (message shown), green now |
| 3. Whatever is decided: the count | `StretchAudioTest`: `stretches let go for want of a transcript are counted when they go`, `a stretch pushed out for want of room is counted too` | red (no report), green |
| 3. Whatever is decided: the comments | `Enrolment.kt` class doc, `docs/dev.md` | the "never someone else's sent" claim is gone; the two cases are named |
| 4. The memory figure | `Enrolment.kt` (`MAX_WAITING`), `docs/dev.md` | about 9.6 MB at rest, plus 1.9 MB for each stretch being checked |

## Item 3 is not fixed here

Another voice can still pass as Burooj's in two cases:

1. its transcript arrives more than `STALE_MS` after its pause (its stretch was let go; the transcript is paired with the next stretch to finish);
2. his transcript never arrives, and the other voice's arrives while its own stretch is still open (it takes his waiting stretch).

Neither has been seen on the phone, where transcripts took 0.35 to 1.6 s. Each fix (for example an "owed" count of transcripts, set when stale stretches are let go) loses more of his lines. That trade-off is Burooj's; nothing here changes it, except that `STALE_MS` went from 10 s to 5 s, which cuts both ways: case 1 is reachable from a 5 s delay rather than a 10 s one (still 3 times the slowest transcript seen), and case 2's window shrinks from 10 s to 5 s, because it needs his unpaired stretch to still be waiting when the other voice's early transcript arrives.

## Recipe 3: how often the pairing slips, and how late transcripts are (device)

Needs the S23+ on ADB. Enrolled, a hands-free call, then 10 minutes in a room with a TV or podcast on at normal volume and Burooj talking now and then, with a few short noises (a cough, a door).

1. `adb logcat -d -s RadioVoiceFront > <a file on bjslab>`. Keep the file there: it has timings and counts, no words, but it is the phone's.
   Include a stretch of 20 s or more without a pause, and a reply playing while he talks (transcripts were slowest while a reply rendered).
2. P = `grep -c "pause atMs"` (pauses the detector heard). A = the numbers in `grep -o "paired with a stretch whose pause was [0-9]* ms ago"`: the age of the stretch each transcript was paired with, which is the figure `STALE_MS` is checked against. U = `grep -c "transcript with no finished stretch"`. G = the sum of the numbers in the `let go without a transcript` lines.
3. The largest few A: sort A and take the top five. A can never pass 5000 ms: a stretch older than that is let go (counted in G) before a transcript is paired, so a late transcript is not an A over 5000 but a G.
4. Expect G = U = 0 and A well under 5000 ms when the pairing never slips. Record **only the numbers** here: P, the number of transcripts, the largest A, U and G. An A close to 5000 ms is near the limit. A G above 0 is a stretch let go for want of a transcript: a late transcript (the first fail-open case) or one that never came; how late it was is not measured. A U above 0 is a transcript with nothing to pair with, which is a slip or a late one; the two are told apart by the A and G lines around it.
5. The long-stretch check costs one voice print (6 s of audio); the `own voice ... in N ms` line after a 20 s stretch shows its time on the phone.

Result: not run: device run after 2 am by the device runner.
