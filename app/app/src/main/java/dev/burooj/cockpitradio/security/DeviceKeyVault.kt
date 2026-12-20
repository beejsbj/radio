package dev.burooj.cockpitradio.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Radio's one device key, kept encrypted under an AES key that lives in the Android keystore
 * (it never leaves the keystore, and the encrypted copy is excluded from backups).
 *
 * Provisioning is a one-time file drop: app/install-on-phone.sh writes the key into the app's private
 * files directory over ADB (`run-as`, debug builds only); [importProvisionedKey] moves it into the
 * vault and deletes the file. The key is never logged or shown.
 */
class DeviceKeyVault(private val context: Context) {
    // Disk and keystore work: call this class off the main thread.
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    @Volatile private var cached: String? = null

    fun key(): String? {
        cached?.let { return it }
        val stored = prefs.getString(PREF_CIPHERTEXT, null) ?: return null
        val iv = prefs.getString(PREF_IV, null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(stored, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull()?.also { cached = it }
    }

    fun hasKey(): Boolean = key() != null

    /** A local namespace derived from the encrypted record even when a previous app version wrote it. */
    internal fun pairingId(): String? = prefs.getString(PREF_CIPHERTEXT, null)?.let { encrypted ->
        java.security.MessageDigest.getInstance("SHA-256").digest(encrypted.encodeToByteArray()).toHexString()
    }

    fun store(key: String) {
        // Reinstalling the same key must not discard pending feedback.
        if (key == this.key()) return
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ciphertext = cipher.doFinal(key.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(PREF_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .putString(PREF_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .commit()
        cached = key
    }

    fun clear() {
        prefs.edit().clear().commit()
        cached = null
    }

    /** Moves a key dropped by install-on-phone.sh into the vault. True when one was imported. */
    fun importProvisionedKey(): Boolean = ProvisionedKey.import(
        File(context.filesDir, PROVISION_FILE),
        onError = { Log.w(TAG, "Couldn't store the provisioned key; the drop file stays for the next start.", it) },
        store = ::store,
    )

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "cockpit-radio-device-key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS = "device_key"
        const val PREF_CIPHERTEXT = "ciphertext"
        const val PREF_IV = "iv"
        const val PROVISION_FILE = "provision.key"
        const val TAG = "CockpitRadio"
    }
}
