package dev.burooj.cockpitradio.ssh

import dev.burooj.cockpitradio.adb.AdbKeyBlobStore
import dev.burooj.cockpitradio.adb.AdbKeyCipher
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.util.security.SecurityUtils
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

@DisplayName("SSH keys")
class SshKeysTest {
    @TempDir
    lateinit var home: File

    @BeforeEach
    fun prepare() = SshRuntime.prepare(home)

    private fun line(
        algorithm: String,
        bits: Int? = null,
    ): String {
        val generator = SecurityUtils.getKeyPairGenerator(algorithm)
        bits?.let(generator::initialize)
        return PublicKeyEntry.toString(generator.generateKeyPair().public)
    }

    @Test
    fun `reads the usual kinds of key with their names`() {
        val ed25519 = AuthorizedSshKey.parse("  ${line("Ed25519")} me@laptop\n")
        val rsa = AuthorizedSshKey.parse(line("RSA", 2048))
        val ecdsa = AuthorizedSshKey.parse(line("EC", 256))

        assertEquals("ssh-ed25519", ed25519.type)
        assertEquals("me@laptop", ed25519.name)
        assertTrue(ed25519.fingerprint.startsWith("SHA256:"), ed25519.fingerprint)
        assertEquals("ssh-rsa", rsa.type)
        assertEquals("", rsa.name)
        assertEquals("ecdsa-sha2-nistp256", ecdsa.type)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "hello", "ssh-ed25519", "ssh-ed25519 AAAA", "ssh-ed25519 !!!", "# a note"])
    fun `refuses what is not a key`(text: String) {
        assertThrows(IllegalArgumentException::class.java) { AuthorizedSshKey.parse(text) }
    }

    @Test
    fun `refuses a private key, two keys and options, and says so`() {
        val private = "-----BEGIN OPENSSH PRIVATE KEY-----"
        val key = line("Ed25519")

        fun problem(text: String) = assertThrows(IllegalArgumentException::class.java) { AuthorizedSshKey.parse(text) }.message.orEmpty()

        assertTrue("private key" in problem(private))
        assertTrue("one line" in problem("$key\n$key"))
        assertTrue("options" in problem("command=\"id\" $key"), problem("command=\"id\" $key"))
    }

    @Test
    fun `the phone keeps its key, and never writes it readable`() {
        val store =
            object : AdbKeyBlobStore {
                var bytes: ByteArray? = null

                override fun read() = bytes

                override fun write(bytes: ByteArray) {
                    this.bytes = bytes
                }

                override fun clear() {
                    bytes = null
                }
            }
        val flip =
            object : AdbKeyCipher {
                override fun encrypt(plaintext: ByteArray) = plaintext.map { (it.toInt() xor 0x55).toByte() }.toByteArray()

                override fun decrypt(ciphertext: ByteArray) = encrypt(ciphertext)
            }

        val first = SshHostKey(store, flip).fingerprint
        val again = SshHostKey(store, flip).fingerprint

        assertEquals(first, again)
        assertFalse("PRIVATE" in String(store.bytes!!))
    }
}
