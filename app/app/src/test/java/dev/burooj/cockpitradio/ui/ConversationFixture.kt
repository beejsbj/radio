package dev.burooj.cockpitradio.ui

import dev.burooj.cockpitradio.backend.Bot
import dev.burooj.cockpitradio.backend.CardChoice
import dev.burooj.cockpitradio.conversation.Author
import dev.burooj.cockpitradio.conversation.Card
import dev.burooj.cockpitradio.conversation.CardState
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
        // An earlier turn, settled: its tools folded into "Worked for", its approval and question shrunk to receipts.
        ChatMessage("m0", Author.Burooj, "Clean the build cache first.", at = "2026-12-14T09:58:00Z"),
        ChatMessage("tool0a", Author.Bot, "is reading the cache size…", kind = MessageKind.Tool, at = "2026-12-14T09:58:02Z", turnId = "t0"),
        ChatMessage("a0", Author.Bot, approvalText, kind = MessageKind.Approval, at = "2026-12-14T09:58:05Z", turnId = "t0",
            card = Card(approvalChoices, CardState.Answered, "once", command = "bash -c 'rm -r /home/example/.cache/gradle'")),
        ChatMessage("tool0b", Author.Bot, "is running rm -r /home/example/.cache/gradle…", kind = MessageKind.Tool, at = "2026-12-14T09:58:31Z", turnId = "t0"),
        ChatMessage("tool0c", Author.Bot, "is running df -h…", kind = MessageKind.Tool, at = "2026-12-14T09:59:40Z", turnId = "t0"),
        ChatMessage("r0", Author.Bot, "Cleared **2.1 GB**. The disk is at 61%.", at = "2026-12-14T10:01:14Z", turnId = "t0"),
        ChatMessage("m1", Author.Burooj, "Is staging ready to ship?", at = "2026-12-14T10:02:00Z"),
        ChatMessage("v1", Author.Burooj, "And check the latency in each region.", kind = MessageKind.VoiceTurn, at = "2026-12-14T10:02:10Z"),
        ChatMessage("tool1", Author.Bot, "is reading deploy.log…", kind = MessageKind.Tool, at = "2026-12-14T10:02:12Z", turnId = "t1"),
        ChatMessage("r1", Author.Bot, reply, at = "2026-12-14T10:02:40Z", turnId = "t1"),
        ChatMessage("tool2", Author.Bot, "is running kubectl rollout status…", streaming = true, kind = MessageKind.Tool,
            at = "2026-12-14T10:03:00Z", turnId = "t1"),
        ChatMessage("a1", Author.Bot, approvalText, kind = MessageKind.Approval, at = "2026-12-14T10:03:05Z", turnId = "t1",
            card = Card(approvalChoices, command = "rm -r /tmp/cockpit-t222")),
        ChatMessage("q1", Author.Bot, "Which region should go first?", kind = MessageKind.Question, at = "2026-12-14T10:03:06Z", turnId = "t1",
            card = Card(listOf("eu-west", "us-east", "Both at once").map { CardChoice(it, it) })),
        ChatMessage("r2", Author.Bot, "Running the smoke test now. It covers `login` and **checkout", streaming = true, turnId = "t1"),
    )

    /** The fixture's "now": twelve seconds into the running tool. */
    val now: java.time.Instant = java.time.Instant.parse("2026-12-14T10:03:12Z")

    /** A bot at work with nothing asked of Burooj: the activity row says what it is running. */
    val working = listOf(
        ChatMessage("w1", Author.Burooj, "Roll out the fix to eu-west.", at = "2026-12-14T10:02:00Z"),
        ChatMessage("wt1", Author.Bot, "is reading the rollout plan…", kind = MessageKind.Tool, at = "2026-12-14T10:02:03Z", turnId = "t2"),
        ChatMessage("wt2", Author.Bot, "is running kubectl apply -f eu-west.yaml…", kind = MessageKind.Tool, at = "2026-12-14T10:02:20Z", turnId = "t2"),
        ChatMessage("wt3", Author.Bot, "is running kubectl rollout status deploy/api…", streaming = true, kind = MessageKind.Tool,
            at = "2026-12-14T10:02:31Z", turnId = "t2"),
    )
}
