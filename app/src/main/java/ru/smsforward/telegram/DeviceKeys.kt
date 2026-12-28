package ru.smsforward.telegram

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class DeviceKeys(databaseName: String) {
    private val provider = "AndroidKeyStore"
    private val encryption = "$databaseName-encryption-v1"
    private val deduplication = "$databaseName-deduplication-v1"
    private val store get() = KeyStore.getInstance(provider).apply { load(null) }

    fun initialize() {
        val keys = store
        if (!keys.containsAlias(encryption)) {
            val spec = KeyGenParameterSpec.Builder(
                encryption, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, provider).apply { init(spec) }.generateKey()
        }
        if (!keys.containsAlias(deduplication)) {
            val spec = KeyGenParameterSpec.Builder(
                deduplication, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            ).setKeySize(256).build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, provider)
                .apply { init(spec) }.generateKey()
        }
    }

    private fun key(alias: String): SecretKey =
        store.getKey(alias, null) as? SecretKey ?: throw IllegalStateException("Missing key")

    fun encrypt(value: String, purpose: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(encryption))
        require(cipher.iv.size == 12)
        cipher.updateAAD(purpose.toByteArray())
        return cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
    }

    fun decrypt(value: ByteArray, purpose: String): String {
        require(value.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(encryption), GCMParameterSpec(128, value, 0, 12))
        cipher.updateAAD(purpose.toByteArray())
        return cipher.doFinal(value, 12, value.size - 12).toString(Charsets.UTF_8)
    }

    fun fingerprint(value: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(key(deduplication)) }.doFinal(value)

    fun reset() {
        val keys = store
        keys.deleteEntry(encryption)
        keys.deleteEntry(deduplication)
    }
}
