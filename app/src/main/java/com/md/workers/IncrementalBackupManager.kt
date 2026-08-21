package com.md.workers

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.util.Log
import android.content.Intent
import android.net.Uri
import androidx.core.app.ActivityCompat
import androidx.documentfile.provider.DocumentFile
import com.md.MemPrimeManager
import com.md.NotesProvider
import com.md.SpacedRepeaterActivity
import com.md.composeModes.BackupModeStateModel
import com.md.modesetters.TtsSpeaker
import com.md.utils.ToastSingleton
import com.md.workers.BackupToUsbManager.UPDATE_TIME_FILE_NAME
import com.md.workers.BackupToUsbManager.markAudioDirectoryWithUpdateTime
import kotlinx.coroutines.*
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream


object IncrementalBackupManager {
    private const val TAG = "IncrementalBackup"
    @OptIn(ExperimentalCoroutinesApi::class)
    private val encryptedZipDispatcher = Dispatchers.IO.limitedParallelism(2)

    fun openBackupDir(activity: Activity, requestCode: Int) {
        TtsSpeaker.speak(
            "Create a new directory where you would like backup files to be" +
                    " written to. Then click allow to grant this app access."
        )
        // Choose a directory using the system's file picker.
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            // Provide write access to files and sub-directories in the user-selected
            // directory.
            flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        ActivityCompat.startActivityForResult(activity, intent, requestCode, null)
    }

    fun createAndWriteZipBackToPreviousLocation(
        context: Context,
        contentResolver: ContentResolver,
        shouldSpeak: Boolean,
        runExtraValidation: Boolean = false,
        onFinished: ((Boolean) -> Unit)? = null,
        backupModeStateModel: BackupModeStateModel? = null
    ) {
        val prefBackupLocations = IncrementalBackupPreferences.getBackupLocationsFromPrefs(context)
        if (prefBackupLocations.isNotEmpty()) {
            backupToUris(context, contentResolver, prefBackupLocations, shouldSpeak, runExtraValidation, onFinished,
                backupModeStateModel)
        } else {
            backupModeStateModel?.summary?.value = "No backup needed"
            TtsSpeaker.speak("No backup needed")
            onFinished?.invoke(false)
        }
    }

    fun openEncryptedBackupDir(activity: Activity, requestCode: Int = IncrementalBackupPreferences.REQUEST_CODE_FOR_ENCRYPTED_LOCATION) {
        TtsSpeaker.speak(
            "Create a new directory where encrypted backup files should be" +
                    " written. Then click allow to grant this app access."
        )
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        ActivityCompat.startActivityForResult(
            activity, intent, requestCode, null
        )
    }

    /** Persists the user-picked encrypted backup directory. Returns true on success. */
    fun setEncryptedBackupLocation(context: Context, data: Intent, requestCode: Int): Boolean {
        val locationKey = IncrementalBackupPreferences.encryptedRequestCodeToKey[requestCode]
            ?: return false
        val sourceTreeUri: Uri = data.data ?: return false
        context.contentResolver.takePersistableUriPermission(
            sourceTreeUri,
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        context.getSharedPreferences(
            IncrementalBackupPreferences.BACKUP_LOCATION_FILE, Context.MODE_PRIVATE
        ).edit()
            .putString(locationKey, sourceTreeUri.toString())
            .apply()
        return true
    }

    /**
     * Runs the incremental backup with AES-256 encrypted zips to ALL configured encrypted
     * backup locations. Requires a password from [BackupPasswordStore]; speaks an error
     * otherwise.
     */
    fun createAndWriteEncryptedZipBackup(
        context: Context,
        contentResolver: ContentResolver,
        onFinished: ((Boolean) -> Unit)? = null
    ) {
        val password = BackupPasswordStore.getPassword(context)
        if (password == null) {
            TtsSpeaker.error("Set an encrypted backup password in settings first")
            onFinished?.invoke(false)
            return
        }
        val encryptedLocations = IncrementalBackupPreferences.getEncryptedBackupLocationsFromPrefs(context)
        if (encryptedLocations.isEmpty()) {
            TtsSpeaker.error("No encrypted backup location configured")
            onFinished?.invoke(false)
            return
        }
        backupToUris(
            context, contentResolver, encryptedLocations.toMutableMap(), shouldSpeak = true,
            // Validation is now smart: the manifest tracks which zips are trustworthy.
            // We still pass runExtraValidation=true so the validation codepath is reachable,
            // but the manifest-aware logic will skip full decryption for known-good zips.
            runExtraValidation = true, onFinished = onFinished,
            backupModeStateModel = null, password = password
        )
    }

    fun createAndWriteZipBackToNewLocation(
        context: SpacedRepeaterActivity,
        data: Intent,
        requestCode: Int,
        contentResolver: ContentResolver
    ): Boolean {
        val locationKey: String = IncrementalBackupPreferences.requestCodeToKey.get(requestCode)
            ?: return false
        val sourceTreeUri: Uri = data.data ?: return false

        contentResolver.takePersistableUriPermission(
            sourceTreeUri,
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
        )

        val sharedPref = context.getSharedPreferences(
            IncrementalBackupPreferences.BACKUP_LOCATION_FILE, Context.MODE_PRIVATE
        )

        sharedPref.edit().putString(locationKey, sourceTreeUri.toString()).apply()

        return true
    }

    private fun backupToUris(
        context: Context,
        contentResolver: ContentResolver,
        backupUrisFromPrefs: MutableMap<String, Uri>,
        shouldSpeak: Boolean = false,
        runExtraValidation: Boolean,
        onFinished: ((Boolean) -> Unit)?,
        backupModeStateModel: BackupModeStateModel?,
        password: String? = null
    ) {
        GlobalScope.launch(Dispatchers.Main) {
            if (shouldSpeak) TtsSpeaker.speak("starting backup")
            launch(Dispatchers.IO) {
                val result = backupOnBackground(
                    contentResolver,
                    backupUrisFromPrefs,
                    context.filesDir,
                    shouldSpeak,
                    context,
                    runExtraValidation,
                    backupModeStateModel,
                    password
                )
                launch (Dispatchers.Main) {
                    onFinished?.invoke(result)
                    if (result) {
                        backupModeStateModel?.summary?.value = "\nBackup complete!\n"
                    } else {
                        backupModeStateModel?.summary?.value = "\nBackup failed!\n"
                    }
                    backupModeStateModel?.backupInProgress?.value = false
                }
            }
        }
    }

    private suspend fun backupOnBackground(
        contentResolver: ContentResolver,
        backupUrisFromPrefs: MutableMap<String, Uri>,
        appStorageRoot: File,
        shouldSpeak: Boolean,
        context: Context,
        runExtraValidation: Boolean,
        backupModeStateModel: BackupModeStateModel?,
        password: String? = null
    ) : Boolean {
        var success = false
        val validBackupUris = backupUrisFromPrefs.filter { uriMapEntry ->
            try {
                if (DocumentFile.fromTreeUri(context, uriMapEntry.value)?.isDirectory == true) {
                    TtsSpeaker.speak("Backup needed for: " + (uriMapEntry.value.lastPathSegment))
                    backupModeStateModel?.summary?.value = "Backup needed for: " + (uriMapEntry.value.lastPathSegment)
                    return@filter true
                }
            } catch (e: FileNotFoundException) {
                if (shouldSpeak) TtsSpeaker.speak("missing exception for ${uriMapEntry.key}")
            } catch (e: SecurityException) {
                if (shouldSpeak) TtsSpeaker.speak("security exception for ${uriMapEntry.key}")
            }
            false
        }
        val backupsNeeded = validBackupUris.size
        if (shouldSpeak) TtsSpeaker.speak("backups needed $backupsNeeded")
        if (backupsNeeded == 0) {
            return false
        }

        val allFiles = appStorageRoot.listFiles()
        if (allFiles == null || allFiles.isEmpty()) {
            TtsSpeaker.error("All files empty")
            backupModeStateModel?.errorMessage?.value = "All files empty"
            return false
        }

        val openHelper = NotesProvider.mOpenHelper
        openHelper?.close()

        val audioDirectoryToAudioFiles = mutableMapOf<String, List<File>>()
        val audioDirectoryToModificationTime = mutableMapOf<String, Long>()
        allFiles.forEach { it ->
            if (it.isDirectory && it.name == "com.md.MemoryPrime") {
                val dirsToZip = mutableListOf<File>()
                var databaseFileOrNull: File? = null
                val databaseOrAudioDirectoryList = it.listFiles()
                if (databaseOrAudioDirectoryList == null || databaseOrAudioDirectoryList.isEmpty()) {
                    backupModeStateModel?.errorMessage?.value = "no data base or audio directory"
                    TtsSpeaker.error("no data base or audio directory")
                    return false
                }

                databaseOrAudioDirectoryList.forEach { databaseOrAudioDirectory ->
                    if (databaseOrAudioDirectory.isDirectory) {
                        // com.md.MemoryPrime/AudioMemo/
                        val audioDirectoryList = databaseOrAudioDirectory.listFiles()
                        // com.md.MemoryPrime/AudioMemo/1
                        // com.md.MemoryPrime/AudioMemo/2
                        if (audioDirectoryList == null || audioDirectoryList.isEmpty()) {
                            TtsSpeaker.error("numbered audio directory empty")
                            backupModeStateModel?.errorMessage?.value = "numbered audio directory empty"
                            return false
                        }
                        audioDirectoryList.forEachIndexed { index, numberedAudioDir ->
                            if (numberedAudioDir.isDirectory) {
                                val updateTimeFile = File(numberedAudioDir, UPDATE_TIME_FILE_NAME)
                                if (updateTimeFile.exists()) {
                                    audioDirectoryToModificationTime.put(
                                        numberedAudioDir.name,
                                        updateTimeFile.lastModified()
                                    )
                                } else {
                                    // Create the marker for future runs (awaited so it exists
                                    // before the zip loop). Deliberately leave this run's
                                    // modification-time map entry absent: recording "now" would
                                    // make every marker-less directory look freshly modified and
                                    // force deleting + re-zipping valid backups. With no entry,
                                    // the per-file timestamp fallback decides.
                                    markAudioDirectoryWithUpdateTime(numberedAudioDir)
                                }
                                audioDirectoryToAudioFiles.put(
                                    numberedAudioDir.name,
                                    numberedAudioDir.listFiles().filter { it.isFile })
                            } else {
                                TtsSpeaker.error("Audio directory contained unknown file")
                            }
                        }
                    } else { // Else it's the database.
                        // Files only. No directories
                        if (databaseOrAudioDirectory.name.equals("memory_droid.db")) {
                            // This if adds memory_droid.db, but not memory_droid.db-journal
                            databaseFileOrNull = databaseOrAudioDirectory
                        } else {
                            println("backup ignoring non-db file: >$databaseOrAudioDirectory<")
                        }
                    }
                }


                val databaseFile = databaseFileOrNull
                if (databaseFile == null) {
                    TtsSpeaker.error("No database file! ")
                    return false
                }

                // consider it a success if just one succeeds.
                success = success or zipBackup(validBackupUris, context, contentResolver, mutableListOf(databaseFile), dirsToZip, audioDirectoryToAudioFiles, runExtraValidation, audioDirectoryToModificationTime, shouldSpeak, backupModeStateModel, password)
            }
        }
        return success
    }

    private suspend fun zipBackup(
        validBackupUris: Map<String, Uri>,
        context: Context,
        contentResolver: ContentResolver,
        databaseFilesToZip: MutableList<File>,
        dirsToZip: MutableList<File>,
        audioDirectoryToAudioFiles: MutableMap<String, List<File>>,
        runExtraValidation: Boolean,
        audioDirectoryToModificationTime: MutableMap<String, Long>,
        shouldSpeak: Boolean,
        backupModeStateModel: BackupModeStateModel?,
        password: String? = null
    ) : Boolean {
        var success = false
        for (uriMapping in validBackupUris) {
            val rootUri = uriMapping.value
            val locationKey = uriMapping.key

            try {
                val backupRoot = DocumentFile.fromTreeUri(context, rootUri)
                if (backupRoot == null) {
                    TtsSpeaker.error("Couldn't open backup dir")
                    continue
                }

                val oldOldDatabaseFile = backupRoot.findFile("database.zip.last")
                if (oldOldDatabaseFile?.exists() == true) {
                    oldOldDatabaseFile.delete()
                }

                val oldDatabaseFile = backupRoot.findFile("database.zip")
                if (oldDatabaseFile?.exists() == true) {
                    oldDatabaseFile.renameTo("database.zip.last")
                }

                var databaseZip: DocumentFile? = null
                for (attempt in 1..3) {
                    databaseZip = backupRoot.createFile("application/zip", "database.zip")
                    if (databaseZip == null) {
                        TtsSpeaker.error("Database backup create failed. Try $attempt")
                    } else {
                        break
                    }
                }

                if (databaseZip == null) {
                    TtsSpeaker.error("Database backup failed repeatedly for " + uriMapping.key)
                    continue
                }

                contentResolver.openFileDescriptor(databaseZip.uri, "w")!!.use {
                    val descriptor = it.fileDescriptor
                    if (descriptor == null) {
                        TtsSpeaker.error("Database zipping failed for missing file " + uriMapping.key)
                    } else {
                        val output = FileOutputStream(descriptor)
                        println("zipping database $databaseFilesToZip")
                        if (MemPrimeManager.zip(databaseFilesToZip, dirsToZip, output, password)) {
                            println("Backed up database successful")
                        } else {
                            TtsSpeaker.error("Database zipping failed for " + uriMapping.key)
                        }
                    }
                }

                // Now delete
                if (oldDatabaseFile?.exists() == true) {
                    oldDatabaseFile.delete()
                }

                // Load the local manifest for this backup location (encrypted backups only).
                // Keyed by both slot and directory URI so changing a slot's directory
                // never reuses the old directory's manifest.
                val manifest = if (password != null) {
                    BackupManifest(BackupManifest.localManifestFileFor(context, locationKey, rootUri)).also {
                        it.load()
                    }
                } else null

                val taskList = mutableListOf<Deferred<Boolean>>()
                // Unencrypted zips keep the old fully-parallel IO behavior. AES encryption
                // multiplies per-stream memory and CPU (deflater + cipher per zip), and
                // running ~64 at once crashes with a native bad_alloc, so cap those.
                // The cap applies only to zip *creation*; the skip check (manifest lookup,
                // timestamps, occasional read-only validation) runs at full IO parallelism.
                val zipDispatcher =
                    if (password != null) encryptedZipDispatcher else Dispatchers.IO
                audioDirectoryToAudioFiles.forEach { (dirName, fileList) ->
                    taskList.add(GlobalScope.async(Dispatchers.IO) {
                        val shouldRezip = shouldRezipDirectory(
                            dirName, fileList, backupRoot, contentResolver,
                            audioDirectoryToModificationTime, runExtraValidation,
                            password, manifest
                        )

                        if (!shouldRezip) {
                            return@async false
                        }

                        if (backupModeStateModel != null) {
                            backupModeStateModel.pendingZipDirSets.add(dirName)
                            backupModeStateModel.remainingZipsToWriteCount.value = backupModeStateModel.pendingZipDirSets.size
                        }

                        return@async withContext(zipDispatcher) {
                        // Create the specific audio directory's zip.
                        val dirZip =
                                backupRoot.createFile("application/zip", "$dirName.zip")
                        if (dirZip == null) {
                            TtsSpeaker.error("Couldn't create audio backup file $dirName")
                        } else {
                            var successfullyWroteZip = false
                            val descriptor = contentResolver.openFileDescriptor(dirZip.uri, "w")
                            descriptor?.use {
                                val output = FileOutputStream(it.fileDescriptor)
                                successfullyWroteZip = MemPrimeManager.zip(fileList, dirsToZip, output, password)
                                if (!successfullyWroteZip) {
                                    // Remove manifest entry if the zip failed — next run should retry.
                                    manifest?.removeEntry(dirName)
                                    GlobalScope.launch(Dispatchers.Main) {
                                        TtsSpeaker.error("zip write failed audio backup file $dirName")
                                    }
                                }
                                // This prevents a "A resource failed to call end"
                                // it.close()
                                output.close()
                            }
                            descriptor?.close()
                            if (successfullyWroteZip) {
                                // The descriptor is closed, so the zip is fully flushed to the
                                // document provider — only now is it safe to record it as
                                // trustworthy. A crash before this point leaves no manifest
                                // entry, and the next run validates the partial zip.
                                if (manifest != null) {
                                    val zipDoc = backupRoot.findFile("$dirName.zip")
                                    manifest.updateEntry(
                                        BackupManifest.DirectoryEntry(
                                            dirName = dirName,
                                            fileCount = fileList.size,
                                            zipLastModified = zipDoc?.lastModified() ?: System.currentTimeMillis(),
                                            backedUpAtEpochMs = System.currentTimeMillis(),
                                            fileNames = fileList.map { f -> f.name }.sorted()
                                        )
                                    )
                                }

                                GlobalScope.launch(Dispatchers.Main) {
                                    ToastSingleton.getInstance()
                                            .msg("Memprime backed up $dirName")
                                    val backupModeStateModel = backupModeStateModel
                                    if (backupModeStateModel != null) {
                                        backupModeStateModel.pendingZipDirSets.remove(dirName)
                                        backupModeStateModel.remainingZipsToWriteCount.value = backupModeStateModel.pendingZipDirSets.size
                                        backupModeStateModel.remainingItems.value = backupModeStateModel.remainingItems.value + "\nBackup dir: $dirName"
                                    }
                                }
                                return@withContext true
                            }
                        }
                        return@withContext false
                        }
                    })
                }
                taskList.forEach { it.await() }

                // Write the remote manifest alongside the zips (unencrypted metadata).
                if (manifest != null) {
                    BackupManifest.writeRemoteManifest(backupRoot, contentResolver, manifest.snapshot())
                }

                if (shouldSpeak) {
                    TtsSpeaker.speak("Backup finished for" + (rootUri.lastPathSegment))
                }
                // consider it a success if one backup finishes without issue.
                success = true
            } catch (e: FileNotFoundException) {
                if (shouldSpeak) TtsSpeaker.speak("FileNotFoundException for " + uriMapping.key)
                System.err.println("Missing file during backup: $rootUri")
                return false
            } catch (e: SecurityException) {
                if (shouldSpeak) TtsSpeaker.speak("security exception for " + uriMapping.key)
                return false
            }
        }
        return success
    }

    /**
     * Determines whether a directory's zip needs to be recreated.
     *
     * The key optimization: **check timestamps and manifest FIRST**, and only fall back to
     * expensive full-decryption validation when there is reason to suspect corruption
     * (e.g. manifest entry is missing, file count mismatch, or timestamp inconsistency).
     *
     * @return true if the directory needs to be re-zipped, false if it can be skipped.
     */
    private suspend fun shouldRezipDirectory(
        dirName: String,
        fileList: List<File>,
        backupRoot: DocumentFile,
        contentResolver: ContentResolver,
        audioDirectoryToModificationTime: MutableMap<String, Long>,
        runExtraValidation: Boolean,
        password: String?,
        manifest: BackupManifest?
    ): Boolean {
        val previousBackup = backupRoot.findFile("$dirName.zip")

        // No existing backup → need to create one.
        if (previousBackup == null || !previousBackup.exists()) {
            return true
        }

        // Empty backup → corrupt, need to recreate.
        if (previousBackup.length() == 0L) {
            TtsSpeaker.speak("Empty $dirName")
            previousBackup.delete()
            return true
        }

        // ── Fast path: manifest-based skip (encrypted backups only) ──
        if (manifest != null) {
            val manifestEntry = manifest.getEntry(dirName)
            if (manifestEntry != null) {
                // Check 1: File count matches? If files were added/deleted, we must re-zip.
                if (manifestEntry.fileCount != fileList.size) {
                    Log.i(TAG, "$dirName manifest file count mismatch: ${manifestEntry.fileCount} vs ${fileList.size}")
                    previousBackup.delete()
                    manifest.removeEntry(dirName)
                    return true
                }

                // Check 2: File names match? Detects renames or replacements.
                val currentFileNames = fileList.map { it.name }.sorted()
                if (manifestEntry.fileNames.isNotEmpty() && manifestEntry.fileNames != currentFileNames) {
                    Log.i(TAG, "$dirName manifest file names mismatch")
                    previousBackup.delete()
                    manifest.removeEntry(dirName)
                    return true
                }

                // Check 3: Timestamp check — has the source directory been modified since backup?
                val lastDirMod = audioDirectoryToModificationTime[dirName]
                if (lastDirMod != null && lastDirMod < manifestEntry.backedUpAtEpochMs) {
                    // Source hasn't changed since we last backed it up → skip!
                    Log.i(TAG, "$dirName skipped via manifest (source unchanged)")
                    return false
                }

                // Check 4: If no updateTime.txt, check individual file timestamps.
                if (lastDirMod == null) {
                    val anyFileModified = fileList.any { it.lastModified() >= manifestEntry.backedUpAtEpochMs }
                    if (!anyFileModified) {
                        Log.i(TAG, "$dirName skipped via manifest (no files modified)")
                        return false
                    }
                }

                // Source was modified since last backup → re-zip (no need to validate old zip).
                previousBackup.delete()
                return true
            }

            // No manifest entry for this directory → either first backup or interrupted.
            // Fall through to full validation below to check if the existing zip is valid.
            Log.i(TAG, "$dirName has no manifest entry, will validate existing zip")
        }

        // ── Standard path: timestamp-first check (unencrypted, or encrypted without manifest entry) ──

        // For encrypted backups without a manifest entry, we need to validate the
        // existing zip to make sure it isn't truncated from an interrupted backup.
        if (runExtraValidation) {
            val isValid = if (password == null) {
                isZipValidAndHasExpectedAudioFiles(previousBackup, contentResolver, fileList)
            } else {
                // Full AES decryption is as heavy as zip creation (cipher + inflater +
                // buffer per stream); running ~64 at once crashes with a native
                // bad_alloc, so confine it to the same capped dispatcher.
                withContext(encryptedZipDispatcher) {
                    isEncryptedZipValidAndHasExpectedAudioFiles(
                        previousBackup, contentResolver, fileList, password)
                }
            }
            if (!isValid) {
                previousBackup.delete()
                manifest?.removeEntry(dirName)
                return true
            }
        }

        // Zip exists and is valid. Check timestamps to see if source changed.
        val lastDirMod = audioDirectoryToModificationTime[dirName]
        if (lastDirMod == null) {
            if (fileList.indexOfFirst { it.lastModified() >= previousBackup.lastModified() } == -1) {
                println("Done Search times stamps for $dirName none")
                recordValidatedSkip(manifest, dirName, fileList, previousBackup)
                return false
            } else {
                // Recreate backup.
                previousBackup.delete()
                return true
            }
        } else if (lastDirMod < previousBackup.lastModified()) {
            println("$dirName phone audio dir modification time before zip for audio dir")
            recordValidatedSkip(manifest, dirName, fileList, previousBackup)
            return false
        } else {
            // Recreate backup.
            previousBackup.delete()
            return true
        }
    }

    /**
     * After an existing zip has been validated and found up to date, record it in the
     * manifest so subsequent runs take the fast manifest path instead of decrypting the
     * zip again.
     */
    private fun recordValidatedSkip(
        manifest: BackupManifest?,
        dirName: String,
        fileList: List<File>,
        previousBackup: DocumentFile
    ) {
        manifest?.updateEntry(
            BackupManifest.DirectoryEntry(
                dirName = dirName,
                fileCount = fileList.size,
                zipLastModified = previousBackup.lastModified(),
                backedUpAtEpochMs = System.currentTimeMillis(),
                fileNames = fileList.map { it.name }.sorted()
            )
        )
    }

    /**
     * Validates an AES-encrypted zip by streaming through every entry with zip4j (which
     * decrypts and so detects truncation from an interrupted backup) and comparing the
     * entry count with the expected file list.
     */
    private fun isEncryptedZipValidAndHasExpectedAudioFiles(
        zipToValidate: DocumentFile,
        contentResolver: ContentResolver,
        expectedFileList: List<File>,
        password: String
    ): Boolean {
        val expectedCount = expectedFileList.size
        var count = 0
        val openFileDescriptor =
            contentResolver.openFileDescriptor(zipToValidate.uri, "r") ?: return false
        openFileDescriptor.use { descriptor ->
            return try {
                val zis = net.lingala.zip4j.io.inputstream.ZipInputStream(
                    BufferedInputStream(FileInputStream(descriptor.fileDescriptor)),
                    password.toCharArray()
                )
                zis.use {
                    val skipBuffer = ByteArray(64 * 1024)
                    while (true) {
                        val header = it.nextEntry ?: break
                        if (!header.isDirectory) count++
                        // Read the entry through; decryption failures and truncation throw.
                        while (it.read(skipBuffer) != -1) {
                            // Draining the entry is the validation.
                        }
                    }
                }
                if (expectedCount == count) {
                    true
                } else {
                    Log.w(TAG, "encrypted zip expectedCount $expectedCount actualCount $count")
                    false
                }
            } catch (e: Exception) {
                Log.w(TAG, "encrypted zip validation error", e)
                false
            }
        }
    }

    private fun isZipValidAndHasExpectedAudioFiles(
        zipToValidate: DocumentFile,
        contentResolver: ContentResolver,
        expectedFileList: List<File>
    ): Boolean {
        val expectedCount = expectedFileList.size
        var count = 0
        val openFileDescriptor = contentResolver.openFileDescriptor(zipToValidate.uri, "r") ?: return false
        // The use of ".use" prevents a "A resource failed to call close."
        openFileDescriptor.use {
            var zis: ZipInputStream? = null
            var fis: InputStream? = null
            return try {
                fis = FileInputStream(it.fileDescriptor)
                zis = ZipInputStream(fis)
                var ze: ZipEntry? = zis.nextEntry
                while (ze != null) {
                    count++
                    // if it throws an exception fetching any of the following then we know the file is corrupted.
                    ze.crc
                    ze.compressedSize
                    ze.name
                    ze = zis.nextEntry
                }

                // Validate that current number of files in the directory matches the number in the zip.
                if (expectedCount == count) {
                    true
                } else {
                    println("zip expectedCount $expectedCount actualCount $count ")
                    false
                }
            } catch (e: ZipException) {
                TtsSpeaker.speak("zip exception")
                println("extra validation error " + e)
                false
            } catch (e: IOException) {
                TtsSpeaker.speak("IO exception " + e.message)
                println("extra IO exception validation error " + e)
                false
            }
            finally {
                // fis?.close() does not seem to be needed, but the follow prevents a
                // "A resource failed to call end."
                zis?.close()
            }
        }
    }
}