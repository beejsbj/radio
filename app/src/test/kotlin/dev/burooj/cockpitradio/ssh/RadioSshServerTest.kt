package dev.burooj.cockpitradio.ssh

import dev.burooj.cockpitradio.adb.ShellV2Stream
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.sftp.client.SftpClientFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.KeyPair
import java.time.Duration
import java.util.EnumSet
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A real client against the real server; only the shell behind it is made up. */
@DisplayName("RadioSshServer")
@Timeout(60)
class RadioSshServerTest {
    @TempDir
    lateinit var home: File

    private val opened = CopyOnWriteArrayList<Pair<String?, String?>>()
    private val logins = CopyOnWriteArrayList<String>()
    private val refused = CountDownLatch(1)
    private val ended = CountDownLatch(1)
    private var admits = true
    private var asApp = false
    private var shell: FakeShell.() -> Unit = { exit(0) }
    private var refusal: SshCommandRefusedException? = null

    private val observer =
        object : SshSessionObserver {
            override fun onLogin(
                address: String,
                key: AuthorizedSshKey,
            ): AutoCloseable? {
                logins += "${key.name}@$address"
                return if (admits) AutoCloseable { ended.countDown() } else null
            }

            override fun onRefused(address: String) = refused.countDown()
        }

    private lateinit var userKey: KeyPair
    private lateinit var server: RadioSshServer
    private var port = 0
    private val client = SshClient.setUpDefaultClient()

    private fun startServer() {
        SshRuntime.prepare(home)
        userKey = newKey()
        val shells =
            SshShells { command, terminal ->
                opened += command to terminal
                refusal?.let { throw it }
                if (asApp) SshShell.App("ADB is away.", "/bin/sh") else SshShell.Adb(FakeShell(shell).stream)
            }
        val authorized = AuthorizedSshKey.parse(PublicKeyEntry.toString(userKey.public) + " laptop")
        server = RadioSshServer(newKey(), listOf(authorized), shells, home, observer)
        port = server.start("127.0.0.1", 0)
        client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
        client.start()
    }

    private fun newKey(): KeyPair = SecurityUtils.getKeyPairGenerator("Ed25519").generateKeyPair()

    private fun <T> login(
        key: KeyPair = userKey,
        block: (ClientSession) -> T,
    ): T =
        client.connect("anyone", "127.0.0.1", port).verify(WAIT).session.use { session ->
            session.addPublicKeyIdentity(key)
            session.auth().verify(WAIT)
            block(session)
        }

    private class Result(
        val out: ByteArray,
        val err: String,
        val exit: Int?,
    )

    private fun ClientSession.run(
        command: String,
        input: ByteArray = ByteArray(0),
    ): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        createExecChannel(command).use { channel ->
            channel.setIn(ByteArrayInputStream(input))
            channel.setOut(out)
            channel.setErr(err)
            channel.open().verify(WAIT)
            channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), WAIT)
            return Result(out.toByteArray(), err.toString(), channel.exitStatus)
        }
    }

    @AfterEach
    fun stop() {
        client.stop()
        if (::server.isInitialized) server.stop()
    }

    @Test
    fun `a command keeps its output, errors and exit code apart`() {
        shell = {
            out("hello\n")
            err("careful\n")
            exit(7)
        }
        startServer()

        val result = login { it.run("id -u") }

        assertEquals("hello\n", String(result.out))
        assertEquals("careful\n", result.err)
        assertEquals(7, result.exit)
        assertEquals(listOf("id -u" to null), opened.toList())
        assertEquals(listOf("laptop@127.0.0.1"), logins.toList())
        assertTrue(ended.await(10, TimeUnit.SECONDS), "the login still counts as in use")
    }

    @Test
    fun `input goes to the command, and its end too`() {
        val data = ByteArray(700_000) { (it % 251).toByte() }
        shell = {
            out(readInput())
            exit(0)
        }
        startServer()

        val result = login { it.run("cat", data) }

        assertArrayEquals(data, result.out)
    }

    @Test
    fun `a login gets a terminal of the client's type and size`() {
        val sizes = LinkedBlockingQueue<String>()
        shell = {
            repeat(2) { sizes += next(ShellV2Stream.ID_WINDOW_SIZE) }
            out(next(ShellV2Stream.ID_STDIN).uppercase())
            exit(0)
        }
        startServer()

        val out = ByteArrayOutputStream()
        login { session ->
            session.createShellChannel().use { channel ->
                channel.ptyType = "xterm-256color"
                channel.ptyColumns = 100
                channel.ptyLines = 30
                channel.setOut(out)
                channel.open().verify(WAIT)
                assertEquals("30x100,0x0\u0000", sizes.poll(10, TimeUnit.SECONDS))
                channel.sendWindowChange(120, 40)
                assertEquals("40x120,0x0\u0000", sizes.poll(10, TimeUnit.SECONDS))
                channel.invertedIn.write("exit\n".toByteArray())
                channel.invertedIn.flush()
                channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), WAIT)
            }
        }

        assertEquals("EXIT\n", out.toString())
        assertEquals(listOf(null to "xterm-256color"), opened.toList())
    }

    @Test
    fun `a refused command says why and does not run`() {
        refusal = SshCommandRefusedException("Refused: blocked.")
        startServer()

        val result = login { it.run("reboot") }

        assertEquals(255, result.exit)
        assertTrue("Refused: blocked." in result.err, result.err)
    }

    @Test
    fun `without ADB a command runs as the app, however much goes in and out`() {
        asApp = true
        startServer()
        val data = ByteArray(3_000_000) { (it % 251).toByte() }

        val result = login { it.run("cat; echo careful >&2; exit 7", data) }

        assertArrayEquals(data, result.out)
        assertTrue(result.err.startsWith("Radio: ADB is away."), result.err)
        assertTrue(result.err.endsWith("careful\n"), result.err)
        assertEquals(7, result.exit)
    }

    @Test
    fun `without ADB a login ends when its shell does, though the client could still type`() {
        asApp = true
        startServer()

        login { session ->
            session.createShellChannel().use { channel ->
                val typed = PipedOutputStream()
                val out = ByteArrayOutputStream()
                channel.setIn(PipedInputStream(typed))
                channel.setOut(out)
                channel.setErr(ByteArrayOutputStream())
                channel.open().verify(WAIT)
                typed.write("echo hello\nexit 5\n".toByteArray())
                typed.flush()

                val events = channel.waitFor(EnumSet.of(ClientChannelEvent.EXIT_STATUS), Duration.ofSeconds(10))

                assertTrue(ClientChannelEvent.EXIT_STATUS in events, "still open: $out")
                assertEquals(5, channel.exitStatus)
                assertTrue("hello" in out.toString(), out.toString())
            }
        }
    }

    @Test
    fun `another key cannot log in, and is reported`() {
        startServer()

        assertThrows(SshException::class.java) { login(newKey()) {} }

        assertTrue(refused.await(10, TimeUnit.SECONDS))
        assertTrue(logins.isEmpty())
    }

    @Test
    fun `a password is not even an option`() {
        startServer()

        client.connect("anyone", "127.0.0.1", port).verify(WAIT).session.use { session ->
            session.addPasswordIdentity("secret")
            assertThrows(SshException::class.java) { session.auth().verify(WAIT) }
        }
    }

    @Test
    fun `nobody gets in while the server is stopping`() {
        admits = false
        startServer()

        assertThrows(Exception::class.java) { login { it.run("id") } }
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `the server does not forward ports`() {
        startServer()

        login { session ->
            assertThrows(SshException::class.java) {
                session.startRemotePortForwarding(
                    SshdSocketAddress("127.0.0.1", 0),
                    SshdSocketAddress("127.0.0.1", port),
                )
            }
        }
    }

    @Test
    fun `files are copied both ways, from the home folder`() {
        File(home, "notes.txt").writeText("on the phone")
        val sent = ByteArray(500_000) { (it % 251).toByte() }
        startServer()

        login { session ->
            SftpClientFactory.instance().createSftpClient(session).use { sftp ->
                assertEquals(home.path, sftp.canonicalPath("."))
                assertEquals("on the phone", sftp.read("notes.txt").use { String(it.readBytes()) })
                sftp.write("sent.bin").use { it.write(sent) }
            }
        }

        assertArrayEquals(sent, File(home, "sent.bin").readBytes())
    }

    @Test
    fun `stopping ends the logins`() {
        val started = CountDownLatch(1)
        shell = {
            started.countDown()
            Thread.sleep(60_000)
        }
        startServer()

        login { session ->
            val running = thread { runCatching { session.run("sleep 60") } }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            server.stop()
            running.join(10_000)

            assertFalse(running.isAlive)
            assertTrue(ended.await(0, TimeUnit.SECONDS))
        }
    }

    /** The far end of a shell: what adbd would be. */
    class FakeShell(
        script: FakeShell.() -> Unit,
    ) {
        private val input = PipedInputStream(PIPE)
        private val output = PipedOutputStream()
        private val toClient = PipedInputStream(output, PIPE)
        val stream = ShellV2Stream(toClient, PipedOutputStream(input)) { toClient.close() }

        init {
            thread(isDaemon = true) { runCatching { script() } }
        }

        private fun send(
            id: Int,
            bytes: ByteArray,
        ) {
            output.write(byteArrayOf(id.toByte()) + bytes.size.littleEndian() + bytes)
            output.flush()
        }

        fun out(text: String) = out(text.toByteArray())

        fun out(bytes: ByteArray) = send(ShellV2Stream.ID_STDOUT, bytes)

        fun err(text: String) = send(ShellV2Stream.ID_STDERR, text.toByteArray())

        fun exit(code: Int) {
            send(ShellV2Stream.ID_EXIT, byteArrayOf(code.toByte()))
            Thread.sleep(500) // a pipe whose writing thread has gone counts as broken
        }

        private fun packet(): Pair<Int, ByteArray> {
            val data = DataInputStream(input)
            val id = data.readUnsignedByte()
            val length = Integer.reverseBytes(data.readInt())
            return id to ByteArray(length).also(data::readFully)
        }

        fun next(id: Int): String {
            val (got, bytes) = packet()
            check(got == id) { "expected packet $id, got $got" }
            return String(bytes)
        }

        fun readInput(): ByteArray {
            val all = ByteArrayOutputStream()
            while (true) {
                val (id, bytes) = packet()
                if (id == ShellV2Stream.ID_CLOSE_STDIN) return all.toByteArray()
                all.write(bytes)
            }
        }

        private fun Int.littleEndian() = ByteArray(4) { (this shr (8 * it)).toByte() }
    }

    private companion object {
        val WAIT: Duration = Duration.ofSeconds(20)
        const val PIPE = 64 * 1024
    }
}
