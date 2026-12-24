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
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.util.security.SecurityUtils
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
            var allowed = false

            override fun isAllowed() = allowed

            override suspend fun allow() {
                allowed = true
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

            assertNull(ssh.setEnabled(true).listeningOn)
            assertFalse(answers())

            assertEquals("127.0.0.1:${store.port}", ssh.addKey(key).listeningOn)
            assertTrue(answers())
            assertNotNull(ssh.status.value.hostKeyFingerprint)

            assertNull(ssh.setEnabled(false).listeningOn)
            assertFalse(answers())
        }

    @Test
    fun `runs only while the MCP server runs`() =
        runBlocking {
            ssh.setEnabled(true)
            assertNull(ssh.addKey(key).listeningOn)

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
            ssh.setEnabled(true)
            ssh.addKey(key)

            waitUntil { it.reachesFiles }
        }

    @Test
    fun `keeps one entry for a key, and removes it by fingerprint`() =
        runBlocking {
            ssh.addKey(newKey("other"))
            ssh.addKey(key)
            val status = ssh.addKey(key.replace("laptop", "renamed"))
            assertEquals(listOf("other", "renamed"), status.keys.map { it.name })

            assertFalse(ssh.removeKey("SHA256:nothing"))
            assertTrue(ssh.removeKey(status.keys[1].fingerprint))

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
                ssh.setEnabled(true)
                val status = ssh.addKey(key)

                assertNull(status.listeningOn)
                assertTrue("port ${store.port} is in use" in status.error.orEmpty(), status.error)
            }
        }

    @Test
    fun `refuses a port no app can use`() {
        assertThrows(IllegalArgumentException::class.java) { runBlocking { ssh.setPort(22) } }
    }
}
