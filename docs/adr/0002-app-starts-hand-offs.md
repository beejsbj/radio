# The app starts every hand-off, never the live voice

In live mode the live voice (GPT-Live speaking as Hermes) never starts a hand-off itself. The app turns each of Burooj's turns into text, the judge decides whether it is an ask or a change, and the app starts the bot's run. The live voice is only told, silently, that the run has started, and it speaks the result once the run has finished.

A public test found that gpt-live-1.1 announced backend actions without delegating in 5 to 10 of 10 calls, even with OpenAI's own delegation prompt, while a speech-to-text and text-model pipeline called the tool every time. Source: `docs/research/2026-12-13-scouts.md`.

The consequence is that writes, approvals and anything that changes Burooj's world always go through the bot's own run. The live voice gets read-only tools and the memory summaries only.
