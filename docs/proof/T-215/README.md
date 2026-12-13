# T-215 proofs

Branch `t-215-judge-chain`. The final runs (`final-*.log`) were on `fc5309e`, after the PR #25 review round; only docs and these logs changed after it.

| Criterion | Proof | Evidence |
|---|---|---|
| The paid key's credit is checked | not run: needs Burooj's yes to spend (a credit check bills if it succeeds) | — |
| Fallback happens only on failure | `plugin/test.sh` (`test_judge.py`: a failing first provider hands over; a low-confidence answer is returned, not retried; the chain off is no judge) | `plugin/red-endpoint-before-wiring.log`, `plugin/switch-off-mutations.log`, `final-*.log` |
| The phone's rules take over | `:call:test` (`SwitchingBotsTimelineTest`: an unreachable plugin falls back to the rules; a judge that never answers leaves the rules to decide) and `:app:testDebugUnitTest` (`CallJudgeTest`) | `app/red-call-test-before-the-rule.log`, `app/red-SwitchingBotsTimelineTest.xml`, `app/switch-off-mutations.log` |
| Addressing works | `:call:test` (`SwitchingBotsTimelineTest`: "Rose, what's for dinner" switches to Rose, in her voice and conversation; "tell Rose's sister I'm late" stays with Otto) | as above |
| Judge quality is measured | 92 labelled lines in `contract/judge/`; table in `quality/README.md` | `quality/` |
| It works on the S23+ | `proof: human`, not run: no ADB (phone off Wi-Fi), and it needs Burooj. Recipe below | — |

## Device proof recipe (`proof: human`, Burooj hears it)

Once this is merged and main's build is published, on the S23+:

1. Update Radio from the banner (or `app/install-on-phone.sh` over ADB with the phone lock held).
2. Open Otto, start a call (hands-free, the default), and wait for "Listening".
3. Say: **"Rose, what's for dinner?"**
   - Pass: the call screen's name and face change to Rose; a reply comes back **in Rose's voice** (Kokoro `af_nicole`, or Supertonic `F2`), not Otto's (`am_michael` / `M1`).
4. Without naming anyone, say: **"How long will that take?"** Pass: Rose answers again, in her voice.
5. Say: **"Tell Rose's sister I'm late."** Pass: the call stays with Rose, and Rose answers (a mention, not a call). Then say **"Otto, what's on tomorrow?"** Pass: the call moves back to Otto, in Otto's voice.
6. End the call. Open Rose's conversation. Pass: "Rose, what's for dinner?" and "How long will that take?" are there as voice turns, with her replies. Otto's conversation has neither.

Out of the box the phone's rules judge these lines (the chain is off). To prove the chain too, after Burooj's yes to spending: turn it on (`docs/dev.md`, "Switching bots by name"), repeat step 3, and look for `cockpit: judge answered by …` in the gateway log (`journalctl --user -u hermes-gateway | grep judge`; the line itself is never logged). The phone logs `RadioCall: the call moves to rose` (`adb logcat -s RadioCall`).

Known gap: the call's notification still says "Call with Otto" after a move; `CallService` was left alone because PRs #8 and #13 change it.

## Review round (PR #25)

Each fix was shown red first for its stated reason, then green.

| Finding | Fix | Evidence |
|---|---|---|
| Jev not killed on a timeout or cancel (Sonnet, blocking) | kill and wait in a `finally` | `plugin/red-jev-not-killed.log` |
| Talk about a bot moved the call: quoted speech (both placements), "Hey, Rose said…", "Cook any leftover rice…", "my sister, Rose, at six" (Sonnet 2, Haiku 1 and 2) | four rules in `AddressingRules`; 12 `review` lines in the set and two timeline tests | `app/red-review-round.log`, `app/green-review-round.log`, `quality/README.md` |
| The free key recommended for real transcripts (Sonnet 3) | `gemini-free` refused unless `judge_allow_training_provider: true`; docs say `[gemini-paid, jev]` | `plugin/red-free-key-refusal.log` |
| `no_judge` asked again on every line (Sonnet 4, Haiku 6) | remembered for the rest of the call | `app/red-no-judge-remembered.log`, `app/green-review-round.log` |
| End call while the judge decides dropped the turn (Haiku 8) | sent where the phone's rules say, before the call ends; sends survive the call's end | `app/red-review-round.log`, `final-app-call-speech-tests.log` |
| Off chain still asked Hermes Agent for its bots (Haiku 4) | `judge.on` checked first | `plugin/red-budget-and-off-first.log` |
| Last provider's answer could arrive after the phone gave up (Haiku 7) | chain deadline 2.5 s, derived as the phone's 3 s less 0.5 s | `plugin/red-budget-and-off-first.log` |

