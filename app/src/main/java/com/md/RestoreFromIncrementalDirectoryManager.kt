package com.md

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.core.app.ActivityCompat.startActivityForResult
import androidx.documentfile.provider.DocumentFile
import com.md.modesetters.TtsSpeaker
import com.md.workers.BackupPasswordStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream


object RestoreFromIncrementalDirectoryManager {
    const val REQUEST_CODE = 2170
    const val ENCRYPTED_REQUEST_CODE = 2171

    fun openZipFileDocument(activity: Activity) {
        val exportIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        startActivityForResult(activity, exportIntent, REQUEST_CODE, null)
    }

    fun openEncryptedZipDirectory(activity: Activity) {
        val exportIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        startActivityForResult(activity, exportIntent, ENCRYPTED_REQUEST_CODE, null)
    }

    fun restoreFromZip(
        activity: SpacedRepeaterActivity,
        data: Intent,
        requestCode: Int,
        contentResolver: ContentResolver
    ): Boolean {
        if (requestCode != REQUEST_CODE) return false
        return restoreFromZipInternal(activity, data, contentResolver, password = null)
    }

    /**
     * Restores AES-encrypted backup zips using the password from [BackupPasswordStore].
     * The password must be set (in settings) before restoring on a fresh install.
     */
    fun restoreFromEncryptedZipDirectory(
        activity: SpacedRepeaterActivity,
        data: Intent,
        requestCode: Int,
        contentResolver: ContentResolver
    ): Boolean {
        if (requestCode != ENCRYPTED_REQUEST_CODE) return false
        val password = BackupPasswordStore.getPassword(activity)
        if (password == null) {
            TtsSpeaker.error("Set the encrypted backup password in settings first")
            return true
        }
        return restoreFromZipInternal(activity, data, contentResolver, password)
    }

    private fun restoreFromZipInternal(
        activity: SpacedRepeaterActivity,
        data: Intent,
        contentResolver: ContentResolver,
        password: String?
    ): Boolean {
        val sourceTreeUri: Uri = data.data ?: return false
        contentResolver.takePersistableUriPermission(
                sourceTreeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
        )

        GlobalScope.launch(Dispatchers.Main) {
            TtsSpeaker.speak("Restoring")

            val restored = async(Dispatchers.IO) {
                restoreInBackground(activity, contentResolver, sourceTreeUri, activity.filesDir, password)
            }.await()

            // Only close the activity when data was actually restored. A rejected restore
            // (wrong password, non-empty data dir, no zips) leaves the user in the app.
            if (restored) {
                TtsSpeaker.speak("Restore finished. Finishing activity")
                activity.finish()
            }
        }

        return true
    }

    @Throws(IOException::class)
    fun unzip(zipStream: FileInputStream, targetDirectory: File) {
        val zis = ZipInputStream(BufferedInputStream(zipStream))
        var filesRestored = 0
        try {
            var ze: ZipEntry?
            var count: Int
            val buffer = ByteArray(8192)

            while (true) {
                ze = zis.nextEntry
                if (ze == null) break

                val file = File(targetDirectory, ze.getName())
                val dir = if (ze.isDirectory()) file else file.parentFile
                if (!dir.isDirectory && !dir.mkdirs()) throw FileNotFoundException("Failed to ensure directory: " +
                        dir.absolutePath)
                if (ze.isDirectory()) {
                    continue
                }
                val fout = FileOutputStream(file)
                try {
                    while (zis.read(buffer).also { count = it } != -1) fout.write(buffer, 0, count)
                    filesRestored++
                    if (filesRestored % 1000 == 0) {
                        System.out.println("Restored count: " + filesRestored)
                    }
                } finally {
                    fout.close()
                }
            }
            TtsSpeaker.speak("Restored files $filesRestored")
        } catch (e: Exception) {
            TtsSpeaker.speak("Failed to restore files " + e.message)
        }
        finally {
            zis.close()
        }
    }

    /** @return true only if data was actually restored. */
    private fun restoreInBackground(
        activity: SpacedRepeaterActivity,
        contentResolver: ContentResolver,
        sourceTreeUri: Uri,
        filesDir: File,
        password: String? = null
    ): Boolean {
        val memPrimeDir = File(filesDir, "com.md.MemoryPrime")
        val audioMemo = File(memPrimeDir, "AudioMemo")

        if (audioMemo.exists()) {
            TtsSpeaker.speak("Audio memo dir is not empty. Clear data first!")
            return false
        }

        val rootDir = DocumentFile.fromTreeUri(activity, sourceTreeUri)

        if (rootDir == null || !rootDir.exists()) {
            TtsSpeaker.speak("selected directory empty!")
            return false
        }

        val zipFiles = rootDir.listFiles().filter { it.name?.endsWith(".zip") == true }
        if (zipFiles.isEmpty()) {
            TtsSpeaker.speak("No zip files in the selected directory!")
            return false
        }

        // Verify the password before touching local data, so a wrong password can't leave
        // the app with its data directory renamed away and nothing restored.
        if (password != null && !passwordOpensZip(contentResolver, zipFiles.first().uri, password)) {
            TtsSpeaker.error("Wrong backup password. Nothing was changed.")
            return false
        }

        TtsSpeaker.speak("Restoring!")
        // This moves the database that is created due to starting up the app the first time.
        memPrimeDir.renameTo(File(filesDir, "com.md.MemoryPrime.Old"))

        zipFiles.forEach {
            contentResolver.openFileDescriptor(it.uri, "r")?.use { descriptor ->
                val output = FileInputStream(descriptor.fileDescriptor) ?: return@use
                if (password != null) {
                    unzipEncrypted(output, filesDir, password)
                } else {
                    unzip(output, filesDir)
                }
            }
        }
        return true
    }

    /** Returns true if the first entry of the zip can be read with [password]. */
    private fun passwordOpensZip(
        contentResolver: ContentResolver,
        zipUri: Uri,
        password: String
    ): Boolean {
        return try {
            contentResolver.openFileDescriptor(zipUri, "r")?.use { descriptor ->
                val zis = net.lingala.zip4j.io.inputstream.ZipInputStream(
                    BufferedInputStream(FileInputStream(descriptor.fileDescriptor)),
                    password.toCharArray()
                )
                zis.use {
                    var header = it.nextEntry
                    // Skip directory entries; reading a file entry's bytes verifies the password.
                    while (header != null && header.isDirectory) {
                        header = it.nextEntry
                    }
                    if (header != null) {
                        it.read(ByteArray(512))
                    }
                }
                true
            } ?: false
        } catch (e: Exception) {
            println("Password verification failed: $e")
            false
        }
    }

    /** Like [unzip] but reads AES-encrypted entries with zip4j. */
    private fun unzipEncrypted(zipStream: FileInputStream, targetDirectory: File, password: String) {
        val zis = net.lingala.zip4j.io.inputstream.ZipInputStream(
            BufferedInputStream(zipStream), password.toCharArray()
        )
        var filesRestored = 0
        try {
            var count: Int
            val buffer = ByteArray(8192)

            while (true) {
                val entry = zis.nextEntry ?: break

                val file = File(targetDirectory, entry.fileName)
                val dir = if (entry.isDirectory) file else file.parentFile
                if (!dir.isDirectory && !dir.mkdirs()) throw FileNotFoundException(
                    "Failed to ensure directory: " + dir.absolutePath
                )
                if (entry.isDirectory) {
                    continue
                }
                val fout = FileOutputStream(file)
                try {
                    while (zis.read(buffer).also { count = it } != -1) fout.write(buffer, 0, count)
                    filesRestored++
                    if (filesRestored % 1000 == 0) {
                        System.out.println("Restored count: " + filesRestored)
                    }
                } finally {
                    fout.close()
                }
            }
            TtsSpeaker.speak("Restored files $filesRestored")
        } catch (e: Exception) {
            TtsSpeaker.speak("Failed to restore files " + e.message)
        } finally {
            zis.close()
        }
    }
}

