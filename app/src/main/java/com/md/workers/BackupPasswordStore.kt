package com.md.workers

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores the password used for the encrypted backup zips.
 *
 * The password lives in EncryptedSharedPreferences (backed by the Android Keystore), so it
 * survives normal app usage but NOT a reinstall — after reinstalling, the user re-enters the
 * password they remember before restoring from encrypted zips. Losing the password makes
 * encrypted backups unrecoverable; the settings UI warns about this.
 */
object BackupPasswordStore {
    private const val PREFS_FILE = "encrypted_backup_password_prefs"
    private const val KEY_PASSWORD = "backup_password"

    private fun prefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context.applicationContext,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /** Returns the stored password, or null if none has been set. */
    fun getPassword(context: Context): String? {
        return try {
            prefs(context).getString(KEY_PASSWORD, null)?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            // Keystore/prefs corruption (e.g. after a device restore). Treat as unset.
            e.printStackTrace()
            null
        }
    }

    fun setPassword(context: Context, password: String): Boolean {
        return try {
            prefs(context).edit().putString(KEY_PASSWORD, password).apply()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun clearPassword(context: Context) {
        try {
            prefs(context).edit().remove(KEY_PASSWORD).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun isPasswordSet(context: Context): Boolean = getPassword(context) != null
}
