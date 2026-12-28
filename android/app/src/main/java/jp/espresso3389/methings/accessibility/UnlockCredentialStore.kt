package jp.espresso3389.methings.accessibility

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class UnlockKind(val id: String) {
    NONE("none"),
    SWIPE_ONLY("swipe_only"),
    PIN("pin"),
    PASSWORD("password");

    companion object {
        fun fromId(id: String?): UnlockKind =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: NONE
    }
}

data class UnlockCredentialStatus(
    val configured: Boolean,
    val kind: UnlockKind,
)

/**
 * Stores local screen-unlock credentials encrypted with an Android Keystore AES-256-GCM key.
 * Plaintext secrets are never exposed over HTTP/MCP APIs; they are only decrypted in-process
 * during an explicitly authorized zero-argument `ui_unlock` call.
 */
class UnlockCredentialStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun status(): UnlockCredentialStatus {
        val kind = UnlockKind.fromId(prefs.getString(KEY_KIND, UnlockKind.NONE.id))
        val configured = when (kind) {
            UnlockKind.NONE -> false
            UnlockKind.SWIPE_ONLY -> true
            UnlockKind.PIN, UnlockKind.PASSWORD ->
                !prefs.getString(KEY_CIPHERTEXT, null).isNullOrBlank() &&
                    !prefs.getString(KEY_IV, null).isNullOrBlank()
        }
        return UnlockCredentialStatus(
            configured = configured,
            kind = if (configured) kind else UnlockKind.NONE,
        )
    }

    fun saveSwipeOnly() {
        prefs.edit()
            .putString(KEY_KIND, UnlockKind.SWIPE_ONLY.id)
            .remove(KEY_CIPHERTEXT)
            .remove(KEY_IV)
            .apply()
    }

    fun saveSecret(kind: UnlockKind, secret: String) {
        require(kind == UnlockKind.PIN || kind == UnlockKind.PASSWORD) {
            "Secret only valid for PIN or PASSWORD unlock kinds"
        }
        val trimmed = secret.trim()
        require(trimmed.isNotEmpty()) { "Unlock secret must not be empty" }
        if (kind == UnlockKind.PIN) {
            require(trimmed.all { it.isDigit() } && trimmed.length in 4..16) {
                "PIN must be 4 to 16 digits"
            }
        } else {
            require(trimmed.length <= 128) { "Password is too long" }
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))

        prefs.edit()
            .putString(KEY_KIND, kind.id)
            .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
            .putString(KEY_CIPHERTEXT, Base64.encodeToString(ct, Base64.NO_WRAP))
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /**
     * Decrypts and passes the credential to [block] inside a short-lived scope.
     * Returns null if no credential is configured or decryption fails.
     */
    internal suspend fun <T> withDecryptedCredential(block: suspend (UnlockKind, CharArray?) -> T): T? {
        val st = status()
        if (!st.configured) return null
        if (st.kind == UnlockKind.SWIPE_ONLY) {
            return block(UnlockKind.SWIPE_ONLY, null)
        }
        val ivB64 = prefs.getString(KEY_IV, null) ?: return null
        val ctB64 = prefs.getString(KEY_CIPHERTEXT, null) ?: return null
        val key = getExistingSecretKey() ?: return null
        val bytes = runCatching {
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.doFinal(ct)
        }.getOrNull() ?: return null

        val chars = String(bytes, Charsets.UTF_8).toCharArray()
        bytes.fill(0)
        return try {
            block(st.kind, chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun getExistingSecretKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        ks.getKey(KEY_ALIAS, null) as? SecretKey
    }.getOrNull()

    private fun getOrCreateSecretKey(): SecretKey {
        getExistingSecretKey()?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "methings_unlock_vault"
        private const val KEY_KIND = "kind"
        private const val KEY_IV = "iv"
        private const val KEY_CIPHERTEXT = "ciphertext"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "methings_local_unlock_aes_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
