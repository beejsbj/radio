# T-299: the gate's Feel switch, per turn or open for a conversation

Spec story 64. Synthetic settings only; nothing here comes from the phone (T-274).

## The Feel page
Rendered by `FeelGateScreenshotTest` (Compose under Robolectric, `w400dp`, trimmed to the content):

- `feel-conversation-1x-light.png`: the default, open for a conversation.
- `feel-per-turn-1x-light.png`, `feel-per-turn-1x-dark.png`: for one turn.
- `feel-per-turn-1.3x-light.png`: for one turn at 1.3× font.

The switch is in its own section, "Lines that name no bot", which T-350's choices join later. Each option's cost is one
line under the buttons.

## Criteria
1. **Per turn drops an unaddressed line.** `PerTurnGateTimelineTest`: `per turn, a line that names no bot reaches none,
   and one that calls Otto reaches him`. Switch-off: S1 in `mutations.txt` keeps the gate open after a turn (as for a
   conversation), and this test goes red with the two other per-turn tests.
2. **Open is unchanged.** `OwnVoiceGateTimelineTest` (T-216) runs unchanged with the default, as does the whole `:call`
   suite.
3. **On the Feel page.** `FeelGateTest`: `tapping one turn on the page is carried by the next call and named in its
   feedback`. S4 to S6 break the call's settings, the store and the feedback name; each is caught.
4. **`proof: human`, not run.** Burooj tries one call each way, hands-free with his voice enrolled, and says which he keeps.

`red.txt` is the run before the implementation; `mutations.txt` the mutation run; `suites.txt` the final suites.

## Admission review after PR #56

Run `:call:test --tests '*PerTurnGateTimelineTest'` through the Radio Gradle route. The synthetic timelines check what each
bot received, whether playback stopped, and whether any approval answer was sent.

| Case | Expected observation | Switch-off |
| --- | --- | --- |
| The first reply is ready before its addressing verdict, and a second unnamed line arrives | The first line is sent once and its reply waits for its verdict. The second line stays out. | Leave the call's initial opening available after the first turn claims it. |
| The addressing verdict for an older unnamed line arrives after Talk | Only the intended next or buffered line is sent, including when the older verdict falls back on timeout. | Let a verdict read the pending Talk press instead of only its line's address. |
| An older stop verdict arrives after Talk | Playback stops. The older follow-up stays out, and the next line gets Talk. | Remove the speech-time check when a turn claims Talk. |
| A named stop carries a follow-up | The named bot receives the follow-up by itself, and an unnamed later line stays out. | Drop the recovered bot name before adding the follow-up to the turn. |
| Own-voice and locked approval rules | Another voice's stop neither cuts playback nor goes to the judge. A locked-start `yes` after a named stop can be ordinary voice text and cannot answer the approval. | The locked-start timeline also catches dropping the recovered name. |

On `617b33c3`, after merging #56, four timelines failed on their expected assertions. The older line took Talk in both
Talk timelines, and both named stops cut playback without sending the follow-up. The other voice's stop was already rejected.
On `8df99708`, the fast-reply timeline was red on the Call module in Daytona. The bot received both lines before the first
line's addressing verdict. The initial opening now belongs only to the first line, even while its verdict is pending.
