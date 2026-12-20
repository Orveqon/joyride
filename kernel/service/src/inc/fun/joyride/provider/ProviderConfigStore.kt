package inc.`fun`.joyride.provider

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.BLOCK_MODE_GCM
import android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypted provider credentials. Keys never leave the device; AndroidKeyStore wraps the AES-GCM key. */
class ProviderConfigStore(context: Context) {
    companion object {
        private const val PREFS = "provider_config"
        private const val ENTRY = "config"
        private const val ALIAS = "joyride.provider"
        private const val IV_BYTES = 12
        const val DEFAULT_THINKING_LEVEL = "minimal"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val isConfigured: Boolean
        get() = load()?.configured == true

    fun load(): ProviderConfig? {
        val encoded = prefs.getString(ENTRY, null) ?: return null
        return runCatching {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            require(bytes.size > IV_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOf(IV_BYTES)))
            val loaded = ProviderConfig.fromJson(JSONObject(String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))))
            // Early builds defaulted gemini-live-1 to "low"; minimal calls tools directly without long narration loops.
            if (loaded.provider == "gemini" && loaded.model == ProviderConfig.DEFAULT_MODEL && loaded.thinkingLevel == "low") {
                loaded.copy(thinkingLevel = "minimal")
            } else loaded
        }.getOrNull()
    }

    fun save(config: ProviderConfig): Boolean = runCatching {
        require(config.configured) { "Provider, model and API key are required." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(config.toJson().toString().toByteArray(Charsets.UTF_8))
        prefs.edit().putString(ENTRY, Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
    }.getOrDefault(false)

    fun clear() {
        prefs.edit().remove(ENTRY).commit()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
        }
    }

    private fun key(): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                .setBlockModes(BLOCK_MODE_GCM)
                .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }
}
