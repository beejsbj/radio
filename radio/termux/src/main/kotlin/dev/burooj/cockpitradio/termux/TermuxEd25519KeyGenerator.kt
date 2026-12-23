package dev.burooj.cockpitradio.termux

import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import java.security.SecureRandom
import java.util.Base64

private const val PEM_LINE_WIDTH = 70
private const val OPENSSH_PRIV_HEADER = "-----BEGIN OPENSSH PRIVATE KEY-----\n"
private const val OPENSSH_PRIV_FOOTER = "\n-----END OPENSSH PRIVATE KEY-----\n"

/**
 * Generates an Ed25519 SSH key pair in OpenSSH format using Bouncy Castle's lightweight crypto API.
 * Works identically on Android 12 (API 31, which lacks Java 15 EdDSA JCA APIs) and JDK 17, without
 * relying on `com.jcraft.jsch.KeyPairEdDSA.writePrivateKey` (which throws UnsupportedOperationException).
 */
internal object TermuxEd25519KeyGenerator {
    fun generate(comment: String): Pair<ByteArray, String> {
        val generator = Ed25519KeyPairGenerator()
        generator.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = generator.generateKeyPair()
        val privBlob = OpenSSHPrivateKeyUtil.encodePrivateKey(pair.private)
        val pubBlob = OpenSSHPublicKeyUtil.encodePublicKey(pair.public)
        val b64Private =
            Base64
                .getMimeEncoder(PEM_LINE_WIDTH, "\n".toByteArray(Charsets.US_ASCII))
                .encodeToString(privBlob)
        val privPem = (OPENSSH_PRIV_HEADER + b64Private + OPENSSH_PRIV_FOOTER).toByteArray(Charsets.US_ASCII)
        val pubLine = "ssh-ed25519 ${Base64.getEncoder().encodeToString(pubBlob)} $comment"
        return privPem to pubLine
    }
}
