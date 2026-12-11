package io.github.kimlca.intercomunlock.wear

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.credentialsDataStore: DataStore<Preferences> by preferencesDataStore(name = "credentials")

/**
 * Stores [WatchCredentials] in DataStore, encrypted with an AES-256-GCM key that lives in the
 * Android Keystore and never leaves it. One encrypted JSON blob, so a save is atomic.
 */
class EncryptedCredentialStore(
    context: Context,
    private val onError: (String) -> Unit = {},
) : CredentialStore {
    private val dataStore = context.applicationContext.credentialsDataStore
    private val blobKey = stringPreferencesKey("blob")

    override suspend fun load(): WatchCredentials? {
        val blob = dataStore.data.first()[blobKey] ?: return null
        return try {
            val plain = KeystoreCipher.decrypt(Base64.decode(blob, Base64.NO_WRAP))
            WearProtocol.decode(WatchCredentials.serializer(), plain)
        } catch (e: Exception) {
            // Key gone (e.g. app data restored elsewhere) or corrupt blob: treat as not paired.
            onError("Gespeicherte Kopplung nicht lesbar: ${e.javaClass.simpleName}")
            null
        }
    }

    override suspend fun save(credentials: WatchCredentials) {
        val plain = WearProtocol.encode(WatchCredentials.serializer(), credentials)
        val blob = Base64.encodeToString(KeystoreCipher.encrypt(plain), Base64.NO_WRAP)
        dataStore.edit { it[blobKey] = blob }
    }

    override suspend fun clear() {
        dataStore.edit { it.remove(blobKey) }
    }
}

/** AES-256-GCM with a non-exportable Android Keystore key. Output: [ivLength][iv][ciphertext+tag]. */
internal object KeystoreCipher {
    private const val KEY_ALIAS = "intercom_unlock_credentials"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    @Synchronized
    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        return byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(plain)
    }

    fun decrypt(data: ByteArray): ByteArray {
        val ivLength = data[0].toInt()
        val iv = data.copyOfRange(1, 1 + ivLength)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(data, 1 + ivLength, data.size - 1 - ivLength)
    }
}
