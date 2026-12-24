package dev.burooj.cockpitradio.adb

/** A key store in memory, for tests that talk to [FakeAdbd]. */
internal fun testKeyStore(): SecureAdbKeyStore {
    var saved: ByteArray? = null
    return SecureAdbKeyStore(
        object : AdbKeyBlobStore {
            override fun read(): ByteArray? = saved

            override fun write(bytes: ByteArray) {
                saved = bytes
            }

            override fun clear() {
                saved = null
            }
        },
        object : AdbKeyCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext

            override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext
        },
    )
}

internal class MemoryStateStore(
    override var paired: Boolean = true,
    override var lastConnectPort: Int? = null,
) : AdbStateStore {
    override var fixedTcpPort: Int? = null
    override var fixedTcpBootId: String? = null
    override var lastError: String? = null

    override fun clear() {
        paired = false
        lastConnectPort = null
        lastError = null
    }
}
