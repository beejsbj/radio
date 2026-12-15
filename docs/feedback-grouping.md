# Grouping Feel feedback into tracker tickets (T-214)

Burooj says how calls feel in three ways: a tap after each call ("felt good" or "felt off"), the spoken marker "Radio, that felt off" during one, and the timings every call records by itself. All of it reaches the plugin's feedback intake on bjslab (`POST /cockpit/v0/feedback`, `docs/contract/v0.md`). Nobody files a ticket per tap. An agent tuning Radio runs this procedure now and then, and turns what has piled up into a few tracker tickets.

## What is stored, and what stays private

- **Where:** `~/.hermes/plugin-data/cockpit/feedback/<UTC day>/<record_id>.json` on bjslab, one file per record, mode 600. Days older than the retention limit (30 days by default) are deleted by the plugin.
- **What:** each record's kind, call, bot, time and the call's Feel settings; a tap's `felt`; a marker's moment and the transcript of the 30 seconds before it; a call's turn timings. Never audio.
- **Burooj's words.** A marker's transcript is what he said. Read it on bjslab only, and never paste it into a ticket, a work log, a PR, a commit or any other log. A ticket describes the moment in your own short words ("the reply ran long after a yes-or-no question") and names the record ids, so whoever picks the ticket up can read the moment where it is kept.

## The procedure

Run it on bjslab, from a checkout of this repository (or with the script copied there).

1. **Find where the last pass stopped.** Look for the newest ticket titled `Feel: …` in the cockpit-radio project; its body ends with the window it covered (`Window: <since> to <until>`). Start from the day after `<until>`; if there is none, from the oldest record.

   ```sh
   cockpit tracker list --project cockpit-radio --all | grep 'Feel:'
   ```

2. **Make the report.** It groups the records by *arrangement* (the Feel settings a call ran with) and gives, per arrangement: calls, taps good and off, markers; the wait Burooj heard, from his last word to the answer's own first audio (T-310), apart from the first cue and the first progress ("working on it") he heard; that wait's parts (end of turn, judge, bot, queued, render); the replies' stalls (estimated from when the reply's audio arrived, not measured underruns); the turns' outcomes and how many replies were cut short; every value that went missing, with its cause; the same by where the audio went and whether the phone was locked; then every marked moment by record id, with the turn it was about and that turn's wait. Each figure is a sample size, a median, a 90th percentile and the worst.

   Read three things with care. A wait counted from the turn's end (`wait from the turn's end (estimated start)`) is an estimate, not the wait he heard. Records from before T-310 (`first audio, records from before T-310`) don't say where their wait started, so never pool them with the measured wait. And first audio is the phone's stamp: it leaves out the headset's own latency (docs/contract/v0.md, the `timings` record), so it is a floor on what he heard.

   ```sh
   python3 plugin/feedback-report.py --since 2026-12-14
   ```

   To read what was said at the marked moments, add `--show-transcripts`, and read it in the terminal on bjslab only.

   Check the store holds no audio while you are there:

   ```sh
   plugin/proof/feedback-no-audio.sh ~/.hermes/plugin-data/cockpit/feedback
   ```

3. **Group into symptoms.** A group is one symptom under one arrangement, such as "replies take over 5 s to start with Supertonic", "the turn model cuts Burooj off mid-thought" or "the pause slider at 0.9 s sends too early". Use the moments' transcripts and the timings together: two "felt off" taps whose calls both have a long first audio are one group, not two. A group is worth a ticket when any of these hold:
   - three or more "felt off" taps or markers share the symptom;
   - an arrangement's (or a route's) median wait or end-of-turn latency is worse than another's by a margin Burooj would hear (half a second or more), over at least ten turns;
   - replies stall, or are cut short, in more than one turn in ten;
   - a single marker points at something plainly broken (a reply cut off, a turn sent to the wrong bot).

   "Felt good" taps count too: an arrangement that gathers them is evidence for making it the default, and that is a ticket as well.

4. **Before filing, look for the ticket already open.** If a `Feel:` ticket for the same symptom is open, add a note to it (`cockpit tracker note <id> …`) with the new counts and record ids, rather than filing a second.

5. **File the ticket.** One per group, in the cockpit-radio project, under T-206, ready for an agent:

   ```sh
   cockpit tracker new "Feel: replies take over 5 s to start with Supertonic" \
     --project cockpit-radio --parent T-206 --status ready-for-agent \
     --label type:bug --label executor:standard --body-file /tmp/feel-ticket.md
   ```

   The body says:
   - **Symptom**, in a sentence, in your own words.
   - **Arrangement:** the settings line from the report.
   - **Evidence:** the counts (calls, taps, markers) and the timing numbers, as the report gives them.
   - **Moments:** the record ids, each with a few words of paraphrase. No quotes of Burooj's words.
   - **Suggested change**, if the numbers point at one (a default to switch, a threshold to move), with how it would be measured again.
   - **Window:** `<since> to <until>` (UTC days), so the next pass knows where to start.

6. **Leave the records where they are.** They expire with the store's retention limit; nothing is deleted by hand, and nothing is copied off bjslab.

## When there is nothing to group

Say so in the work log of whatever ticket prompted the pass (`cockpit tracker worklog`), with the window and the record count, and file nothing.
