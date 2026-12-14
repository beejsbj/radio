# The judge's addressing set (T-215)

`addressing-set.jsonl` holds synthetic lines Burooj might say mid-call, each labelled with where the turn should go. Nothing in it is a real transcript, so it may be sent to any provider, the free Gemini key included.

| Field | Meaning |
|---|---|
| `current` | The bot the call is with. |
| `transcript` | The line, as speech recognition might give it. |
| `to` | The bot the turn should move to, or `null` when it stays with `current` (no bot named, only a mention, or `current` named). |
| `for_a_bot` | `false` only for a line said to a person, not to the call (for the gate, T-216). |
| `set` | `authored`: written with the phone's rules, by the agent that wrote them, so the rules' score on it is optimistic. `held-out`: written by a separate agent from the label definition alone, without seeing the rules or the first set. `review`: lines the PR #25 reviewers found the rules getting wrong, and near variants of them; the rules were then fixed with these in view. `fresh-dev` (T-255): 60 lines written by a separate agent that had not seen the rules, then used to fix items 1-5, so the rules' score on it is tuned too. `statements` (T-255, round 2): 24 lines of the shapes that make false switches ("Rose is there already", "Rose does the cooking", a greeting someone else said, relation words), half statements that stay and half questions that switch, written by a separate agent after round 1; each `why` starts with its shape. |

`addressing-roster.json` is the bots every line may name, as the plugin lists them.

Two things read it:

- `app/call/src/test/.../AddressingQualityTest.kt` measures the phone's rules (`AddressingRules`) and fails if they score worse than when last measured.
- `plugin/judge-eval.py` measures one plugin provider, such as the free Gemini key, through the same chain code the endpoint uses.

Results are in `docs/proof/T-215/quality/`.
