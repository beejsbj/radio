package dev.burooj.cockpitradio.termux

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stores Radio's Termux SSH private key encrypted at rest with an AES-256-GCM key held in
 * Android Keystore under `noBackupFilesDir`. The private key is never logged or exported.
 */
@Singleton
class AndroidTermuxKeyStore
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : TermuxKeyStore {
        private val dir = File(context.noBackupFilesDir, STORAGE_DIR)
        private val privateKeyFile = File(dir, PRIVATE_KEY_FILE)
        private val publicKeyFile = File(dir, PUBLIC_KEY_FILE)
        private val pinnedHostsFile = File(dir, PINNED_HOSTS_FILE)
        private val fileLock = Any()

        override fun loadPrivateKeyOpenSsh(): ByteArray? =
            synchronized(fileLock) {
                if (!privateKeyFile.isFile) return null
                // Propagate read/decryption errors instead of returning null, so a transient failure
                // never causes loadOrCreateKeyPair() to overwrite a working SSH identity.
                decrypt(privateKeyFile.readBytes())
            }

        override fun loadPublicKeyOpenSsh(): String? =
            synchronized(fileLock) {
                if (!publicKeyFile.isFile) return null
                return publicKeyFile.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            }

        override fun saveKeyPair(
            privateKeyOpenSsh: ByteArray,
            publicKeyOpenSsh: String,
        ) {
            synchronized(fileLock) {
                ensureDir()
                val encrypted = encrypt(privateKeyOpenSsh)
                writeAtomic(privateKeyFile, encrypted)
                writeAtomic(publicKeyFile, "${publicKeyOpenSsh.trim()}\n".toByteArray(Charsets.UTF_8))
            }
        }

        override fun loadPinnedHostKey(hostId: String): TermuxPinnedHostKey? =
            synchronized(fileLock) {
                if (!pinnedHostsFile.isFile) return null
                val props = loadProps()
                val type = props.getProperty("$hostId.type") ?: return null
                val key = props.getProperty("$hostId.key") ?: return null
                val fp = props.getProperty("$hostId.fp") ?: return null
                TermuxPinnedHostKey(type = type, encodedKeyBase64 = key, fingerprintSha256 = fp)
            }

        override fun savePinnedHostKey(
            hostId: String,
            key: TermuxPinnedHostKey,
        ) {
            synchronized(fileLock) {
                ensureDir()
                val props = loadProps()
                props.setProperty("$hostId.type", key.type)
                props.setProperty("$hostId.key", key.encodedKeyBase64)
                props.setProperty("$hostId.fp", key.fingerprintSha256)
                val out = java.io.ByteArrayOutputStream()
                props.store(out, "Radio pinned Termux SSH host keys")
                writeAtomic(pinnedHostsFile, out.toByteArray())
            }
        }

        private fun loadProps(): Properties {
            val props = Properties()
            if (pinnedHostsFile.isFile) {
                pinnedHostsFile.inputStream().use { props.load(it) }
            }
            return props
        }

        private fun ensureDir() {
            if (!dir.exists()) {
                dir.mkdirs()
                restrictToOwner(dir)
            }
        }

        private fun writeAtomic(
            target: File,
            bytes: ByteArray,
        ) {
            val tmp = File(dir, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            restrictToOwner(tmp)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                restrictToOwner(target)
                tmp.delete()
            }
        }

        private fun restrictToOwner(file: File) {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
            if (file.isDirectory) {
                file.setExecutable(false, false)
                file.setExecutable(true, true)
            }
        }

        private fun encrypt(plaintext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateMasterKey())
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)
            return ByteBuffer
                .allocate(Int.SIZE_BYTES + iv.size + ciphertext.size)
                .putInt(iv.size)
                .put(iv)
                .put(ciphertext)
                .array()
        }

        private fun decrypt(blob: ByteArray): ByteArray {
            val buf = ByteBuffer.wrap(blob)
            val ivLen = buf.int
            require(ivLen in MIN_IV_BYTES..MAX_IV_BYTES && buf.remaining() > ivLen) {
                "Corrupt encrypted key blob"
            }
            val iv = ByteArray(ivLen)
            buf.get(iv)
            val ciphertext = ByteArray(buf.remaining())
            buf.get(ciphertext)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateMasterKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(ciphertext)
        }

        private fun getOrCreateMasterKey(): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec =
                KeyGenParameterSpec
                    .Builder(
                        MASTER_KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(AES_KEY_BITS)
                    .build()
            generator.init(spec)
            return generator.generateKey()
        }

        private companion object {
            const val ANDROID_KEYSTORE = "AndroidKeyStore"
            const val MASTER_KEY_ALIAS = "radio_termux_ssh_master_key"
            const val TRANSFORMATION = "AES/GCM/NoPadding"
            const val AES_KEY_BITS = 256
            const val GCM_TAG_BITS = 128
            const val MIN_IV_BYTES = 12
            const val MAX_IV_BYTES = 16
            const val STORAGE_DIR = "termux_ssh"
            const val PRIVATE_KEY_FILE = "id_ed25519.enc"
            const val PUBLIC_KEY_FILE = "id_ed25519.pub"
            const val PINNED_HOSTS_FILE = "pinned_hosts.properties"
        }
    }
