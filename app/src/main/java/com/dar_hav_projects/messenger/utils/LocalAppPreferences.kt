package com.dar_hav_projects.messenger.utils

import android.content.Context
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class LocalAppPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("local_app_preferences", Context.MODE_PRIVATE)

    fun retentionDays(): Int = preferences.getInt(KEY_RETENTION_DAYS, 0)

    fun setRetentionDays(days: Int) {
        preferences.edit().putInt(KEY_RETENTION_DAYS, days).apply()
    }

    fun hasPin(): Boolean = preferences.contains(KEY_PIN_HASH) && preferences.contains(KEY_PIN_SALT)

    fun setPin(pin: CharArray) {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val hash = try {
            derivePinHash(pin, salt)
        } finally {
            pin.fill('\u0000')
        }
        preferences.edit()
            .putString(KEY_PIN_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(KEY_PIN_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
            .apply()
    }

    fun removePin() {
        preferences.edit().remove(KEY_PIN_SALT).remove(KEY_PIN_HASH).apply()
    }

    fun verifyPin(pin: CharArray): Boolean {
        return try {
            val saltString = preferences.getString(KEY_PIN_SALT, null) ?: return false
            val expectedString = preferences.getString(KEY_PIN_HASH, null) ?: return false
            val salt = Base64.decode(saltString, Base64.NO_WRAP)
            val expected = Base64.decode(expectedString, Base64.NO_WRAP)
            MessageDigest.isEqual(expected, derivePinHash(pin, salt))
        } finally {
            pin.fill('\u0000')
        }
    }

    private fun derivePinHash(pin: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin, salt, PIN_HASH_ITERATIONS, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
                .generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_PIN_SALT = "pin_salt"
        private const val PIN_HASH_ITERATIONS = 180_000
    }
}
