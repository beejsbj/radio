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
