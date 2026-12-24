package dev.burooj.cockpitradio.adb

/** A key store in memory, for tests that talk to [FakeAdbd]. */
internal fun testKeyStore(
    blobs: AdbKeyBlobStore = MemoryBlobStore(),
    decrypt: (ByteArray) -> ByteArray = { it },
): SecureAdbKeyStore =
    SecureAdbKeyStore(
        blobs,
        object : AdbKeyCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = plaintext

            override fun decrypt(ciphertext: ByteArray): ByteArray = decrypt.invoke(ciphertext)
        },
    )

internal class MemoryBlobStore : AdbKeyBlobStore {
    private var saved: ByteArray? = null

    override fun read(): ByteArray? = saved

    override fun write(bytes: ByteArray) {
        saved = bytes
    }

    override fun clear() {
        saved = null
    }
}

internal class MemoryStateStore(
    override var paired: Boolean = true,
    override var lastConnectPort: Int? = null,
) : AdbStateStore {
    override var fixedTcpPort: Int? = null
    override var fixedTcpBootId: String? = null
    override var lastError: String? = null
    override var savedAuthExpiry: String? = null

    override fun clear() {
        savedAuthExpiry = null
        paired = false
        lastConnectPort = null
        lastError = null
    }
}
