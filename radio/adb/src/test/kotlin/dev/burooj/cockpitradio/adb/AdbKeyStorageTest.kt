package dev.burooj.cockpitradio.adb

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AdbKeyStorageTest {
    @TempDir
    lateinit var tempDir: File

    private class InMemoryAesGcmCipher : AdbKeyCipher {
        private val key: SecretKey =
            KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

        override fun encrypt(plaintext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            return byteArrayOf(1, cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(plaintext)
        }

        override fun decrypt(ciphertext: ByteArray): ByteArray {
            val ivLen = ciphertext[1].toInt() and 0xFF
            val iv = ciphertext.copyOfRange(2, 2 + ivLen)
            val body = ciphertext.copyOfRange(2 + ivLen, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(body)
        }
    }

    @Test
    fun `missing key returns null and hasStoredKey is false`() {
        val file = File(tempDir, "adb_key.enc")
        val store = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())

        assertFalse(store.hasStoredKey())
        assertNull(store.readPrivateKeyPem())
        assertNull(store.lastError)
    }

    @Test
    fun `writes encrypted bytes and round trips private key PEM`() {
        val file = File(tempDir, "nested/adb_key.enc")
        val pem = "-----BEGIN PRIVATE KEY-----\nabc123\n-----END PRIVATE KEY-----\n".toByteArray()
        val store = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())

        store.writePrivateKeyPemAtomic(pem)

        assertTrue(store.hasStoredKey())
        val rawOnDisk = file.readBytes()
        assertFalse(String(rawOnDisk).contains("PRIVATE KEY"), "key must not be stored in plaintext")
        assertArrayEquals(pem, store.readPrivateKeyPem())
        assertFalse(File(file.parentFile, "${file.name}.tmp").exists(), "temp file must be cleaned up")
    }

    @Test
    fun `overwrite replaces previous key atomically`() {
        val file = File(tempDir, "adb_key.enc")
        val store = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())
        store.writePrivateKeyPemAtomic("first-key".toByteArray())
        store.writePrivateKeyPemAtomic("second-key".toByteArray())

        assertArrayEquals("second-key".toByteArray(), store.readPrivateKeyPem())
    }

    @Test
    fun `corrupted ciphertext throws and records lastError`() {
        val file = File(tempDir, "adb_key.enc")
        val store = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())
        store.writePrivateKeyPemAtomic("secret-pem".toByteArray())

        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0xFF).toByte()
        file.writeBytes(bytes)

        assertThrows(IllegalStateException::class.java) { store.readPrivateKeyPem() }
        assertNotNull(store.lastError)
    }

    @Test
    fun `clear removes stored key and resets error`() {
        val file = File(tempDir, "adb_key.enc")
        val store = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())
        store.writePrivateKeyPemAtomic("secret-pem".toByteArray())
        assertTrue(file.exists())

        store.clear()

        assertFalse(file.exists())
        assertFalse(store.hasStoredKey())
        assertNull(store.readPrivateKeyPem())
        assertNull(store.lastError)
    }

    @Test
    fun `clear fails loudly when the key cannot be deleted`() {
        // A directory with something in it cannot be deleted either.
        val file = File(tempDir, "adb_key.enc").apply { mkdirs() }
        File(file, "stuck").writeText("x")
        val store = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())

        assertThrows(IOException::class.java) { store.clear() }
    }

    @Test
    fun `different cipher cannot decrypt stored key`() {
        val file = File(tempDir, "adb_key.enc")
        val writer = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())
        writer.writePrivateKeyPemAtomic("secret-pem".toByteArray())

        val reader = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())
        assertThrows(IllegalStateException::class.java) { reader.readPrivateKeyPem() }
        assertEquals(true, reader.lastError?.isNotBlank())
    }

    @Test
    fun `loadOrCreateIdentity generates, persists and reloads the same RSA identity`() {
        val file = File(tempDir, "adb_key.enc")
        val cipher = InMemoryAesGcmCipher()
        val firstStore = SecureAdbKeyStore(FileAdbKeyBlobStore(file), cipher)
        val created = firstStore.loadOrCreateIdentity()
        assertTrue(firstStore.hasStoredKey())
        assertEquals("RSA", created.privateKey.algorithm)
        assertEquals("CN=Radio,O=Android,C=US", created.certificate.subjectX500Principal.name)

        val secondStore = SecureAdbKeyStore(FileAdbKeyBlobStore(file), cipher)
        val reloaded = secondStore.loadOrCreateIdentity()
        assertArrayEquals(created.privateKey.encoded, reloaded.privateKey.encoded)
        assertEquals(created.certificate.publicKey, reloaded.certificate.publicKey)
    }

    @Test
    fun `extracts RSA public key modulus and exponent directly from PKCS8 ASN1`() {
        val file = File(tempDir, "adb_key.enc")
        val store = SecureAdbKeyStore(FileAdbKeyBlobStore(file), InMemoryAesGcmCipher())
        val created = store.loadOrCreateIdentity()
        val info =
            org.bouncycastle.asn1.pkcs.PrivateKeyInfo
                .getInstance(created.privateKey.encoded)
        val asn1 =
            org.bouncycastle.asn1.pkcs.RSAPrivateKey
                .getInstance(info.parsePrivateKey())
        val pub = created.certificate.publicKey as java.security.interfaces.RSAPublicKey
        assertEquals(pub.modulus, asn1.modulus)
        assertEquals(pub.publicExponent, asn1.publicExponent)
    }
}
