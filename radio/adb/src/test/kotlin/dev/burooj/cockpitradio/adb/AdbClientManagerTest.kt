package dev.burooj.cockpitradio.adb

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Timeout(30)
class AdbClientManagerTest {
    private val globalSettings = ConcurrentHashMap<String, String>()
    private val mdns =
        mockk<LocalAdbMdns>(relaxed = true) {
            every { port } returns MutableStateFlow<Int?>(null)
        }

    private fun manager(
        state: MemoryStateStore,
        keys: SecureAdbKeyStore = testKeyStore(),
    ): AdbClientManager {
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        return AdbClientManager(
            context = context,
            keyStore = keys,
            stateStore = state,
            connectMdns = mdns,
            portReachable = { it == state.lastConnectPort },
            readGlobalSetting = globalSettings::get,
        )
    }

    /** What the real adb shell does with the two `settings` commands the proof sends. */
    private fun runAsShell(command: String) {
        val words = command.split(' ')
        if (words.take(3) == listOf("settings", "put", "global")) globalSettings[words[3]] = words[4]
        if (words.take(3) == listOf("settings", "delete", "global")) globalSettings.remove(words[3])
    }

    @Test
    fun `runs a command once the listener proves it is the adb shell`() {
        FakeAdbd { command ->
            runAsShell(command)
            finish(if (command == "id -u") "2000\n" else "")
        }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))

            val output = runBlocking { manager.runShell("id -u") }

            assertEquals("2000\n", output)
            assertFalse(globalSettings.containsKey(AdbClientManager.PROOF_SETTING), "proof value is cleaned up")
        }
    }

    @Test
    fun `never sends a command to a listener that only speaks ADB`() {
        // It accepts any key and answers success, but has no shell rights, so the setting never changes.
        FakeAdbd { finish("uid=2000(shell)\n") }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))

            val result = runCatching { runBlocking { manager.runShell("cat /sdcard/private") } }

            assertTrue(result.exceptionOrNull() is IOException, result.toString())
            assertFalse(adbd.commands.any { it.startsWith("cat ") }, adbd.commands.toString())
        }
    }

    @Test
    fun `does not run a command again when the connection drops as it starts`() {
        FakeAdbd { command ->
            if (command == "toggle-torch") {
                hangUp()
            } else {
                runAsShell(command)
                finish()
            }
        }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))

            val result = runCatching { runBlocking { manager.openShell("toggle-torch") } }

            assertTrue(result.exceptionOrNull() is AdbOutcomeUnknownException, result.toString())
            assertEquals(1, adbd.commands.count { it == "toggle-torch" })
        }
    }

    @Test
    fun `keeps no discovery running until something needs a port`() {
        manager(MemoryStateStore(paired = true))

        verify(exactly = 0) { mdns.start() }
        verify(exactly = 0) { mdns.restart() }
    }

    @Test
    fun `clearing the key waits for a command that is starting`() {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        FakeAdbd { command ->
            if (command == "slow-start") {
                opening.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            runAsShell(command)
            finish()
        }.use { adbd ->
            val state = MemoryStateStore(lastConnectPort = adbd.port)
            val manager = manager(state)
            runBlocking {
                val command = async(Dispatchers.IO) { manager.openShell("slow-start").close() }
                assertTrue(opening.await(5, TimeUnit.SECONDS))
                val clear = async(Dispatchers.IO) { manager.clearKeyAndState() }
                delay(300)
                assertTrue(state.paired, "cleared while a command was starting")
                release.countDown()
                command.await()
                clear.await()
            }
            assertFalse(state.paired)
        }
    }
}
