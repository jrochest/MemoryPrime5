package com.md.workers

import kotlinx.coroutines.*
import java.io.File
import java.io.PrintWriter

object BackupToUsbManager {
    const val UPDATE_TIME_FILE_NAME = "updateTime.txt"

    /**
     * Writes the current epoch millis into [audioDirectory]/updateTime.txt.
     *
     * This is a suspend function so callers can await completion before reading
     * timestamps (avoids a race condition where the file is still being written
     * while the backup thread is already comparing modification times).
     */
    suspend fun markAudioDirectoryWithUpdateTime(audioDirectory: File) {
        withContext(Dispatchers.IO) {
            PrintWriter(File(audioDirectory, UPDATE_TIME_FILE_NAME)).use {
                it.println(System.currentTimeMillis())
            }
        }
    }
}
