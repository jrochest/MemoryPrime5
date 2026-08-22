package com.md.workers

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/**
 * Tracks which audio directories have been successfully backed up and their state at backup time.
 *
 * Two manifests are maintained:
 * 1. **Local manifest** (`context.filesDir/encrypted_backup_manifest_<locationHash>.json`):
 *    Read/written quickly with normal file I/O. Used as the primary source of truth for
 *    deciding whether a directory needs re-zipping.
 * 2. **Remote manifest** (`manifest.json` alongside the zips on the SAF backup destination):
 *    Written after each directory is backed up. This is unencrypted metadata (filenames and
 *    timestamps are not sensitive). It allows the app to verify consistency even if the local
 *    manifest is lost (e.g. after a reinstall).
 */
class BackupManifest(
    private val localManifestFile: File
) {
    /**
     * State of a single audio directory at the time it was last successfully backed up.
     */
    data class DirectoryEntry(
        val dirName: String,
        /** Number of audio files in the directory when the zip was created. */
        val fileCount: Int,
        /** [DocumentFile.lastModified] of the zip after a successful write. */
        val zipLastModified: Long,
        /** Epoch millis when this entry was recorded. */
        val backedUpAtEpochMs: Long,
        /** Sorted list of filenames that were in the zip (not full paths, just basenames). */
        val fileNames: List<String>
    )

    private val entries = mutableMapOf<String, DirectoryEntry>()

    /** Loads the manifest from disk. Safe to call if the file doesn't exist yet. */
    @Synchronized
    fun load(): Map<String, DirectoryEntry> {
        entries.clear()
        if (!localManifestFile.exists()) return entries
        try {
            val json = JSONObject(localManifestFile.readText())
            val dirs = json.optJSONObject("directories") ?: return entries
            for (key in dirs.keys()) {
                val obj = dirs.getJSONObject(key)
                val fileNamesArray = obj.optJSONArray("fileNames")
                val fileNames = if (fileNamesArray != null) {
                    (0 until fileNamesArray.length()).map { fileNamesArray.getString(it) }
                } else emptyList()
                entries[key] = DirectoryEntry(
                    dirName = key,
                    fileCount = obj.getInt("fileCount"),
                    zipLastModified = obj.getLong("zipLastModified"),
                    backedUpAtEpochMs = obj.getLong("backedUpAtEpochMs"),
                    fileNames = fileNames
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "failed to load manifest", e)
            entries.clear()
        }
        return entries
    }

    @Synchronized
    fun getEntry(dirName: String): DirectoryEntry? = entries[dirName]

    /** Returns a snapshot of all entries currently in memory. */
    @Synchronized
    fun snapshot(): Map<String, DirectoryEntry> = entries.toMap()

    /**
     * Records a successful backup of [dirName]. Writes the full manifest to disk atomically.
     */
    @Synchronized
    fun updateEntry(entry: DirectoryEntry) {
        entries[entry.dirName] = entry
        saveToDisk()
    }

    @Synchronized
    fun removeEntry(dirName: String) {
        entries.remove(dirName)
        saveToDisk()
    }

    private fun saveToDisk() {
        try {
            val json = entriesToJson(entries)
            // Atomic write: write to .tmp, then rename.
            val tmpFile = File(localManifestFile.parentFile, localManifestFile.name + ".tmp")
            tmpFile.writeText(json.toString(2))
            if (!tmpFile.renameTo(localManifestFile)) {
                Log.w(TAG, "failed to rename manifest tmp file into place")
            }
        } catch (e: Exception) {
            // A failed manifest save must not fail the backup itself — the worst
            // case is an extra validation pass on the next run.
            Log.w(TAG, "failed to save manifest", e)
        }
    }

    companion object {
        private const val TAG = "BackupManifest"

        private fun entriesToJson(entries: Map<String, DirectoryEntry>): JSONObject {
            val json = JSONObject()
            val dirs = JSONObject()
            for ((key, entry) in entries) {
                val obj = JSONObject()
                obj.put("fileCount", entry.fileCount)
                obj.put("zipLastModified", entry.zipLastModified)
                obj.put("backedUpAtEpochMs", entry.backedUpAtEpochMs)
                obj.put("fileNames", JSONArray(entry.fileNames))
                dirs.put(key, obj)
            }
            json.put("directories", dirs)
            json.put("lastUpdated", System.currentTimeMillis())
            return json
        }
        /**
         * Returns the local manifest file for a given backup location.
         * Keyed by both the preference slot and the chosen directory URI, so each
         * (slot, directory) pair gets its own manifest — re-pointing a slot at a
         * different directory must not inherit the old directory's manifest.
         */
        fun localManifestFileFor(context: Context, locationKey: String, backupUri: Uri): File {
            val safeKey = locationKey.replace(Regex("[^a-zA-Z0-9_]"), "_")
            val uriHash = Integer.toHexString(backupUri.toString().hashCode())
            return File(context.filesDir, "encrypted_backup_manifest_${safeKey}_$uriHash.json")
        }

        /**
         * Writes an unencrypted manifest.json alongside the zips on the backup destination.
         * This contains filenames and timestamps only — no audio data — so encryption
         * is unnecessary. It enables fast consistency checks without decrypting zips.
         */
        fun writeRemoteManifest(
            backupRoot: DocumentFile,
            contentResolver: ContentResolver,
            entries: Map<String, DirectoryEntry>
        ) {
            try {
                val json = entriesToJson(entries)

                // Delete existing manifest if present.
                backupRoot.findFile("manifest.json")?.delete()

                val manifestDoc = backupRoot.createFile("application/json", "manifest.json")
                if (manifestDoc != null) {
                    contentResolver.openFileDescriptor(manifestDoc.uri, "w")?.use { pfd ->
                        OutputStreamWriter(FileOutputStream(pfd.fileDescriptor)).use { writer ->
                            writer.write(json.toString(2))
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "failed to write remote manifest", e)
            }
        }
    }
}
