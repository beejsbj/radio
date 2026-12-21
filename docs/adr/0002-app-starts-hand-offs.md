# The app starts every hand-off, never the live voice

In live mode the live voice (GPT-Live speaking as Hermes) never starts a hand-off itself. The app turns each of Burooj's turns into text, the judge decides whether it is an ask or a change, and the app starts the bot's run. Radio gives the live voice silent progress. The phone itself reads a verified result when the run has finished.

A public test found that gpt-live-1.1 announced backend actions without delegating in 5 to 10 of 10 calls, even with OpenAI's own delegation prompt, while a speech-to-text and text-model pipeline called the tool every time. Source: `docs/research/2026-12-13-scouts.md`.

The consequence is that writes, approvals and anything that changes Burooj's world always go through the bot's own run. The live voice gets read-only tools and the memory summaries only.

## Separating conversation from a result (T-225 and T-226, December 18)

Burooj chose to keep conversation streaming. A live voice can say “Done” without any run. Its audio can disagree with its transcript. Either can be wrong. Both belong to conversation only. Neither can authorize work, answer a card, change the job’s state or certify the result.

Radio waits for the bot’s own confirmed run, one complete reply explicitly answering the request and independent evidence of the action’s outcome at its destination. The evidence must match the request and the exact revision Radio will read. At a pause, the phone plays two rising notes and reads the report locally. The same notes introduce a recovered report in Direct. A receipt, an attempt, a refusal before dispatch and an unknown effect get no such sound. The notes identify a report from the finished run. Listen to the words to learn what happened. The app does not infer a successful change from the run ending or from a phrase like “Done”.
