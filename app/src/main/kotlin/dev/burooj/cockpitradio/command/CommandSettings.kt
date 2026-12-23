package dev.burooj.cockpitradio.command

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local settings for Command mode.
 *
 * - All decision providers are ON by default so a fresh install uses a decision model with no setting changed.
 * - Model service client key is encrypted with an Android Keystore AES-GCM key (provider keys never touch the phone).
 */
@Singleton
class CommandSettings
    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) {
        private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        private val _config = MutableStateFlow(loadConfig())
        val config: StateFlow<CommandConfig> = _config.asStateFlow()

        fun current(): CommandConfig = _config.value

        fun setKeepScreenTextOffHosted(enabled: Boolean) {
            prefs.edit { putBoolean(KEY_SCREEN_PRIVACY, enabled) }
            refresh()
        }

        fun setProviderEnabled(
            providerId: String,
            enabled: Boolean,
        ) {
            val current = current().enabledProviders.toMutableSet()
            if (enabled) current += providerId else current -= providerId
            prefs.edit { putStringSet(KEY_ENABLED_PROVIDERS, current) }
            refresh()
        }

        fun setEnabledProviders(ids: Set<String>) {
            prefs.edit { putStringSet(KEY_ENABLED_PROVIDERS, ids) }
            refresh()
        }

        fun setModelServiceUrl(url: String) {
            val clean = url.trim().ifBlank { CommandConfig.DEFAULT_MODEL_SERVICE_URL }
            prefs.edit { putString(KEY_MODEL_SERVICE_URL, clean) }
            refresh()
        }

        fun setModelServiceKey(rawKey: String) {
            val clean = rawKey.trim()
            if (clean.isEmpty()) {
                prefs.edit {
                    remove(KEY_MODEL_SERVICE_KEY_ENC)
                    remove(KEY_MODEL_SERVICE_KEY_IV)
                }
            } else {
                val encrypted = encryptKey(clean)
                if (encrypted != null) {
                    prefs.edit {
                        putString(KEY_MODEL_SERVICE_KEY_ENC, encrypted.first)
                        putString(KEY_MODEL_SERVICE_KEY_IV, encrypted.second)
                    }
                }
            }
            refresh()
        }

        fun setOllamaUrl(url: String) {
            val clean = url.trim().ifBlank { CommandConfig.DEFAULT_OLLAMA_URL }
            prefs.edit { putString(KEY_OLLAMA_URL, clean) }
            refresh()
        }

        fun setOllamaModel(model: String) {
            val clean = model.trim().ifBlank { CommandConfig.DEFAULT_OLLAMA_MODEL }
            prefs.edit { putString(KEY_OLLAMA_MODEL, clean) }
            refresh()
        }

        private fun refresh() {
            _config.value = loadConfig()
        }

        private fun loadConfig(): CommandConfig {
            val savedProviders = prefs.getStringSet(KEY_ENABLED_PROVIDERS, null)
            val enabled =
                if (savedProviders == null) {
                    ProviderIds.DEFAULT_ORDER.toSet()
                } else {
                    savedProviders.toSet()
                }
            return CommandConfig(
                modelServiceUrl = prefs.getString(KEY_MODEL_SERVICE_URL, null) ?: CommandConfig.DEFAULT_MODEL_SERVICE_URL,
                modelServiceKey = decryptKey().orEmpty(),
                ollamaUrl = prefs.getString(KEY_OLLAMA_URL, null) ?: CommandConfig.DEFAULT_OLLAMA_URL,
                ollamaModel = prefs.getString(KEY_OLLAMA_MODEL, null) ?: CommandConfig.DEFAULT_OLLAMA_MODEL,
                keepScreenTextOffHosted = prefs.getBoolean(KEY_SCREEN_PRIVACY, false),
                enabledProviders = enabled,
            )
        }

        private fun getOrCreateKey(): SecretKey? =
            runCatching {
                val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
                (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                    val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
                    kg.init(
                        KeyGenParameterSpec
                            .Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build(),
                    )
                    kg.generateKey()
                }
            }.getOrNull()

        private fun encryptKey(plain: String): Pair<String, String>? =
            runCatching {
                val key = getOrCreateKey() ?: return null
                val cipher = Cipher.getInstance(CIPHER_MODE)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                val iv = cipher.iv
                Base64.encodeToString(ct, Base64.NO_WRAP) to Base64.encodeToString(iv, Base64.NO_WRAP)
            }.getOrNull()

        private fun decryptKey(): String? =
            runCatching {
                val enc = prefs.getString(KEY_MODEL_SERVICE_KEY_ENC, null) ?: return null
                val ivB64 = prefs.getString(KEY_MODEL_SERVICE_KEY_IV, null) ?: return null
                val key = getOrCreateKey() ?: return null
                val cipher = Cipher.getInstance(CIPHER_MODE)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
                String(cipher.doFinal(Base64.decode(enc, Base64.NO_WRAP)), Charsets.UTF_8)
            }.getOrNull()

        private companion object {
            const val PREFS_NAME = "radio_command_prefs"
            const val KEY_SCREEN_PRIVACY = "keep_screen_text_off_hosted"
            const val KEY_ENABLED_PROVIDERS = "enabled_providers"
            const val KEY_MODEL_SERVICE_URL = "model_service_url"
            const val KEY_MODEL_SERVICE_KEY_ENC = "model_service_key_enc"
            const val KEY_MODEL_SERVICE_KEY_IV = "model_service_key_iv"
            const val KEY_OLLAMA_URL = "ollama_url"
            const val KEY_OLLAMA_MODEL = "ollama_model"
            const val KEYSTORE = "AndroidKeyStore"
            const val KEY_ALIAS = "radio_command_model_key"
            const val CIPHER_MODE = "AES/GCM/NoPadding"
        }
    }
