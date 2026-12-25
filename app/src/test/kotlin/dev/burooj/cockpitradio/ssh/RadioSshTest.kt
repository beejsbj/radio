package dev.burooj.cockpitradio.ssh

import com.danielealbano.androidremotecontrolmcp.data.model.ServerConfig
import com.danielealbano.androidremotecontrolmcp.data.repository.SettingsRepository
import com.danielealbano.androidremotecontrolmcp.mcp.ServerActivity
import dev.burooj.cockpitradio.adb.AdbKeyBlobStore
import dev.burooj.cockpitradio.adb.AdbKeyCipher
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.sftp.client.SftpClientFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

@DisplayName("RadioSsh")
class RadioSshTest {
    @TempDir
    lateinit var folder: File

    private val store =
        object : SshStore {
            override var enabled = false
            override var port = ServerSocket(0).use { it.localPort }
            override var authorizedKeys = emptyList<String>()
        }
    private val files =
        object : SshFiles {
            override val home get() = folder

            @Volatile
            var allowed = false

            override fun isAllowed() = allowed

            @Volatile
            var grants = true

            @Volatile
            var asked = 0

            override suspend fun allow() {
                asked++
                allowed = grants
            }
        }
    private val blob =
        object : AdbKeyBlobStore {
            var bytes: ByteArray? = null

            override fun read() = bytes

            override fun write(bytes: ByteArray) {
                this.bytes = bytes
            }

            override fun clear() = Unit
        }
    private val plain =
        object : AdbKeyCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext

            override fun decrypt(ciphertext: ByteArray) = ciphertext
        }
    private var activity = ServerActivity.NONE
    private val settings = mockk<SettingsRepository> { coEvery { getServerConfig() } returns ServerConfig() }
    private lateinit var ssh: RadioSsh
    private lateinit var key: String

    @BeforeEach
    fun setUp() {
        SshRuntime.prepare(folder)
        key = newKey("laptop")
        ssh =
            RadioSsh(
                store,
                SshHostKey(blob, plain),
                { _, _ -> SshShell.App("unused") },
                files,
                settings,
                activity,
                mockk(relaxed = true),
                Dispatchers.IO,
            )
    }

    @AfterEach
    fun tearDown() = ssh.onServerStop()

    private fun newKey(name: String) =
        PublicKeyEntry.toString(SecurityUtils.getKeyPairGenerator("Ed25519").generateKeyPair().public) + " $name"

    private suspend fun waitUntil(condition: (SshStatus) -> Boolean) =
        withTimeout(10_000) { while (!condition(ssh.status.value)) delay(20) }

    private fun answers(): Boolean = runCatching { Socket("127.0.0.1", store.port).close() }.isSuccess

    @Test
    fun `is off until it is turned on and has a key`() =
        runBlocking {
            ssh.onServerStart()

            assertNull(ssh.change(SshChange(enabled = true)).listeningOn)
            assertFalse(answers())

            assertEquals("127.0.0.1:${store.port}", ssh.change(SshChange(addKey = key)).listeningOn)
            assertTrue(answers())
            assertNotNull(ssh.status.value.hostKeyFingerprint)

            assertNull(ssh.change(SshChange(enabled = false)).listeningOn)
            assertFalse(answers())
        }

    @Test
    fun `runs only while the MCP server runs`() =
        runBlocking {
            ssh.change(SshChange(enabled = true))
            assertNull(ssh.change(SshChange(addKey = key)).listeningOn)

            ssh.onServerStart()
            waitUntil { it.listeningOn != null }

            ssh.onServerStop()
            waitUntil { it.listeningOn == null }
            assertFalse(answers())

            ssh.onServerStop()
            ssh.onServerStart()
            waitUntil { it.listeningOn != null }
            assertTrue(answers())
        }

    @Test
    fun `asks for access to files once it runs`() =
        runBlocking {
            ssh.onServerStart()
            ssh.change(SshChange(enabled = true))
            ssh.change(SshChange(addKey = key))

            waitUntil { it.reachesFiles }
        }

    @Test
    fun `keeps one entry for a key, and removes it by fingerprint`() =
        runBlocking {
            ssh.change(SshChange(addKey = newKey("other")))
            ssh.change(SshChange(addKey = key))
            val status = ssh.change(SshChange(addKey = key.replace("laptop", "renamed")))
            assertEquals(listOf("other", "renamed"), status.keys.map { it.name })

            ssh.change(SshChange(removeKey = status.keys[1].fingerprint))

            assertEquals(
                listOf("other"),
                ssh.status.value.keys
                    .map { it.name },
            )
        }

    @Test
    fun `says so when the port is taken`() =
        runBlocking {
            ServerSocket(store.port, 1, InetAddress.getByName("127.0.0.1")).use {
                ssh.onServerStart()
                ssh.change(SshChange(enabled = true))
                val status = ssh.change(SshChange(addKey = key))

                assertNull(status.listeningOn)
                assertTrue("port ${store.port} is in use" in status.error.orEmpty(), status.error)
            }
        }

    @Test
    fun `a change with anything wrong in it changes nothing`() =
        runBlocking {
            ssh.change(SshChange(addKey = key))
            val port = store.port
            val other = newKey("other")

            listOf(
                SshChange(port = 22),
                SshChange(enabled = true, port = 2223, addKey = "ssh-ed25519 nonsense"),
                SshChange(enabled = true, port = 2223, addKey = other, removeKey = "SHA256:nothing"),
            ).forEach { change ->
                assertTrue(runCatching { ssh.change(change) }.exceptionOrNull() is IllegalArgumentException, "$change")
            }

            assertEquals(port, store.port)
            assertEquals(listOf(key), store.authorizedKeys)
            assertFalse(store.enabled)
        }

    @Test
    fun `asks for access to files again before a transfer`() {
        files.grants = false
        val user = SecurityUtils.getKeyPairGenerator("Ed25519").generateKeyPair()
        runBlocking {
            ssh.onServerStart()
            ssh.change(SshChange(enabled = true, addKey = PublicKeyEntry.toString(user.public)))
            waitUntil { files.asked == 1 }
        }
        files.grants = true // as when ADB is paired later

        SshClient.setUpDefaultClient().use { client ->
            client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
            client.start()
            client.connect("anyone", "127.0.0.1", store.port).verify(10_000).session.use { session ->
                session.addPublicKeyIdentity(user)
                session.auth().verify(10_000)
                SftpClientFactory.instance().createSftpClient(session).use { it.canonicalPath(".") }
            }
        }

        assertTrue(files.allowed)
    }
}
