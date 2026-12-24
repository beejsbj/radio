package dev.burooj.cockpitradio.adb

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface AdbKeyCipher {
    fun encrypt(plaintext: ByteArray): ByteArray

    fun decrypt(ciphertext: ByteArray): ByteArray
}

interface AdbKeyBlobStore {
    fun read(): ByteArray?

    fun write(bytes: ByteArray)

    fun clear()
}

data class AdbIdentity(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
)

/**
 * Stores Radio's ADB RSA private key (PKCS#8 DER bytes) encrypted via [cipher] into [blobStore].
 * The self-signed X.509 certificate is derived on demand from the persisted private key.
 */
class SecureAdbKeyStore(
    private val blobStore: AdbKeyBlobStore,
    private val cipher: AdbKeyCipher,
) {
    private val lock = Any()

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var cachedIdentity: AdbIdentity? = null

    /** [lastError], after trying again: the Keystore can fail for a moment, as it does early after boot. */
    fun currentError(): String? {
        if (lastError != null) runCatching { loadOrCreateIdentity() }
        return lastError
    }

    fun hasStoredKey(): Boolean = synchronized(lock) { blobStore.read() != null }

    fun readPrivateKeyPem(): ByteArray? =
        synchronized(lock) {
            val encrypted = blobStore.read() ?: return null
            return try {
                val decrypted = cipher.decrypt(encrypted)
                lastError = null
                decrypted
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                throw IllegalStateException("Failed to decrypt stored ADB private key: $lastError", e)
            }
        }

    fun writePrivateKeyPemAtomic(privateKeyPem: ByteArray) {
        synchronized(lock) {
            val encrypted = cipher.encrypt(privateKeyPem)
            blobStore.write(encrypted)
            cachedIdentity = null
            lastError = null
        }
    }

    fun loadOrCreateIdentity(): AdbIdentity =
        synchronized(lock) {
            cachedIdentity?.let { return it }
            val existing = readPrivateKeyPem()
            val keyPair =
                if (existing != null) {
                    decodeRsaKeyPair(existing)
                } else {
                    val generated = generateRsaKeyPair()
                    writePrivateKeyPemAtomic(generated.private.encoded)
                    generated
                }
            val cert = generateSelfSignedCertificate(keyPair)
            return AdbIdentity(keyPair.private, cert).also {
                cachedIdentity = it
                lastError = null
            }
        }

    fun clear() {
        synchronized(lock) {
            blobStore.clear()
            cachedIdentity = null
            lastError = null
        }
    }

    private fun generateRsaKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(KEY_SIZE_BITS)
        return generator.generateKeyPair()
    }

    private fun decodeRsaKeyPair(pkcs8Bytes: ByteArray): KeyPair {
        val keyFactory = KeyFactory.getInstance("RSA")
        val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
        // Android's Conscrypt may return a non-CRT RSAPrivateKey instance; read modulus/exponent
        // directly from the PKCS#8 ASN.1 payload so existing stored keys reload on every runtime.
        val publicSpec =
            (privateKey as? RSAPrivateCrtKey)?.let {
                RSAPublicKeySpec(it.modulus, it.publicExponent)
            } ?: run {
                val info = PrivateKeyInfo.getInstance(pkcs8Bytes)
                val asn1 =
                    org.bouncycastle.asn1.pkcs.RSAPrivateKey
                        .getInstance(info.parsePrivateKey())
                RSAPublicKeySpec(asn1.modulus, asn1.publicExponent)
            }
        val publicKey = keyFactory.generatePublic(publicSpec)
        return KeyPair(publicKey, privateKey)
    }

    private fun generateSelfSignedCertificate(keyPair: KeyPair): X509Certificate {
        val subject = X500Name("C=US, O=Android, CN=Radio")
        val now = System.currentTimeMillis()
        val notBefore = Date(now - CERT_BACKDATE_MS)
        val notAfter = Date(now + CERT_VALIDITY_MS)
        val builder =
            JcaX509v3CertificateBuilder(
                subject,
                BigInteger.ONE,
                notBefore,
                notAfter,
                subject,
                keyPair.public,
            )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }

    private companion object {
        const val KEY_SIZE_BITS = 2048
        const val CERT_BACKDATE_MS = 24L * 60 * 60 * 1000
        const val CERT_VALIDITY_MS = 10L * 365 * 24 * 60 * 60 * 1000
    }
}

/**
 * Stores the encrypted ADB key blob under the app's no-backup directory using atomic rename.
 */
class FileAdbKeyBlobStore(
    private val targetFile: File,
) : AdbKeyBlobStore {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "$STORAGE_DIR/$KEY_FILE_NAME"))

    override fun read(): ByteArray? {
        if (!targetFile.isFile) return null
        return targetFile.readBytes()
    }

    override fun write(bytes: ByteArray) {
        val parent = targetFile.parentFile ?: throw IOException("No parent directory for ${targetFile.path}")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create ADB key directory ${parent.path}")
        }
        val tmp = File(parent, "${targetFile.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(targetFile)) {
            if (targetFile.exists() && !targetFile.delete()) {
                tmp.delete()
                throw IOException("Could not replace existing ADB key file ${targetFile.path}")
            }
            if (!tmp.renameTo(targetFile)) {
                tmp.delete()
                throw IOException("Could not move ADB key file into place at ${targetFile.path}")
            }
        }
    }

    override fun clear() {
        val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
        for (file in listOf(targetFile, tmp)) {
            if (file.exists() && !file.delete()) throw IOException("Could not delete ${file.name}")
        }
    }

    private companion object {
        const val STORAGE_DIR = "radio_adb"
        const val KEY_FILE_NAME = "adb_key.enc"
    }
}

/**
 * AES-256-GCM cipher backed by an Android Keystore key so the ADB private key never hits disk in plaintext.
 * Format: [1 byte version=1][1 byte ivLength][iv][ciphertext + GCM tag].
 */
class AndroidKeystoreAdbKeyCipher(
    private val alias: String = DEFAULT_KEY_ALIAS,
) : AdbKeyCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plaintext)
        val out = ByteArray(2 + iv.size + body.size)
        out[0] = FORMAT_VERSION
        out[1] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 2, iv.size)
        System.arraycopy(body, 0, out, 2 + iv.size, body.size)
        return out
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size > 2) { "Encrypted ADB key blob is too short" }
        val version = ciphertext[0]
        require(version == FORMAT_VERSION) { "Unsupported ADB key blob version: $version" }
        val ivLen = ciphertext[1].toInt() and 0xFF
        require(ivLen in MIN_IV_BYTES..MAX_IV_BYTES && ciphertext.size > 2 + ivLen) {
            "Invalid IV length in encrypted ADB key blob: $ivLen"
        }
        val iv = ciphertext.copyOfRange(2, 2 + ivLen)
        val body = ciphertext.copyOfRange(2 + ivLen, ciphertext.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(body)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec
                .Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(KEY_SIZE_BITS)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "dev.burooj.cockpitradio.adb.key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val GCM_TAG_BITS = 128
        private const val FORMAT_VERSION: Byte = 1
        private const val MIN_IV_BYTES = 12
        private const val MAX_IV_BYTES = 16
    }
}
