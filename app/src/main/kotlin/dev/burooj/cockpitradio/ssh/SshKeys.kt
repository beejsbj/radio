package dev.burooj.cockpitradio.ssh

import dev.burooj.cockpitradio.adb.AdbKeyBlobStore
import dev.burooj.cockpitradio.adb.AdbKeyCipher
import org.apache.sshd.common.NamedResource
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.util.security.SecurityUtils
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.PublicKey

/** A key that may log in, from the [line] an `id_….pub` file holds. */
class AuthorizedSshKey private constructor(
    val line: String,
    val key: PublicKey,
    val type: String,
    val fingerprint: String,
    val name: String,
) {
    companion object {
        /** Reads one public key line. Throws [IllegalArgumentException] with a message for the user. */
        @Suppress("TooGenericExceptionCaught") // the library reports a bad key in many ways
        fun parse(text: String): AuthorizedSshKey {
            val line = text.trim()
            require("PRIVATE KEY" !in line) { PRIVATE_KEY }
            require(line.isNotEmpty() && line.lines().size == 1) { "Give one public key, on one line." }
            val entry =
                try {
                    AuthorizedKeyEntry.parseAuthorizedKeyEntry(line)
                } catch (e: RuntimeException) {
                    throw IllegalArgumentException(NOT_A_KEY, e)
                }
            requireNotNull(entry) { NOT_A_KEY }
            // Dropping them would let the key do more than its owner allowed.
            require(entry.loginOptions.isNullOrEmpty()) { HAS_OPTIONS }
            val key =
                try {
                    entry.resolvePublicKey(null, PublicKeyEntryResolver.FAILING)
                } catch (e: Exception) {
                    throw IllegalArgumentException(NOT_A_KEY, e)
                }
            requireNotNull(key) { NOT_A_KEY }
            return AuthorizedSshKey(line, key, entry.keyType, KeyUtils.getFingerPrint(key), entry.comment.orEmpty())
        }

        private const val PRIVATE_KEY =
            "That is a private key. Give the public key, from the file ending in .pub."
        private const val HAS_OPTIONS = "Radio does not support options before the key, such as from=."
        private const val NOT_A_KEY =
            "That is not an SSH public key. It starts with a type such as ssh-ed25519, then the key itself."
    }
}

/** The key this phone proves itself with. It is made once and kept encrypted, so clients keep recognising the phone. */
class SshHostKey(
    private val blobStore: AdbKeyBlobStore,
    private val cipher: AdbKeyCipher,
) {
    @get:Synchronized
    val pair: KeyPair by lazy { read() ?: create() }

    val fingerprint: String
        get() = KeyUtils.getFingerPrint(pair.public)

    private fun read(): KeyPair? {
        val text = cipher.decrypt(blobStore.read() ?: return null)
        return text.inputStream().use { input ->
            SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("host key"), input, null)?.firstOrNull()
        } ?: throw GeneralSecurityException("The stored SSH host key cannot be read")
    }

    private fun create(): KeyPair {
        val pair = SecurityUtils.getKeyPairGenerator(ED25519).generateKeyPair()
        val text = ByteArrayOutputStream()
        OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(pair, "radio", null, text)
        blobStore.write(cipher.encrypt(text.toByteArray()))
        return pair
    }

    private companion object {
        const val ED25519 = "Ed25519"
    }
}
