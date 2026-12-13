package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.ChatMessage
import dev.burooj.cockpitradio.conversation.MessageKind

/** One conversation with every kind of item T-222 draws, for the parser test and the screenshot proof. */
object ConversationFixture {
    val otto = Bot("otto", "Otto", "Burooj's default assistant", "#7C5CFF", null, true)

    /** A reply with a heading, a code block and a table (T-222's rendering criterion). */
    val reply = """
        |## Deploy checklist
        |
        |Otto checked the **staging** build. Two things before you ship:
        |
        |```kotlin
        |fun ship(env: String) {
        |    // only after the smoke test
        |    deploy(env, dryRun = false)
        |}
        |```
        |
        || Region | Status | Latency |
        || --- | --- | ---: |
        || eu-west | healthy | 41 ms |
        || us-east | degraded | 212 ms |
    """.trimMargin()

    /** The approval text Hermes Agent sends for `rm -r` (from contract/fixtures/v0/stream-approval.json). */
    val approvalText = "⚠️ Hermes wants to run a command that needs your OK\n\n```\nrm -r /tmp/cockpit-t222\n```\n" +
        "Why it was flagged: recursive delete\n\nIf you don't answer within 5 minutes it will NOT run."

    val approvalChoices = listOf(
        CardChoice("once", "Allow Once", "primary"),
        CardChoice("session", "Allow Session"),
        CardChoice("always", "Always Allow"),
        CardChoice("deny", "Deny", "danger"),
    )

    val messages = listOf(
        ChatMessage("m1", Author.Burooj, "Is staging ready to ship?"),
        ChatMessage("v1", Author.Burooj, "And check the latency in each region.", kind = MessageKind.VoiceTurn),
        ChatMessage("tool1", Author.Bot, "is reading deploy.log…", kind = MessageKind.Tool),
        ChatMessage("r1", Author.Bot, reply),
        ChatMessage("tool2", Author.Bot, "is running kubectl rollout status…", streaming = true, kind = MessageKind.Tool),
        ChatMessage("a1", Author.Bot, approvalText, kind = MessageKind.Approval,
            card = Card(approvalChoices, command = "rm -r /tmp/cockpit-t222")),
        ChatMessage("q1", Author.Bot, "Which region should go first?", kind = MessageKind.Question,
            card = Card(listOf("eu-west", "us-east", "Both at once").map { CardChoice(it, it) })),
        ChatMessage("r2", Author.Bot, "Running the smoke test now. It covers `login` and **checkout", streaming = true),
    )
}
