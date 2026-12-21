# In live mode the call engine's own rules decide what is an ask, and a line that names no bot is asked about first

**Accepted — 2026-12-15, by Burooj.** An amendment to `docs/adr/0002`. Known gaps in the rules that carry it out are tracked in T-363.

ADR 0002 says the judge decides whether a turn is an ask or a change. With the judge chain off, which is the default, there is no judge to ask. So the call engine decides with its own rules, `AskOrChangeRules`: plain string rules on the phone (T-226, PR #45). The rest of 0002 holds. The decision is made in the call engine, before the turn reaches the live voice. Nothing the live voice says or calls starts a run.

In live mode, a line that names no bot never starts a run directly. A line like that which sounds like an ask is asked about first ("Want me to pass that to Otto?"), and only Burooj's plain yes starts its run. A single clear ask said to the bot by name in the same sentence starts its run at once. Examples include "Otto, add eggs", "add eggs, Otto", "ask Otto to…", "ask Otto if…". The name must be that of the bot the turn is with. A name in another sentence of the turn is not enough: "Otto, hang on. Cancel your plans" is asked about (PR #45 round 5). A second instruction or a separate optional lookup in the same payload can require confirmation for the whole line.

On loss of Live, ordinary unanswered conversation transfers to Direct. Losing the connection cannot supply consent. The app holds back uncertain and mixed requests and calendar or plan lookups, including those still being recognized. Ask again in Direct to send one. With cues off the caller may get no audible reminder.

Reasons:

- Both reviews of PR #45 traced ordinary things said to someone in the room ("put the kettle on", "turn off the stove", "set the table"). Most of them started a bot run. No word rule can tell them from an ask, because only the person they are said to differs.
- With the chain off, nothing on the phone hears whom a line is for, except a bot's name.
- A missed ask costs one more exchange. A false run costs real work done in Burooj's name, with no way to stop it from live mode.

Rejected:

- Tuning the word rules further. Each round cut the false runs on the lines the rules were tuned on, and the next review found a new class of them.
- Asking the judge chain whether a line is an ask. That is billed, and it is off by default. It is a follow-up, for the unsure lines only.

Consequences:

- An ask that names no bot takes one more exchange.
- The voice's question counts only once the voice has asked it, as a yes-or-no question about that line. A yes to anything else passes nothing, and the voice is told so.
- A yes that is taken back or changed passes nothing, with or without a joiner ("yes, and never mind", "okay then, no"). What follows "and" or "then" passes only when the rules read it as a line of work.
- With a model judge for "an ask?" (a follow-up), the unnamed lines could go to it instead of to Burooj. That would amend this record again.

To reverse: let `AskOrChangeRules.decide` return an ask for an unnamed line again. The engine and the voice's notes don't change.
