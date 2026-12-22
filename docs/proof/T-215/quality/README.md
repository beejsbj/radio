# T-215: judge quality on the addressing set

Measured 2026-12-13 on `contract/judge/addressing-set.jsonl`: 92 synthetic lines, each labelled with the bot the turn should go to (or none: it stays with the bot the call is with). 48 lines (`authored`) were written by the agent that also wrote the phone's rules. 32 (`held-out`) were written by a separate agent from the label definition alone. 12 (`review`) are the lines the PR #25 reviewers found the rules getting wrong, and near variants of them that should still move the call; the rules were then fixed with them in view. "Right" means the judge routed the turn where the label says.

| Judge | Right (of 92) | Accuracy | Held-out right (of 32) | Review right (of 12) | Median latency | p90 | Result file |
|---|---|---|---|---|---|---|---|
| Phone's rules (`AddressingRules`) | 87 (75 of the first 80 before the review) | 94.6% | 29 (26 before the clause rule; unchanged by the review rules) | 12 (6 before the review rules) | 0.14 ms (on the Mac's JVM) | — | `phone-rules.json` |
| Free Gemini key (`gemini-free`, `gemini-decision-1`) | 88 (77 of the first 80 before) | 95.7% | 31 | 12 | 308 ms | 368 ms (max 542; one line timed out at the chain's 2.5 s) | `gemini-free.json` |
| Paid Gemini key (`gemini-paid`) | not run | | | | | | needs Burooj's yes to spend: a credit check bills if it succeeds |
| Jev (`jev`, `typesafe/jev-1.13` on OpenRouter) | not run | | | | | | may bill, needs Burooj's yes: OpenRouter lists it at $0.042 per million prompt tokens (`jev-pricing.json`, read from the public model listing, no call made) |

How each was run:

- **Phone's rules:** `AddressingQualityTest` in `:call:test` (`~/.local/bin/radio-mac-gradle <worktree> :call:test`), which writes `app/call/build/reports/addressing-rules.json`. It fails if the rules ever route fewer than 87 right.
- **Free Gemini key:** on bjslab, from a scratch clone of this branch: `DECIDE_GEMINI_API_KEY=<the decide skill's free key> ~/.hermes/hermes-agent/venv/bin/python plugin/judge-eval.py gemini-free --out ...`. Only the synthetic set was sent; the free tier lets Google train on what it is sent. Latency is end to end from bjslab, one request per line, 0.4 s apart.

What the numbers mean, and don't:

- **The held-out score for the rules is no longer clean.** The rules scored 26 of 32 held-out lines first (`phone-rules-before-clause-rule.json`). I then added one general rule (a name set off by commas mid-sentence, as in "can you, Coach, look at my run") after seeing those misses, so the 29 is optimistic. The authored lines are optimistic for the rules too.
- **The review lines are not a test of generalisation.** The four rules added for them (quoted speech, a name followed by a word about it, a relation word before a name, a question needed after a verb-like name) were written while looking at them, so 12 of 12 says the reviewers' cases are fixed, not how the rules do on new lines. The held-out score did not move with them (29 before, 29 after), which says the new rules broke none of the held-out lines; it was already optimistic, as above.
- **Where each fails.** The rules miss a misheard name ("Rows, what's for dinner", "hey coats can you…"), a reply-like opening with no comma ("Cook yeah no it's fine…"), and an aside to a person called Rose ("sorry one second, Rose, can you take the dog out"). Gemini misses two of the asides to a person called Rose (43, 77), routes "Rosie, pass me the salt" to Rose (45), and in the second run timed out once (25) at the chain's 2.5 s deadline. Both route the ticket's two lines right.
- **"Meant for a bot at all"** (`addressed_to_bot`, for the gate in T-216) is weaker on Gemini: 70 of 80. It calls several lines said to the current bot about a third party not meant for a bot ("The coach said practice is cancelled"). The call engine doesn't use it yet; T-216 should rephrase the question before relying on it.
- **Latency** fits the call: the plugin gives each provider 1 s and the whole chain 2.5 s, the phone gives the whole judge 3 s over HTTP, and the engine gives it 4 s before the rules decide.
- 80 lines is a small set; one line is 1.25 points.

## 2026-12-22: the set at 180 lines, Gemini Decision 2 and Jev

The set has grown to 180 synthetic lines. The clearer "talking to a bot on the call?" question was written after seeing one Gemini run's errors on these same lines, then run once per provider.

| Judge | Right bot (of 180) | "Meant for the call" right (of 180) | His lines wrongly ignored (of 169) | Room lines let through (of 11) | Median |
|---|---|---|---|---|---|
| Gemini Decision 2, old question | 174 | 145 | 35 | 0 | 249 ms |
| Gemini Decision 2, new question | 174 | 169 | 9 | 2 | 251 ms |
| Jev 1.13, old question | 154 | 170 | 0 | 10 | 223 ms |
| Jev 1.13, new question | 157 | 169 | 0 | 11 | 225 ms |

- The phone's rules get at least 163 of 176 on the same data (the floors in `AddressingQualityTest`), having been tuned on it. **Jev routes worse than the rules**, so it goes last: the chain moves on only when a provider fails, and the first one to answer decides.
- Gemini ran on the free key. The paid key answered HTTP 402 (no credit) that day. OpenAI has not been measured: there is no judge key for it yet.
- Only 11 lines are for the room, so the last two columns say little about Jev or Gemini keeping room talk out.
