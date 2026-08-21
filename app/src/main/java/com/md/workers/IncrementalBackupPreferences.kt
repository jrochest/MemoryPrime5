package com.md.workers

import android.content.Context
import android.net.Uri
import java.net.URLDecoder

object IncrementalBackupPreferences {


    data class BackupLocation(
        val requestCode: Int,
        val locationKey: String,
        val labelForUi: String,
        val id: Int
    )

    data class EncryptedBackupLocation(
        val requestCode: Int,
        val locationKey: String,
        val labelForUi: String,
        val id: Int
    )

    const val REQUEST_CODE_FOR_LOCATION_1 = 169
    const val REQUEST_CODE_FOR_LOCATION_2 = 170
    const val REQUEST_CODE_FOR_LOCATION_3 = 171
    const val REQUEST_CODE_FOR_LOCATION_4 = 172

    // Encrypted backup locations: 5 slots
    const val REQUEST_CODE_FOR_ENCRYPTED_LOCATION = 173
    const val REQUEST_CODE_FOR_ENCRYPTED_LOCATION_2 = 174
    const val REQUEST_CODE_FOR_ENCRYPTED_LOCATION_3 = 175
    const val REQUEST_CODE_FOR_ENCRYPTED_LOCATION_4 = 176
    const val REQUEST_CODE_FOR_ENCRYPTED_LOCATION_5 = 177

    const val ENCRYPTED_BACKUP_LOCATION_KEY = "encrypted_backup_location_key"
    const val ENCRYPTED_BACKUP_LOCATION_KEY_2 = "encrypted_backup_location_key_2"
    const val ENCRYPTED_BACKUP_LOCATION_KEY_3 = "encrypted_backup_location_key_3"
    const val ENCRYPTED_BACKUP_LOCATION_KEY_4 = "encrypted_backup_location_key_4"
    const val ENCRYPTED_BACKUP_LOCATION_KEY_5 = "encrypted_backup_location_key_5"

    const val BACKUP_LOCATION_KEY_1 = "backup_location_key"
    const val BACKUP_LOCATION_KEY_2 = "backup_location_key_2"
    const val BACKUP_LOCATION_KEY_3 = "backup_location_key_3b"
    const val BACKUP_LOCATION_KEY_4 = "backup_location_key_4"

    const val BACKUP_LOCATION_FILE = "incremental_backup_locations_prefs"

    val requestCodeToKey = mapOf(
        REQUEST_CODE_FOR_LOCATION_1 to BACKUP_LOCATION_KEY_1,
        REQUEST_CODE_FOR_LOCATION_2 to BACKUP_LOCATION_KEY_2,
        REQUEST_CODE_FOR_LOCATION_3 to BACKUP_LOCATION_KEY_3,
        REQUEST_CODE_FOR_LOCATION_4 to BACKUP_LOCATION_KEY_4
    )

    /** Maps encrypted backup request codes to their location keys. */
    val encryptedRequestCodeToKey = mapOf(
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION to ENCRYPTED_BACKUP_LOCATION_KEY,
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION_2 to ENCRYPTED_BACKUP_LOCATION_KEY_2,
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION_3 to ENCRYPTED_BACKUP_LOCATION_KEY_3,
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION_4 to ENCRYPTED_BACKUP_LOCATION_KEY_4,
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION_5 to ENCRYPTED_BACKUP_LOCATION_KEY_5,
    )

    val location1 = BackupLocation(
        REQUEST_CODE_FOR_LOCATION_1, BACKUP_LOCATION_KEY_1, "Backup location 1", 1
    )
    val location2 = BackupLocation(
        REQUEST_CODE_FOR_LOCATION_2, BACKUP_LOCATION_KEY_2, "Backup location 2", 2
    )
    val location3 = BackupLocation(
        REQUEST_CODE_FOR_LOCATION_3, BACKUP_LOCATION_KEY_3, "Backup location 3", 3
    )
    val location4 = BackupLocation(
        REQUEST_CODE_FOR_LOCATION_4, BACKUP_LOCATION_KEY_4, "Backup location 4", 4
    )

    val encryptedLocation1 = EncryptedBackupLocation(
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION,
        ENCRYPTED_BACKUP_LOCATION_KEY, "Encrypted backup 1", 1
    )
    val encryptedLocation2 = EncryptedBackupLocation(
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION_2,
        ENCRYPTED_BACKUP_LOCATION_KEY_2, "Encrypted backup 2", 2
    )
    val encryptedLocation3 = EncryptedBackupLocation(
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION_3,
        ENCRYPTED_BACKUP_LOCATION_KEY_3, "Encrypted backup 3", 3
    )
    val encryptedLocation4 = EncryptedBackupLocation(
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION_4,
        ENCRYPTED_BACKUP_LOCATION_KEY_4, "Encrypted backup 4", 4
    )
    val encryptedLocation5 = EncryptedBackupLocation(
        REQUEST_CODE_FOR_ENCRYPTED_LOCATION_5,
        ENCRYPTED_BACKUP_LOCATION_KEY_5, "Encrypted backup 5", 5
    )

    val allEncryptedLocations = listOf(
        encryptedLocation1, encryptedLocation2, encryptedLocation3,
        encryptedLocation4, encryptedLocation5
    )


    fun getBackupLocationsFromPrefs(context: Context): MutableMap<String, Uri> {
        val sharedPref = context.getSharedPreferences(BACKUP_LOCATION_FILE, Context.MODE_PRIVATE)

        val backupLocations = mutableMapOf<String, Uri>()

        listOf(location1, location2, location3, location4).forEach { loc ->
            sharedPref.getString(loc.locationKey, null)?.let { uriString ->
                backupLocations[loc.locationKey] = Uri.parse(uriString)
            }
        }
        return backupLocations
    }

    /** Returns all configured encrypted backup locations as a map of locationKey → URI. */
    fun getEncryptedBackupLocationsFromPrefs(context: Context): Map<String, Uri> {
        val sharedPref = context.getSharedPreferences(BACKUP_LOCATION_FILE, Context.MODE_PRIVATE)
        val locations = mutableMapOf<String, Uri>()
        for (loc in allEncryptedLocations) {
            sharedPref.getString(loc.locationKey, null)?.let { uriString ->
                locations[loc.locationKey] = Uri.parse(uriString)
            }
        }
        return locations
    }

    /**
     * Human-readable name for a stored SAF tree URI, for display in settings.
     * Turns e.g. "content://com.android.externalstorage.documents/tree/primary%3ABackups%2FMemPrime"
     * into "Internal storage/Backups/MemPrime".
     */
    fun displayName(uriString: String): String {
        return try {
            val decoded = URLDecoder.decode(uriString, "UTF-8")
            // The path after "tree/" is "<volume>:<relative path>".
            val treePath = decoded.substringAfterLast("/tree/")
            val volume = treePath.substringBefore(":", missingDelimiterValue = "")
            val relativePath = treePath.substringAfter(":", missingDelimiterValue = treePath)
            val volumeLabel = when {
                volume == "primary" -> "Internal storage"
                volume.isBlank() -> ""
                else -> volume // e.g. an SD card / USB drive volume id like "1D04-3F0A"
            }
            when {
                relativePath.isBlank() -> volumeLabel.ifBlank { decoded }
                volumeLabel.isBlank() -> relativePath
                else -> "$volumeLabel/$relativePath"
            }
        } catch (e: Exception) {
            uriString
        }
    }
}