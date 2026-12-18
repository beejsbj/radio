# Grouping Feel feedback into tracker tickets (T-214)

Use this existing manual review when authorized to investigate how a call felt. A tap, spoken shortcut or interruption complaint never opens a ticket. The report groups the private marks, tap counts and call timings. A plain chat comment works too. No form, rating or saved exchange is required. Keep an immediate correction separate from a product change.

## What is stored, and what stays private

- **Where:** `~/.hermes/plugin-data/cockpit/feedback/<UTC day>/<record_id>.json` on bjslab, one file per record, mode 600. Days older than the retention limit (30 days by default) are deleted by the plugin.
- A mark contains the moment, call and bot identifiers, Feel settings and timing context. Both “Radio, that felt off” and a direct interruption complaint default to no words. Only an explicit request can attach a recent exchange to one mark. Legacy records may still contain words. Never copy those words, summaries of their content, audio or private identifiers into a ticket, log, public proof or PR.
- The ordinary report shows counts and timing. Leave any attached text private. A mark alone says **when** the problem happened. It does not establish what went wrong or authorize changing a preference.

## The procedure

For synthetic verification use the [disposable example](proof/T-394/README.md). The live commands below require separate authorization for the private store on bjslab.

1. **Find where the last pass stopped.** Look for the newest ticket titled `Feel: …` in the cockpit-radio project; its body ends with the window it covered (`Window: <since> to <until>`). Start one day before `<until>` to catch timings that arrived after a mark during up to 24 hours offline. Revisit any earlier unjoined marks still within retention. Count each record id only once across overlapping windows and check for an existing ticket before proposing a follow-up. If this is the first pass, start from the oldest record.

   ```sh
   cockpit tracker list --project cockpit-radio --all | grep 'Feel:'
   ```

2. **Make the report.** It groups the records by *arrangement* (the Feel settings a call ran with) and gives, per arrangement: calls, taps good and off, markers; the wait Burooj heard, from his last word to the answer's own first audio (T-310), apart from the first cue and the first progress ("working on it") he heard; that wait's parts (end of turn, judge, bot, queued, render); the replies' stalls (estimated from when the reply's audio arrived, not measured underruns); the turns' outcomes and how many replies were cut short; every value that went missing, with its cause; the same by where the audio went and whether the phone was locked; then every marked moment by record id, with the turn it was about and that turn's wait. Each figure is a sample size, a median, a 90th percentile and the worst.

   Read three things with care. A wait counted from the turn's end (`wait from the turn's end (estimated start)`) is an estimate, not the wait he heard. Records from before T-310 (`first audio, records from before T-310`) don't say where their wait started, so never pool them with the measured wait. And first audio is the phone's stamp: it leaves out the headset's own latency (docs/contract/v0.md, the `timings` record), so it is a floor on what he heard.

   ```sh
   python3 plugin/feedback-report.py --since 2026-12-14
   ```

   Check the store holds no audio while you are there:

   ```sh
   plugin/proof/feedback-no-audio.sh ~/.hermes/plugin-data/cockpit/feedback
   ```

3. **Group into symptoms.** A group is one symptom under one arrangement, such as "replies take over 5 s to start with Supertonic", "the turn model cuts Burooj off mid-thought" or "the pause slider at 0.9 s sends too early". Use timing and any problem Burooj has chosen to describe in context. For example, two "felt off" taps whose calls both have a long first audio are one group, not two. A group is worth a ticket when any of these hold:
   - three or more "felt off" taps or markers share the symptom;
   - an arrangement's (or a route's) median wait or end-of-turn latency is worse than another's by a margin Burooj would hear (half a second or more), over at least ten turns;
   - replies stall, or are cut short, in more than one turn in ten;
   - a single marker points at something plainly broken, such as a reply cut off. **Flag any wrong action or private disclosure on the first occurrence.** Never wait for a pattern in those cases.

   Keep “Felt good” examples in the same comparison. A tap or complaint never changes defaults, personal memory or bot rules.

4. **Before filing, look for the ticket already open.** Check existing fixes and owning tickets even when their titles lack `Feel:`. Add redacted counts and a synthetic regression check to the existing owner when permitted. Never automatically file, schedule a pass or post a follow-up.

5. **Only if authorized and no owner exists**, file one ticket per group under T-206.

   ```sh
   cockpit tracker new "Feel: replies take over 5 s to start with Supertonic" \
     --project cockpit-radio --parent T-206 --status ready-for-agent \
     --label type:bug --label executor:standard --body-file /tmp/feel-ticket.md
   ```

   The body says:
   - **Symptom**, in a sentence, in your own words.
   - **Arrangement:** the settings line from the report.
   - **Evidence:** the counts (calls, taps, markers) and the timing numbers, as the report gives them.
   - **Moments** describe only the technical symptom and the synthetic reproduction.
   - **Suggested change**, if the numbers point at one (a default to switch, a threshold to move), with how it would be measured again.
   - **Window:** `<since> to <until>` (UTC days), so the next pass knows where to start.

6. **Leave the records where they are.** They expire with the store's retention limit; nothing is deleted by hand, and nothing is copied off bjslab.

When Burooj next asks in the same context, state what changed and how far it was checked. Offer one simple way to say whether it helped. Keep that reply separate from the report.

## When there is nothing to group

Say so in the work log of whatever ticket prompted the pass (`cockpit tracker worklog`), with the window and the record count, and file nothing.
