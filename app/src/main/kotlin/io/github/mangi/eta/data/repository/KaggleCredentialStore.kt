package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Kaggle (direct) secrets, encrypted with a non-exportable AES-GCM key held in AndroidKeyStore.
 *
 * - The long-lived Kaggle API token (KGAT_...) the user enters in the provider settings.
 * - The short-lived model proxy token minted from it (cached so a restart does not re-mint).
 *
 * The provider row in the database only keeps [SENTINEL]; the token itself never leaves this store
 * except in memory for a request.
 */
internal object KaggleCredentialStore {
    /** Stored in the provider's API key column instead of the real Kaggle API token. */
    const val SENTINEL = "keystore:kaggle"

    @Volatile private var directory: File? = null

    fun init(context: Context) {
        directory = File(context.applicationContext.filesDir, DIRECTORY).apply { mkdirs() }
    }

    val isInitialized: Boolean get() = directory != null

    @Synchronized
    fun apiToken(): String? = decrypt(API_TOKEN_FILE)?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setApiToken(token: String) {
        val normalized = token.trim()
        if (normalized.isBlank()) {
            clear()
            return
        }
        if (normalized == apiToken()) return
        encrypt(API_TOKEN_FILE, normalized)
        // A new Kaggle API token invalidates the proxy token minted from the previous one.
        file(PROXY_TOKEN_FILE)?.delete()
    }

    @Synchronized
    fun proxyToken(): String? = decrypt(PROXY_TOKEN_FILE)

    @Synchronized
    fun setProxyToken(serialized: String) = encrypt(PROXY_TOKEN_FILE, serialized)

    @Synchronized
    fun clearProxyToken() {
        file(PROXY_TOKEN_FILE)?.delete()
    }

    @Synchronized
    fun clear() {
        file(API_TOKEN_FILE)?.delete()
        file(PROXY_TOKEN_FILE)?.delete()
    }

    private fun file(name: String): File? = directory?.let { File(it, name) }

    private fun decrypt(name: String): String? {
        val target = file(name) ?: return null
        if (!target.isFile) return null
        return runCatching {
            val payload = Base64.decode(target.readText(), Base64.NO_WRAP)
            require(payload.size > GCM_IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES))
            cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun encrypt(name: String, plaintext: String) {
        val target = checkNotNull(file(name)) { "Kaggle credential store is not initialized" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val payload = cipher.iv + cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val temp = File(target.parentFile, "$name.tmp")
        temp.writeText(Base64.encodeToString(payload, Base64.NO_WRAP))
        check(temp.renameTo(target)) { "Kaggle credential could not be saved" }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    private const val DIRECTORY = "kaggle_direct"
    private const val API_TOKEN_FILE = "api_token.enc"
    private const val PROXY_TOKEN_FILE = "proxy_token.enc"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "eta_kaggle_direct_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
}
