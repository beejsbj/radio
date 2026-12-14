package dev.burooj.cockpitradio.push

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import dev.burooj.cockpitradio.backend.Bot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T-221, criteria 2 and 3: the notification a reply makes: the bot's face and words, and a box to
 * answer from it. (That it appears with Radio closed is proven on the phone.)
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ReplyNotifierTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val otto = Bot("otto", "Otto", null, "hsl(184 68% 58%)", "/cockpit/v0/bots/otto/face", true)
    private val notifier = ReplyNotifier(context)
    private val faces = BotFaces(context)

    @Before fun allowNotifications() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PushSettings(context).quiet = false
    }

    private fun reply(text: String, id: String = "m_1") = PushPayload("otto", id, text, null)

    private fun shown(): List<Notification> = manager.activeNotifications.map { it.notification }

    private fun show(text: String, id: String = "m_1") = notifier.showReply(reply(text, id), otto, faces.face("otto", otto))

    @Test fun `a reply is shown with the bot's name and words, and its face`() {
        show("The build is green.")

        val notification = shown().single()
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
        assertEquals("Otto", style.conversationTitle)
        assertEquals("The build is green.", style.messages.single().text)
        assertEquals("Otto", style.messages.single().person?.name)
        assertNotNull("the bot's face is the large icon", notification.getLargeIcon())
        assertNotNull("and the face of the person who said it", style.messages.single().person?.icon)
    }

    @Test fun `a second reply from the same bot adds to its notification instead of stacking another`() {
        show("First.", "m_1")
        show("Second.", "m_2")

        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown().single())!!
        assertEquals(listOf("First.", "Second."), style.messages.map { it.text.toString() })
    }

    @Test fun `each bot has its own notification`() {
        show("From Otto.")
        notifier.showReply(PushPayload("rose", "m_9", "From Rose.", null), null, faces.face("rose", null))

        assertEquals(2, shown().size)
    }

    @Test fun `the notification has a reply box that goes to Radio's own receiver`() {
        show("Question?")

        val action = shown().single().actions.single()
        assertEquals("Reply", action.title.toString())
        assertEquals(ReplyNotifier.KEY_REPLY, action.remoteInputs.single().resultKey)
        // The reply box fills the intent in later, so Android requires it mutable.
        assertTrue(shadowOf(action.actionIntent).isBroadcastIntent)
        val intent = shadowOf(action.actionIntent).savedIntent
        assertEquals(ReplyReceiver::class.java.name, intent.component?.className)
        assertEquals("otto", intent.getStringExtra(dev.burooj.cockpitradio.MainActivity.EXTRA_BOT))
    }

    @Test fun `tapping the notification opens that bot's conversation`() {
        show("Hello.")

        val intent = shadowOf(shown().single().contentIntent).savedIntent
        assertEquals(dev.burooj.cockpitradio.MainActivity::class.java.name, intent.component?.className)
        assertEquals("otto", intent.getStringExtra(dev.burooj.cockpitradio.MainActivity.EXTRA_BOT))
    }

    @Test fun `silent notifications use the channel that makes no sound`() {
        show("Loud.")
        assertEquals(ReplyNotifier.CHANNEL_REPLIES, shown().single().channelId)
        manager.cancelAll()

        PushSettings(context).quiet = true
        show("Quiet.", "m_2")

        val notification = shown().single()
        assertEquals(ReplyNotifier.CHANNEL_QUIET, notification.channelId)
        val channel = manager.getNotificationChannel(ReplyNotifier.CHANNEL_QUIET)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertTrue("no vibration", !channel.shouldVibrate())
        assertEquals("no sound", null, channel.sound)
    }

    @Test fun `what Burooj answered from the notification shows in it, without alerting again`() {
        show("Question?")

        notifier.showSentReply("otto", "Otto", faces.face("otto", otto), "My answer")

        val notification = shown().single()
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
        assertEquals(listOf("Question?", "My answer"), style.messages.map { it.text.toString() })
        assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun `replies arriving at once on different threads all end up in the notification`() {
        val start = java.util.concurrent.CountDownLatch(1)
        val threads = (1..6).map { n ->
            Thread {
                start.await()
                show("reply $n", "m_$n")
            }.also { it.start() }
        }
        start.countDown()
        threads.forEach { it.join() }

        val texts = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown().single())!!.messages.map { it.text.toString() }
        // Each reads what is showing, adds its own and posts: unless they take turns, one overwrites another.
        assertEquals((1..6).map { "reply $it" }.toSet(), texts.toSet())
    }

    @Test fun `bots' notifications stand alone, with no summary that would hide them behind a group`() {
        show("From Otto.")

        assertEquals(null, shown().single().group)
    }

    @Test fun `without the permission to notify nothing is shown, and nothing fails`() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        show("Unheard.")

        assertTrue(shown().isEmpty())
    }

    @Test fun `a voice reply's notification still plays on tap, with its Open action, after the face or full text is filled in`() {
        val voice = PushPayload("otto", "m_1", "Two meetings today.", null, truncated = true, voice = true)
        notifier.showReply(voice, otto, faces.face("otto", otto), playOnTap = true)
        fun taps() = shadowOf(shown().single().contentIntent).savedIntent
        assertEquals("m_1", taps().getStringExtra(dev.burooj.cockpitradio.voice.ReplyPlaybackService.EXTRA_MESSAGE_ID))

        // The follow-up job redraws it with the picture it fetched and the rest of a cut-short reply.
        notifier.refresh("otto", "Otto", faces.face("otto", otto), messageId = "m_1", fullText = "Two meetings today, then lunch with Rose.")

        val after = shown().single()
        val intent = shadowOf(after.contentIntent).savedIntent
        assertEquals(dev.burooj.cockpitradio.voice.ReplyPlaybackService::class.java.name, intent.component?.className)
        assertEquals("it speaks the whole reply, not the cut-short one", "Two meetings today, then lunch with Rose.", intent.getStringExtra(dev.burooj.cockpitradio.voice.ReplyPlaybackService.EXTRA_TEXT))
        assertEquals(listOf("Reply", "Open"), after.actions.map { it.title.toString() })
    }

    @Test fun `a plain reply's notification still opens Radio after a refresh`() {
        show("The build is green.")
        notifier.refresh("otto", "Otto", faces.face("otto", otto))
        val after = shown().single()
        assertEquals(dev.burooj.cockpitradio.MainActivity::class.java.name, shadowOf(after.contentIntent).savedIntent.component?.className)
        assertEquals(listOf("Reply"), after.actions.map { it.title.toString() })
    }
}
