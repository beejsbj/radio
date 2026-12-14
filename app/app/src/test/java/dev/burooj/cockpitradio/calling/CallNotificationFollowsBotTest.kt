package dev.burooj.cockpitradio.calling

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** T-253: after a call moves to another bot, the ongoing-call notification names that bot, not the first. */
class CallNotificationFollowsBotTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @Test fun `a switch to another bot, and back, each change the notification`() = runBlocking<Unit> {
        val name = MutableStateFlow("Otto")
        val shown = mutableListOf<String>()
        val following = scope.followCallBot(name) { shown += it }

        assertEquals("the call's own bot is already on show, from its start", emptyList<String>(), shown)
        name.value = "Rose"
        assertEquals(listOf("Rose"), shown)
        name.value = "Otto"
        assertEquals(listOf("Rose", "Otto"), shown)
        following.cancelAndJoin()
    }

    @Test fun `a state change that leaves the name alone does not repost the notification`() = runBlocking<Unit> {
        val name = MutableStateFlow("Otto")
        val shown = mutableListOf<String>()
        val following = scope.followCallBot(name) { shown += it }

        name.value = "Otto"

        assertEquals(emptyList<String>(), shown)
        following.cancelAndJoin()
    }

    @Test fun `once the call has ended a late switch shows nothing`() = runBlocking<Unit> {
        val name = MutableStateFlow("Otto")
        val shown = mutableListOf<String>()
        val following = scope.followCallBot(name) { shown += it }
        following.cancelAndJoin()

        name.value = "Rose"

        assertEquals(emptyList<String>(), shown)
    }
}
