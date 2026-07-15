package com.md.workers

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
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

    fun openEncryptedBackupDir(activity: Activity) {
        TtsSpeaker.speak(
            "Create a new directory where encrypted backup files should be" +
                    " written. Then click allow to grant this app access."
        )
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        ActivityCompat.startActivityForResult(
            activity, intent, IncrementalBackupPreferences.REQUEST_CODE_FOR_ENCRYPTED_LOCATION, null
        )
    }

    /** Persists the user-picked encrypted backup directory. Returns true on success. */
    fun setEncryptedBackupLocation(context: Context, data: Intent): Boolean {
        val sourceTreeUri: Uri = data.data ?: return false
        context.contentResolver.takePersistableUriPermission(
            sourceTreeUri,
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        context.getSharedPreferences(
            IncrementalBackupPreferences.BACKUP_LOCATION_FILE, Context.MODE_PRIVATE
        ).edit()
            .putString(
                IncrementalBackupPreferences.ENCRYPTED_BACKUP_LOCATION_KEY,
                sourceTreeUri.toString()
            )
            .apply()
        return true
    }

    /**
     * Runs the incremental backup with AES-256 encrypted zips to the dedicated encrypted
     * backup location. Requires a password from [BackupPasswordStore] and a configured
     * location; speaks an error otherwise. The unencrypted backup flows are unaffected.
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
        val locationUri = IncrementalBackupPreferences.getEncryptedBackupLocationFromPrefs(context)
        if (locationUri == null) {
            TtsSpeaker.error("No encrypted backup location configured")
            onFinished?.invoke(false)
            return
        }
        val locations = mutableMapOf(
            IncrementalBackupPreferences.ENCRYPTED_BACKUP_LOCATION_KEY to Pair(locationUri, "")
        )
        backupToUris(
            context, contentResolver, locations, shouldSpeak = true,
            // Always validate previous encrypted zips: an interrupted encrypted backup can
            // leave truncated zips that the timestamp-based skip logic would keep forever.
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
        backupUrisFromPrefs: MutableMap<String, Pair<Uri, String>>,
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
        backupUrisFromPrefs: MutableMap<String, Pair<Uri, String>>,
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
                if (DocumentFile.fromTreeUri(context, uriMapEntry.value.first)?.isDirectory == true) {
                    TtsSpeaker.speak("Backup needed for: " + (uriMapEntry.value.first.lastPathSegment))
                    backupModeStateModel?.summary?.value = "Backup needed for: " + (uriMapEntry.value.first.lastPathSegment)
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
        validBackupUris: Map<String, Pair<Uri, String>>,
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
            val rootUri = uriMapping.value.first
            val nickname = uriMapping.value.second
            
            try {
                var backupRoot = DocumentFile.fromTreeUri(context, rootUri)
                if (backupRoot == null) {
                    TtsSpeaker.error("Couldn't open backup dir")
                    continue
                }

                // If a nickname was provided, nest inside a subdirectory of that name
                if (nickname.isNotBlank()) {
                    val subDir = backupRoot.findFile(nickname) ?: backupRoot.createDirectory(nickname)
                    if (subDir != null) {
                        backupRoot = subDir
                    }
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

                val taskList = mutableListOf<Deferred<Boolean>>()
                // Unencrypted zips keep the old fully-parallel IO behavior. AES encryption
                // multiplies per-stream memory and CPU (deflater + cipher per zip), and
                // running ~64 at once crashes with a native bad_alloc, so cap those.
                val zipDispatcher =
                    if (password != null) encryptedZipDispatcher else Dispatchers.IO
                audioDirectoryToAudioFiles.forEach { (dirName, fileList) ->
                    taskList.add(GlobalScope.async(zipDispatcher) {
                        // This block returns early if it determines a new audio file zip is not
                        // needed for the directory.
                        val previousBackup = backupRoot.findFile("$dirName.zip")
                        if (previousBackup != null && previousBackup.exists()) {
                            if (previousBackup.length() == 0L) {
                                // If there is an empty backup zip. Write the file again.
                                TtsSpeaker.speak("Empty $dirName")
                                // fall through to the delete below
                                previousBackup.delete()
                            } else if (runExtraValidation && (
                                    if (password == null) {
                                        !isZipValidAndHasExpectedAudioFiles(
                                            previousBackup, contentResolver, fileList)
                                    } else {
                                        // java.util.zip cannot read AES entries; validate
                                        // with zip4j instead.
                                        !isEncryptedZipValidAndHasExpectedAudioFiles(
                                            previousBackup, contentResolver, fileList, password)
                                    })) {
                                // If there is an empty backup zip. Write the file again.
                                // fall through to the delete below
                                // Recreate backup.
                                previousBackup.delete()
                            } else {
                                val lastDirMod = audioDirectoryToModificationTime[dirName]
                                if (lastDirMod == null) {
                                    if (fileList.indexOfFirst { it.lastModified() >= previousBackup.lastModified() } == -1) {
                                        println("Done Search times stamps for $dirName none")
                                        return@async false
                                    } else {
                                        // Recreate backup.
                                        previousBackup.delete()
                                    }
                                } else if (lastDirMod < previousBackup.lastModified()) {
                                    println("$dirName phone audio dir modification time before zip for audio dir")
                                    return@async false
                                } else {
                                    // Recreate backup.
                                    previousBackup.delete()
                                }
                            }
                        }

                        if (backupModeStateModel != null) {
                            backupModeStateModel.pendingZipDirSets.add(dirName)
                            backupModeStateModel.remainingZipsToWriteCount.value = backupModeStateModel.pendingZipDirSets.size
                        }

                        // Create the specific audio directory's zip.
                        val dirZip =
                                backupRoot.createFile("application/zip", "$dirName.zip")
                        if (dirZip == null) {
                            TtsSpeaker.error("Couldn't create audio backup file $dirName")
                        } else {
                            val descriptor = contentResolver.openFileDescriptor(dirZip.uri, "w")
                            descriptor?.use {
                                val output = FileOutputStream(it.fileDescriptor)
                                val successfullyWroteZip = MemPrimeManager.zip(fileList, dirsToZip, output, password)
                                if (successfullyWroteZip) {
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
                                    return@async true
                                } else {
                                    GlobalScope.launch(Dispatchers.Main) {
                                        TtsSpeaker.error("zip write failed audio backup file $dirName")
                                    }
                                }
                                // This prevents a "A resource failed to call end"
                                // it.close()
                                output.close()
                            }
                            descriptor?.close()
                        }
                        return@async false
                    })
                }
                taskList.forEach { it.await() }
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
                    println("encrypted zip expectedCount $expectedCount actualCount $count")
                    false
                }
            } catch (e: Exception) {
                println("encrypted zip validation error $e")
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