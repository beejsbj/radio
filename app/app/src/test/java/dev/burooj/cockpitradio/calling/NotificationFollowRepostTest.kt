package dev.burooj.cockpitradio.calling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T-273 after #48 (the PR #48 re-check): a hold or its end posts the call notification again through
 * the call's follower, so once the call's end has closed the follower, a late hold posts nothing. A
 * CallStyle notification posted from a service that is no longer foreground is refused, and the app would crash.
 */
class NotificationFollowRepostTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val events = mutableListOf<String>()

    @Test fun `a hold during the call posts the notification again`() {
        val follow = NotificationFollow(scope, MutableStateFlow("Otto"), { "built:$it" }) { events += "post:$it" }

        follow.repost("Otto")

        assertEquals(listOf("post:built:Otto"), events)
    }

    @Test fun `a hold followed by the call ending, then a late hold, posts nothing after the end`() {
        val follow = NotificationFollow(scope, MutableStateFlow("Otto"), { "built:$it" }) { events += "post:$it" }
        follow.repost("Otto")

        follow.end { events += "stop" }
        follow.repost("Otto")

        assertEquals(listOf("post:built:Otto", "stop"), events)
    }
}
