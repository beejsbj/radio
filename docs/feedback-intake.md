# Private Feel marks (T-394)

Say “Radio, that felt off” during a call to mark the moment. In an enrolled hands-free call, “Otto, you keep cutting me off” also stops the reply locally, even offline. While Otto is answering, “you keep cutting me off” works too if the caller’s voice is verified, the conversation is open and no aside is pending. In other contexts, use Otto’s name. Voice verification identifies the speaker but cannot establish who an identical sentence in the room was for. After a quotation cue or speech that fails voice verification, leave more than two seconds of quiet before marking. Playback stops immediately for a complaint. Radio checks for speech starting before two full seconds of quiet have elapsed. A bystander cannot settle the mark. An unfinished attribution such as “is the…” can rule out a mark, even if recognition runs late. Both keep timing and settings only. After a call, **Felt good** is one tap. **Felt off** needs no explanation either. No choice changes later calls.

## One mark at a time

In a hands-free call with voice verification, say “include what we just said” as a separate utterance. You can say it right after a marker alone. Leave more than two seconds of quiet after the request and between it and any other speech. This must fit inside the mark’s 30 seconds. A shorter pause could split “please do not … include what we just said” or “include what we just said … only if I confirm”. Radio counts even speech it cannot verify or transcribe. A hold or a disconnect during that pause cancels the request.

Both the mark and request must be verified. For the spoken shortcut to permit words, start it after more than two seconds of quiet or after Radio has sent the preceding eligible turn. A completed report like “I heard an echo” can precede a timing mark. A nearby quotation cue such as “heard” still rules out sharing words for that mark. When the turn model is selected, Radio needs its matching complete verdict by the first timer check after two seconds of quiet. The default network must stay available from the start of the request through the mark receipt. The app checks the existing call screen only for an eligible request. A spotter hit alone, a closed gate, a pending judge decision, a held call, no eligible turn, a different bot or mode, or two marks recent when the request began cannot authorize words. Missing context leaves the mark private. The request is consumed even if refused.

Only the selected turn within the preceding 30 seconds is eligible, ending when the mark begins, even if the caller pauses after “Radio”. During Live playback the player may already have the matching reply. Its turn id and the time its words were available must match, even if playback finishes before the request. A missing or late playing reply is never replaced with another one. A request uploads online once, with no redirect, background retry or queued text. A lost answer is shown as unconfirmed.

## Pending, received and failed

The app stores only validated metadata in its private no-backup directory by pairing. Up to 50 records wait for up to 24 hours. A pending timing can give way to a mark or tap. A receipt matching the id, kind and v0 result changes pending to received. A final refusal or expiry means the app failed to confirm delivery. It never treats a timeout as receipt. On settlement the metadata is removed, leaving at most 20 mark or tap statuses (id, kind, outcome and timestamps) for another 24 hours. Cleanup runs on open or use. Re-pairing with another key drops the old queue at next open. A call and its later rating belong only to the pairing that started the call.

Retries use the original id, with backoff up to five minutes while the process runs. Opening the app or call service restores the queue. Reconnect while the activity is running also prompts a retry. No scheduled or recurring job runs while the process is dead. Reopen within 24 hours for delivery. A disk error can leave a pending record only in memory until storage recovers. An unanswered rating prompt lasts 15 minutes.

## Requests from different app versions

The [base intake](contract/v0.md#post-cockpitv0feedback-t-214) accepts T-214 and T-310 records. The current app sends `"transcript": []` because older plugins require that field. The current phone requires HTTPS, its configured numeric IPv4 tailnet address or loopback for testing. The updated plugin validates and discards any incoming transcript and tap note before writing, even from an older app. Existing records stay on their original retention clock. An old app can still *transmit* words. Updating both ends matters.

A successful base request returns `stored: true`, the kind and the same record id. Only the new marker response adds `accepts_words: true`. Only after an explicit request for one mark may the app verify that capability by resending the same empty marker, then attach words. An older plugin gets no words. A retry with matching metadata and device returns 200, even after an attachment. A conflicting record returns 409. For example, if a legacy intake kept only the T-214 shape, an upgrade within the same call cannot confirm the missing turn fields. Keep the mark without attaching words. The plugin compares metadata without the discarded fields.

## POST /cockpit/v0/feedback/words

Only “include what we just said” permits this request. The phone selects one recent, unambiguous mark. The plugin authenticates the device as for the base intake. It accepts JSON up to 64 KiB with precisely the fields below.

```json
{"record_id":"fb_mark_0001","call_id":"c_0a1b2c3d4e5f","at_ms":51750,
 "transcript":[{"at_ms":41900,"speaker":"burooj","bot":null,"text":"Synthetic question."},
               {"at_ms":42920,"speaker":"bot","bot":"otto","text":"Synthetic reply."}]}
```

One caller line and at most one subsequent reply from the matching bot or Live voice must fall in the closed interval from 30 seconds before the mark through the mark itself. Speakers are `burooj`, `bot` or `radio`. Only a bot line has a non-null bot id. Text is nonblank and at most 2,000 characters. Any ineligible line rejects the entire request. Both routes refuse audio.

The plugin reads the old Live speaker `"hermes"` as `"radio"` on incoming and stored lines. It writes `"radio"` on new attachments. An otherwise identical retry with either spelling matches without rewriting the file. The Hermes bot still has `"speaker":"bot","bot":"hermes"`. Pending marks contain no lines to convert.

Upgrade the plugin before the phone. A T-394 plugin can advertise `accepts_words` yet reject a [new Live attachment](../contract/fixtures/v0/feedback-words-live.json) with 400. The mark stays received and the phone does not retry the words.

| Response | Meaning |
|---|---|
| 201 or 200 | Attached once or already attached identically. The attachment receipt has `words_attached: true`. |
| 400, 413, 415 | Invalid data, too large, or audio. |
| 401 | Device authentication failed. |
| 404 | No such marker for this device, storage unavailable or route absent. |
| 409 | Wrong kind, call or moment, or different words already attached. |

The first attachment wins. A locked atomic replacement updates the same private file, retaining the original receipt time. The normal 30-day default and cleanup on startup and intake apply. An attachment adds no quota entry or read route. No request body goes to logs. The [grouping report](feedback-grouping.md) shows timing and whether words exist by default.
