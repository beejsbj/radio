package dev.burooj.cockpitradio.termux

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TermuxSshIntegrationTest {
    private lateinit var tempDir: Path
    private lateinit var server: TermuxTestServer
    private lateinit var keyStore: InMemoryTermuxKeyStore
    private lateinit var launcher: FakeRunCommandLauncher
    private lateinit var client: TermuxSshClient
    private lateinit var manager: TermuxProcessManager

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("termux-it-")
        server = TermuxTestServer(rootDir = tempDir)
        server.acceptAllKeys = true
        server.start()
        keyStore = InMemoryTermuxKeyStore()
        launcher = FakeRunCommandLauncher()
        val config =
            TermuxConfig(
                port = server.port,
                connectTimeoutMs = 3_000,
                sshdStartPollTimeoutMs = 4_000L,
                authRetryPollTimeoutMs = 3_000L,
                pollIntervalMs = 100L,
                useSetsid = false, // macOS lacks setsid; exercise fallback path too
            )
        val addresses =
            object : TermuxAddressProvider {
                override fun candidateHosts(): List<String> = listOf("127.0.0.1")
            }
        client = TermuxSshClient(keyStore, addresses, launcher, config)
        manager = TermuxProcessManager(client, config)
    }

    @AfterEach
    fun tearDown() {
        runBlocking { manager.stopAll() }
        server.stop()
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `streams output while command is still running`() =
        runBlocking {
            val start =
                manager.startAndAwait(
                    TermuxExecRequest("echo first; sleep 1.5; echo second"),
                    waitMs = 0L,
                )
            assertEquals(TermuxProcessState.RUNNING, start.snapshot.state)

            // Wait until the first line arrives while the process is still running.
            val firstPage = manager.page(start.snapshot.id, offset = 0L, waitMs = 5_000L)
            assertTrue(firstPage.chunk.text.contains("first"), "got: ${firstPage.chunk.text}")
            assertEquals(TermuxProcessState.RUNNING, firstPage.snapshot.state)
            assertFalse(firstPage.chunk.text.contains("second"))

            val secondPage = manager.page(start.snapshot.id, offset = firstPage.chunk.nextOffset, waitMs = 5_000L)
            val combined = firstPage.chunk.text + secondPage.chunk.text
            assertTrue(combined.contains("second"), "combined: $combined")

            // Wait for completion if output arrived slightly before exit status.
            val finalPage =
                if (secondPage.snapshot.state == TermuxProcessState.RUNNING) {
                    manager.page(start.snapshot.id, offset = secondPage.chunk.nextOffset, waitMs = 5_000L)
                } else {
                    secondPage
                }
            assertEquals(TermuxProcessState.EXITED, finalPage.snapshot.state)
            assertEquals(0, finalPage.snapshot.exitCode)
            assertNotNull(keyStore.privateKey)
            assertNotNull(keyStore.publicKey)
            assertTrue(keyStore.publicKey!!.startsWith("ssh-ed25519 "))
        }

    @Test
    fun `kill stops the remote process and child`() =
        runBlocking {
            val pidFile = tempDir.resolve("target.pid")
            val started =
                manager.startAndAwait(
                    TermuxExecRequest("sleep 60 & echo \$! > '${pidFile.toAbsolutePath()}'; echo ready; wait"),
                    waitMs = 0L,
                )
            val ready = manager.page(started.snapshot.id, offset = 0L, waitMs = 5_000L)
            assertTrue(ready.chunk.text.contains("ready"), "output: ${ready.chunk.text}")
            val childPid = Files.readString(pidFile).trim().toLong()
            assertTrue(ProcessHandle.of(childPid).map { it.isAlive }.orElse(false))

            val killed = manager.killAndAwait(started.snapshot.id, settleMs = 3_000L)
            assertEquals(TermuxProcessState.KILLED, killed.state)

            // Wait briefly for OS to reap the killed child process.
            var alive = true
            repeat(20) {
                alive = ProcessHandle.of(childPid).map { it.isAlive }.orElse(false)
                if (!alive) return@repeat
                delay(100)
            }
            assertFalse(alive, "child process $childPid should have been terminated")
        }

    @Test
    fun `a command stopped while still connecting never starts`() =
        runBlocking {
            val connecting = CountDownLatch(1)
            val goOn = CountDownLatch(1)
            val config = TermuxConfig(port = server.port, connectTimeoutMs = 3_000, useSetsid = false)
            val slowClient =
                TermuxSshClient(
                    keyStore,
                    object : TermuxAddressProvider {
                        override fun candidateHosts(): List<String> {
                            connecting.countDown()
                            goOn.await(5, TimeUnit.SECONDS)
                            return listOf("127.0.0.1")
                        }
                    },
                    launcher,
                    config,
                )
            val slowManager = TermuxProcessManager(slowClient, config)
            val marker = tempDir.resolve("ran.txt")
            try {
                val started =
                    slowManager.startAndAwait(TermuxExecRequest("echo ran > '${marker.toAbsolutePath()}'"), waitMs = 0L)
                assertTrue(connecting.await(5, TimeUnit.SECONDS))
                slowManager.killAndAwait(started.snapshot.id, settleMs = 100L)
                goOn.countDown()
                // The connection is ready once this returns, so the stopped command had its chance to run
                slowClient.writeFile("after.txt", "ok", append = false, createParents = false)
                delay(1_000)
                assertFalse(Files.exists(marker), "a stopped command must not run")
            } finally {
                goOn.countDown()
                slowManager.stopAll()
            }
        }

    @Test
    fun `cancelling foreground coroutine stops the remote process`() =
        runBlocking {
            val pidFile = tempDir.resolve("fg.pid")
            val job =
                async {
                    manager.runForeground(
                        TermuxExecRequest("sleep 60 & echo \$! > '${pidFile.toAbsolutePath()}'; echo started; wait"),
                        waitMs = 30_000L,
                    )
                }
            var pid: Long? = null
            repeat(50) {
                if (Files.exists(pidFile)) {
                    val txt = Files.readString(pidFile).trim()
                    if (txt.isNotEmpty()) {
                        pid = txt.toLong()
                        return@repeat
                    }
                }
                delay(100)
            }
            assertNotNull(pid, "remote command should have written pid file")
            job.cancel()
            runCatching { job.await() }

            var alive = true
            repeat(25) {
                alive = ProcessHandle.of(pid!!).map { it.isAlive }.orElse(false)
                if (!alive) return@repeat
                delay(100)
            }
            assertFalse(alive, "foreground process $pid should be gone after cancel")
        }

    @Test
    fun `pins host key on first connect and refuses a changed host key`() =
        runBlocking {
            val ok = manager.startAndAwait(TermuxExecRequest("echo hello"), waitMs = 5_000L)
            assertEquals(TermuxProcessState.EXITED, ok.snapshot.state)
            assertTrue(ok.chunk.text.contains("hello"))
            val hostId = TermuxHostKeyRepository.logicalHostId(server.port)
            val pinnedBefore = keyStore.loadPinnedHostKey(hostId)
            assertNotNull(pinnedBefore)

            // Replace server with a new instance carrying a different host key on the same port.
            val originalPort = server.port
            client.close()
            server.stop()
            val replacement = TermuxTestServer(rootDir = tempDir, fixedPort = originalPort)
            replacement.acceptAllKeys = true
            replacement.start()
            try {
                val ex =
                    assertThrows(TermuxHostKeyMismatchException::class.java) {
                        runBlocking {
                            client.readFile("nonexistent.txt", 0L, 100)
                        }
                    }
                assertTrue(ex.message!!.contains("CHANGED"), ex.message)
                assertTrue(ex.message!!.contains(pinnedBefore!!.fingerprintSha256), ex.message)
                assertNotEquals(ex.pinnedFingerprint, ex.presentedFingerprint)
                // Original pin must remain intact.
                assertEquals(pinnedBefore, keyStore.loadPinnedHostKey(hostId))
            } finally {
                replacement.stop()
            }
        }

    @Test
    fun `writes and reads UTF-8 files including non-ASCII and paged reads`() =
        runBlocking {
            val content = "Héllo 世界 🚀\nLine 2: café naïve\n"
            val written =
                client.writeFile(
                    path = "nested/dir/greeting.txt",
                    content = content,
                    append = false,
                    createParents = true,
                )
            assertEquals(content.toByteArray(Charsets.UTF_8).size.toLong(), written.bytesWritten)
            assertFalse(written.appended)

            val readAll = client.readFile("nested/dir/greeting.txt", offsetBytes = 0L, maxBytes = 4096)
            assertEquals(content, readAll.content)
            assertFalse(readAll.hasMore)

            // Append and verify.
            val extra = "αβγ\n"
            client.writeFile("nested/dir/greeting.txt", extra, append = true, createParents = false)
            val afterAppend = client.readFile("nested/dir/greeting.txt", 0L, 4096)
            assertEquals(content + extra, afterAppend.content)

            // Overwrite atomically and verify.
            val replaced = "Replaced 日本語 ✓"
            client.writeFile("nested/dir/greeting.txt", replaced, append = false, createParents = false)
            val afterOverwrite = client.readFile("nested/dir/greeting.txt", 0L, 4096)
            assertEquals(replaced, afterOverwrite.content)

            // Paged read cutting across multi-byte characters.
            val p1 = client.readFile("nested/dir/greeting.txt", 0L, 11)
            assertTrue(p1.hasMore)
            val p2 = client.readFile("nested/dir/greeting.txt", p1.nextOffsetBytes, 4096)
            assertEquals(replaced, p1.content + p2.content)
            assertFalse(p2.hasMore)

            // Reject maxBytes=1 when the next byte starts a multi-byte UTF-8 character.
            client.writeFile("multi.txt", "é", append = false, createParents = false)
            assertThrows(TermuxException::class.java) {
                runBlocking {
                    client.readFile("multi.txt", 0L, 1)
                }
            }
        }

    @Test
    fun `starts stopped sshd via RUN_COMMAND and completes command`() =
        runBlocking {
            val stoppedPort = server.port
            server.stop()
            val fixedServer = TermuxTestServer(rootDir = tempDir, fixedPort = stoppedPort)
            fixedServer.acceptAllKeys = true
            val autoLauncher =
                FakeRunCommandLauncher { script ->
                    assertTrue(script.contains("sshd"), "expected sshd start script, got: $script")
                    fixedServer.start()
                    TermuxRunCommandResult.Dispatched
                }
            val autoClient =
                TermuxSshClient(
                    keyStore = InMemoryTermuxKeyStore(),
                    addressProvider =
                        object : TermuxAddressProvider {
                            override fun candidateHosts(): List<String> = listOf("127.0.0.1")
                        },
                    launcher = autoLauncher,
                    config =
                        TermuxConfig(
                            port = stoppedPort,
                            connectTimeoutMs = 1_500,
                            sshdStartPollTimeoutMs = 4_000L,
                            pollIntervalMs = 100L,
                            useSetsid = false,
                        ),
                )
            try {
                val written = autoClient.writeFile("boot.txt", "ok", append = false, createParents = false)
                assertEquals(2L, written.bytesWritten)
                assertEquals(1, autoLauncher.scripts.size)
            } finally {
                autoClient.close()
                fixedServer.stop()
            }
        }

    @Test
    fun `installs public key via RUN_COMMAND when sshd rejects auth and never leaks private key`() =
        runBlocking {
            server.acceptAllKeys = false
            server.clearAuthorizedKeys()
            val autoKeyStore = InMemoryTermuxKeyStore()
            val autoLauncher =
                FakeRunCommandLauncher { script ->
                    assertTrue(script.contains("authorized_keys"), script)
                    assertFalse(script.contains("PRIVATE KEY"), script)
                    autoKeyStore.publicKey?.let { server.authorizeKey(it) }
                    TermuxRunCommandResult.Dispatched
                }
            val autoClient =
                TermuxSshClient(
                    keyStore = autoKeyStore,
                    addressProvider =
                        object : TermuxAddressProvider {
                            override fun candidateHosts(): List<String> = listOf("127.0.0.1")
                        },
                    launcher = autoLauncher,
                    config =
                        TermuxConfig(
                            port = server.port,
                            connectTimeoutMs = 2_000,
                            authRetryPollTimeoutMs = 4_000L,
                            pollIntervalMs = 100L,
                            useSetsid = false,
                        ),
                )
            try {
                val written = autoClient.writeFile("auth.txt", "authenticated", append = false, createParents = false)
                assertEquals(13L, written.bytesWritten)
                assertEquals(1, autoLauncher.scripts.size)
            } finally {
                autoClient.close()
            }
        }
}
