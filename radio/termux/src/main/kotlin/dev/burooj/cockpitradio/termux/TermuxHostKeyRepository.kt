package dev.burooj.cockpitradio.termux

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import java.security.MessageDigest
import java.util.Base64

/**
 * Trust-on-first-use (TOFU) JSch [HostKeyRepository] backed by [TermuxKeyStore].
 * Pins the host key under a logical [hostId] (for example `termux-local:8022`) rather than a
 * transient Wi-Fi IP address, and refuses any changed key with a clear message.
 */
class TermuxHostKeyRepository(
    private val keyStore: TermuxKeyStore,
    private val hostId: String,
) : HostKeyRepository {
    @Volatile
    var lastMismatch: TermuxHostKeyMismatchException? = null
        private set

    fun clearLastMismatch() {
        lastMismatch = null
    }

    override fun check(
        host: String?,
        key: ByteArray?,
    ): Int {
        if (key == null) return HostKeyRepository.NOT_INCLUDED
        val presentedEncoded = Base64.getEncoder().encodeToString(key)
        val presentedFingerprint = sha256Fingerprint(key)
        val presentedType = HostKey(host ?: hostId, key).type
        val pinned = keyStore.loadPinnedHostKey(hostId)
        if (pinned == null) {
            keyStore.savePinnedHostKey(
                hostId,
                TermuxPinnedHostKey(
                    type = presentedType,
                    encodedKeyBase64 = presentedEncoded,
                    fingerprintSha256 = presentedFingerprint,
                ),
            )
            return HostKeyRepository.OK
        }
        if (pinned.type == presentedType && pinned.encodedKeyBase64 == presentedEncoded) {
            return HostKeyRepository.OK
        }
        val msg = TermuxDiagnostics.hostKeyChanged(hostId, pinned.fingerprintSha256, presentedFingerprint)
        lastMismatch =
            TermuxHostKeyMismatchException(
                hostId = hostId,
                pinnedFingerprint = pinned.fingerprintSha256,
                presentedFingerprint = presentedFingerprint,
                message = msg,
            )
        return HostKeyRepository.CHANGED
    }

    override fun add(
        hostkey: HostKey?,
        ui: UserInfo?,
    ) {
        if (hostkey == null) return
        val keyBytes = Base64.getDecoder().decode(hostkey.key)
        keyStore.savePinnedHostKey(
            hostId,
            TermuxPinnedHostKey(
                type = hostkey.type,
                encodedKeyBase64 = hostkey.key,
                fingerprintSha256 = sha256Fingerprint(keyBytes),
            ),
        )
    }

    override fun remove(
        host: String?,
        type: String?,
    ) = Unit

    override fun remove(
        host: String?,
        type: String?,
        key: ByteArray?,
    ) = Unit

    override fun getKnownHostsRepositoryID(): String = hostId

    override fun getHostKey(): Array<HostKey> = getHostKey(hostId, null)

    override fun getHostKey(
        host: String?,
        type: String?,
    ): Array<HostKey> {
        val pinned = keyStore.loadPinnedHostKey(hostId) ?: return emptyArray()
        if (type != null && pinned.type != type) return emptyArray()
        val keyBytes = Base64.getDecoder().decode(pinned.encodedKeyBase64)
        return arrayOf(HostKey(host ?: hostId, keyBytes))
    }

    companion object {
        fun logicalHostId(port: Int): String = "termux-local:$port"

        fun sha256Fingerprint(rawHostKeyBytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(rawHostKeyBytes)
            val encoded = Base64.getEncoder().withoutPadding().encodeToString(digest)
            return "SHA256:$encoded"
        }
    }
}
