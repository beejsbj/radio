package dev.burooj.cockpitradio.calling

/**
 * Copied from T-212's BenchmarkReplies (branch t-212-voice-bakeoff, 426dac9) so T-231's probe times
 * the same ten replies as the bake-off.
 *
 * shortcut: a copy of T-212's BenchmarkReplies, identical at 426dac9; replace it with that list once
 * T-212 (PR #6) merges, so the two can't drift and the "same ten replies" comparison stays true.
 *
 * Ten typical bot replies, one to three sentences, the way a bot's spoken style phrases them
 * (spec story 21). The voice bake-off times every engine over exactly these, so the table compares
 * like with like. They run from a few words to about thirty; the long ones are where an engine's
 * time to first audio can slip if it renders a whole sentence before it hands any back.
 *
 * Changing a line changes what the table measured: re-run the benchmark and replace the table.
 */
object ProbeReplies {
    val all: List<String> = listOf(
        "Done. I moved the dentist to Thursday.",
        "You have three things today: the dentist at ten, a delivery shift at two, and groceries on the way home.",
        "Rain is due around four, so you might want to take the earlier slot for your run.",
        "That recipe takes about twenty minutes. Start by dicing the onions while the oil heats.",
        "I've saved that as a journal entry. Want me to read back what you wrote on Monday?",
        "Good news, the build passed. I opened the pull request and left it for your review.",
        "Your eating out budget is nearly spent. You're at ninety two dollars of a hundred this month.",
        "I couldn't find that book in your library, but I did find two others by the same author. Should I fetch one?",
        "Sure, no rush. When you're ready, tell me which task to start on, and I'll pull up the details.",
        "Heads up, your legs were sore after Tuesday's shift, so I kept today's session short. Ten minutes of stretching, then a slow walk if you feel up to it.",
    )
}
