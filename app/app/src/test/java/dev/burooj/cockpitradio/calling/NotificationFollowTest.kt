package dev.burooj.cockpitradio.calling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * PR #48 round 2: a call ends on a background thread while a switch posts from the main one. The
 * notification is removed after the last post, never before one that was already running.
 */
class NotificationFollowTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val events = Collections.synchronizedList(mutableListOf<String>())

    @Test fun `an end waits for a post in flight, and removes the notification after it`() {
        val name = MutableStateFlow("Otto")
        val inPost = CountDownLatch(1)
        val letPostFinish = CountDownLatch(1)
        val follow = NotificationFollow(scope, name) { shown ->
            events += "post:$shown:start"
            inPost.countDown()
            letPostFinish.await(5, TimeUnit.SECONDS)
            events += "post:$shown:done"
        }
        // The switch posts from "the main thread" and is still inside notify() ...
        val switching = thread { name.value = "Rose" }
        assertTrue("the post began", inPost.await(5, TimeUnit.SECONDS))
        // ... when the call ends on another thread.
        val ending = thread { follow.end { events += "stop" } }
        ending.join(300)
        assertTrue("the end waits for the post that is running", ending.isAlive)
        assertFalse("and has not removed the notification yet", events.contains("stop"))

        letPostFinish.countDown()
        ending.join(5_000)
        switching.join(5_000)

        assertEquals(listOf("post:Rose:start", "post:Rose:done", "stop"), events.toList())
    }

    @Test fun `a switch after the end posts nothing`() {
        val name = MutableStateFlow("Otto")
        val follow = NotificationFollow(scope, name) { events += "post:$it" }
        name.value = "Rose"
        follow.end { events += "stop" }

        name.value = "Otto"
        name.value = "Mira"

        assertEquals(listOf("post:Rose", "stop"), events.toList())
    }

    @Test fun `ending twice stops twice but never posts again`() {
        val name = MutableStateFlow("Otto")
        val follow = NotificationFollow(scope, name) { events += "post:$it" }
        follow.end { events += "stop" }
        follow.end { events += "stop" }
        name.value = "Rose"
        assertEquals(listOf("stop", "stop"), events.toList())
    }
}
