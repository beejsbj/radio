package dev.burooj.cockpitradio.adb

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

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
            writeGlobalSetting = { key, value ->
                if (value == null) globalSettings.remove(key) else globalSettings[key] = value
                true
            },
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
    fun `sends accents, emoji and other scripts as they are`() {
        FakeAdbd { answer(it) }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            val commands = listOf("echo café", "echo “hi”", "echo 😀", "ls /sdcard/کشمیر")

            runBlocking { commands.forEach { manager.runShell(it) } }

            assertEquals(commands, adbd.commands.filter { it in commands })
        }
    }

    @Test
    fun `a command cut off without an exit code ends`() {
        FakeAdbd { command ->
            if (command == "cut") {
                accept()
                write(shellPacket(ShellV2Stream.ID_STDOUT, "half".toByteArray()))
                closeStream()
            } else {
                answer(command)
            }
        }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            runBlocking {
                val stream = manager.openShell("cut")
                delay(200) // the close arrives while there is still something to read
                val reading = async(Dispatchers.IO) { runCatching { stream.readAll() } }
                val result = withTimeoutOrNull(3_000) { reading.await() }
                stream.close() // lets a stuck reader go, so the test can end
                assertTrue(result?.exceptionOrNull() is IOException, "still reading: $result")
            }
        }
    }

    @Test
    fun `tidying up never reconnects`() {
        FakeAdbd { answer(it) }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            val result = runCatching { runBlocking { manager.runShell("kill", onlyIfConnected = true) } }
            assertTrue(result.exceptionOrNull() is IOException, result.toString())
            assertEquals(emptyList<String>(), adbd.commands)

            runBlocking {
                manager.runShell("first")
                manager.runShell("kill", onlyIfConnected = true)
            }
            assertEquals(1, adbd.commands.count { it == "kill" })
        }
    }

    @Test
    fun `giving up on a command that never ends returns at once`() {
        val started = CountDownLatch(1)
        FakeAdbd { command ->
            if (command == "endless") {
                accept()
                started.countDown()
            } else {
                answer(command)
            }
        }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            runBlocking {
                val job = launch(Dispatchers.IO) { manager.runShell("endless", timeoutMs = 60_000) }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                delay(100)
                withTimeout(3_000) { job.cancelAndJoin() }
                manager.runShell("next")
            }
        }
    }

    @Test
    fun `a command given up on before adbd answers is closed when it does`() {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        FakeAdbd { command ->
            if (command == "endless") {
                asked.countDown()
                answer.await(5, TimeUnit.SECONDS)
                accept()
            } else {
                answer(command)
            }
        }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            runBlocking {
                val job = launch(Dispatchers.IO) { manager.openShell("endless") }
                assertTrue(asked.await(5, TimeUnit.SECONDS))
                withTimeout(3_000) { job.cancelAndJoin() }
            }
            answer.countDown()

            assertTrue(adbd.closes("endless"), "adbd still runs it")
        }
    }

    @Test
    fun `a command given up on before its caller gets it is closed`() {
        val accepted = CountDownLatch(1)
        FakeAdbd { command ->
            if (command == "endless") {
                accept()
                accepted.countDown()
            } else {
                answer(command)
            }
        }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            // A caller that is too busy to take the result, until it is run by hand.
            val waiting = LinkedBlockingQueue<Runnable>()
            val job = CoroutineScope(Executor(waiting::put).asCoroutineDispatcher()).launch { manager.openShell("endless") }
            waiting.take().run()
            assertTrue(accepted.await(5, TimeUnit.SECONDS))
            val result = waiting.poll(5, TimeUnit.SECONDS)
            job.cancel()
            result?.run()

            assertTrue(adbd.closes("endless"), "adbd still runs it")
        }
    }

    private fun FakeAdbd.closes(command: String): Boolean =
        generateSequence { closed.poll(3, TimeUnit.SECONDS) }.any { it == command }

    @Test
    fun `a listener that claims a huge packet size costs no memory`() {
        FakeAdbd(maxData = Int.MAX_VALUE) { answer(it) }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            runBlocking {
                // Each open command has a buffer of the agreed size.
                val open = List(8) { manager.openShell("id -u") }
                open.forEach { it.close() }
            }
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

    /** An adbd with shell rights. */
    private fun FakeAdbd.FakeStream.answer(command: String) {
        runAsShell(command)
        finish(if (command == "id -u") "2000\n" else "")
    }

    @Test
    fun `presents the new key after the old one is cleared`() {
        FakeAdbd(FakeAuth.TLS) { answer(it) }.use { adbd ->
            val state = MemoryStateStore(lastConnectPort = adbd.port)
            val keys = testKeyStore()
            val manager = manager(state, keys)
            val firstKey = keys.loadOrCreateIdentity().certificate.publicKey

            runBlocking {
                manager.runShell("id -u")
                manager.clearKeyAndState()
                state.paired = true
                state.lastConnectPort = adbd.port
                manager.runShell("id -u")
            }

            val secondKey = keys.loadOrCreateIdentity().certificate.publicKey
            assertNotEquals(firstKey, secondKey)
            assertEquals(listOf(firstKey, secondKey), adbd.clientKeys)
        }
    }

    @Test
    fun `a refused command did not run and leaves the others alone`() {
        val release = CountDownLatch(1)
        FakeAdbd { command ->
            when (command) {
                "refused" -> {
                    refuse()
                }

                "long" -> {
                    accept()
                    release.await(5, TimeUnit.SECONDS)
                    write(shellPackets("done", 0))
                    closeStream()
                }

                else -> {
                    answer(command)
                }
            }
        }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            runBlocking {
                val long = manager.openShell("long")

                val refused = runCatching { manager.openShell("refused") }.exceptionOrNull()
                assertTrue(refused is IOException && refused !is AdbOutcomeUnknownException, refused.toString())

                release.countDown()
                assertEquals("done", long.readAll().output)
            }
            assertEquals(1, adbd.commands.count { it == "refused" })
        }
    }

    @Test
    fun `keeps a working connection even when the port check says no`() {
        FakeAdbd { answer(it) }.use { adbd ->
            val state = MemoryStateStore(lastConnectPort = adbd.port)
            val manager = manager(state)
            runBlocking {
                manager.runShell("first")
                state.lastConnectPort = null
                manager.runShell("second")
            }
            // One proof: the second command used the same connection.
            val proof = "settings put global ${AdbClientManager.PROOF_SETTING}"
            assertEquals(1, adbd.commands.count { it.startsWith(proof) })
        }
    }

    @Test
    fun `runs a command that finds the old connection gone, once`() {
        FakeAdbd { command ->
            answer(command)
            if (command == "first") hangUp()
        }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            runBlocking {
                manager.openShell("first").use { it.readAll() }
                delay(200)
                manager.runShell("second")
            }
            assertEquals(1, adbd.commands.count { it == "second" })
        }
    }

    @Test
    fun `signs nothing for a listener that skips TLS, except on the port Radio fixed`() {
        FakeAdbd(FakeAuth.SIGNATURE) { answer(it) }.use { adbd ->
            val state = MemoryStateStore(lastConnectPort = adbd.port)

            val result = runCatching { runBlocking { manager(state).runShell("id -u") } }
            assertTrue(result.exceptionOrNull() is IOException, result.toString())
            assertEquals(0, adbd.signatures.get())

            // The relaxed mock context reads 0 for the boot count.
            state.fixedTcpPort = adbd.port
            state.fixedTcpBootId = "0"
            assertEquals("2000\n", runBlocking { manager(state).runShell("id -u") })
            assertEquals(1, adbd.signatures.get())
        }
    }

    @Test
    fun `a Keystore failure that passes does not switch ADB off`() {
        val blobs = MemoryBlobStore()
        testKeyStore(blobs).loadOrCreateIdentity()
        var broken = true
        // A new process, so it has to read the stored key.
        val keys = testKeyStore(blobs) { if (broken) error("Keystore is not ready") else it }
        FakeAdbd { answer(it) }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port), keys)

            val failed = runCatching { runBlocking { manager.runShell("id -u") } }
            assertTrue(failed.isFailure)

            broken = false
            assertEquals("2000\n", runBlocking { manager.runShell("id -u") })
        }
    }

    @Test
    fun `puts the authorization expiry back when the key is cleared`() {
        globalSettings[AdbClientManager.AUTH_EXPIRY_KEY] = "86400000"
        FakeAdbd { answer(it) }.use { adbd ->
            val manager = manager(MemoryStateStore(lastConnectPort = adbd.port))
            runBlocking {
                manager.refreshStatus()
                assertEquals("0", globalSettings[AdbClientManager.AUTH_EXPIRY_KEY])
                manager.refreshStatus()
                manager.clearKeyAndState()
            }
            assertEquals("86400000", globalSettings[AdbClientManager.AUTH_EXPIRY_KEY])
        }
    }

    @Test
    fun `a pairing service that never answers does not hold up commands for ever`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silent ->
            val manager = manager(MemoryStateStore(paired = false))

            val result = runBlocking { manager.pair("123456", silent.localPort) }

            assertTrue(result.isFailure)
        }
    }

    @Test
    fun `an old port that answers is not ADB while Wireless debugging is off`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { other ->
            val state = MemoryStateStore(lastConnectPort = other.localPort)
            globalSettings[AdbClientManager.ADB_WIFI_ENABLED_KEY] = "0"
            assertFalse(manager(state).availability().isReady)

            // The fixed port keeps working without Wireless debugging.
            state.fixedTcpPort = other.localPort
            state.fixedTcpBootId = "0"
            assertTrue(manager(state).availability().isReady)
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
