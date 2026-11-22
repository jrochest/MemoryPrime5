package com.md

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.util.Log
import androidx.lifecycle.lifecycleScope
import com.md.AudioPlayer.Companion.sanitizePath
import com.md.composeModes.SettingsModeStateModel
import com.md.modesetters.TtsSpeaker.error
import com.md.utils.ToastSingleton
import dagger.hilt.android.qualifiers.ActivityContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.Random
import javax.inject.Inject
import kotlin.math.max

class AudioRecorder @Inject constructor(
    @ActivityContext val context: Context,
    private val audioPlayer: AudioPlayer,
    private val stateModel: SettingsModeStateModel,
) {
    val activity: SpacedRepeaterActivity by lazy {
        context as SpacedRepeaterActivity
    }
    private var recorder: MediaRecorder? = null
    private val path: String
    val generatedAudioFileNameWithExtension: String = (System.currentTimeMillis() / 100).toString() + sessionSuffixTwoDigitNumberWithExtension
    var isRecorded = false
    var isRecording = false
    var maxRecordingAmplitude = 0

    /** AudioRecorder that generates its own new from current time and suffix  */
    init {
        // Force the last two digits of the time to be the same to always write to the same dir.
        // To allow backups to exhibit some temporal locality and decrease the number of directory
        // specific zips that need to be updated.
        path = sanitizePath(generatedAudioFileNameWithExtension)
    }

    fun deleteFile() {
        if (isRecorded) {
            isRecorded = false
            val file = File(path)
            file.delete()
        }
    }

    /**
     * Stops a recording that has been previously started.
     *
     * [isRecorded] is only set to true if the resulting file is verified playable, so
     * callers can rely on it before persisting the filename onto a note.
     */
    @Throws(java.lang.Exception::class)
    fun stop() {
        // Null after use so a second stop() is a harmless no-op. Stopping an
        // already-released MediaRecorder throws IllegalStateException, which this method
        // would misread as a failed recording and delete the (good) file.
        val localRecorder = recorder ?: run {
            Log.w(TAG, "stop() called but recorder already stopped and released.")
            return
        }
        recorder = null
        var stopFailed = false
        try {
            isRecording = false
            localRecorder.stop()
        } catch (e: Exception) {
            // MediaRecorder.stop() throwing means no valid audio data was captured; the MP4
            // moov atom was never written, so any file on disk is unplayable.
            stopFailed = true
            Log.e(TAG, "Error during stop and release", e)
        } finally {
            try {
                localRecorder.release()
                val audioFileExists = File(path)
                if (stopFailed) {
                    audioFileExists.delete()
                } else if (audioFileExists.length() > 4_000_000) {
                    // Typically this means that the recording didn't stop correctly.
                    audioFileExists.delete()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Removed in finally", e)
            }
        }
        val audioFileExists = File(path)
        Log.d(TAG, "stop(): stopFailed=$stopFailed exists=${audioFileExists.exists()} " +
                "length=${audioFileExists.length()} maxRecordingAmplitude=$maxRecordingAmplitude")
        if (!audioFileExists.exists()) {
            ToastSingleton.getInstance().error(path + " does not exist!")
        } else if (audioFileExists.length() < 4000) {
            audioFileExists.delete()
            throw RecordingTooSmallException()

        } else if (maxRecordingAmplitude < 900) {
            // When I whisper reasonably loud the level is about 2000.
            audioFileExists.delete()
            throw RecordingTooQuiet()
        } else if (!hasPlayableAudioDuration(audioFileExists)) {
            // A file can pass the size check yet still be truncated or corrupt. Never mark
            // it recorded, or the note would save a filename that errors at review time.
            audioFileExists.delete()
            ToastSingleton.getInstance().error("Recording unplayable. Deleted. Record again.")
        } else {
            isRecorded = true
        }
    }

    private fun hasPlayableAudioDuration(file: File): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            durationMs != null && durationMs > 0
        } catch (e: Exception) {
            false
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // Ignore release failures.
            }
        }
    }

    /**
     * Starts a new recording.
     */
    @Throws(IOException::class)
    fun start() {
        start(false)
    }

    /**
     * Starts a new recording.
     */
    private fun start(isRetry: Boolean) {
        Log.d(TAG, "start(isRetry=$isRetry) path=$path")

        // Try write without checking if dir exists. Correct thing upon error.
        try {
            val localRecorder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                 MediaRecorder(context)
            } else {
                MediaRecorder()
            }
            recorder = localRecorder
            // This sounds better than default with Kimura boom mic.
            localRecorder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            localRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            // AAC-LC: the most broadly supported profile for MediaPlayer playback. AAC_ELD
            // (used for a while after testing with the Shokz headphones) has spottier decoder
            // support across devices and is a suspected source of intermittent playback
            // errors on notes recorded with it.
            localRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            localRecorder.setAudioChannels(1)
            localRecorder.setAudioEncodingBitRate(128000)
            localRecorder.setAudioSamplingRate(44100)
            localRecorder.setOutputFile(path)
            localRecorder.prepare()
            localRecorder.start()
            localRecorder.preferredDevice = stateModel.preferredMic.value
            isRecording = true

            activity.lifecycleScope.launch {
                while (isRecording) {
                    maxRecordingAmplitude = max(localRecorder.maxAmplitude, maxRecordingAmplitude)
                    delay(300)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error during start (isRetry=$isRetry)", e)
            // Release immediately: an unreleased MediaRecorder here holds onto the mic,
            // which was leaving every later recording attempt stuck failing the same way.
            try {
                recorder?.release()
            } catch (releaseException: Exception) {
                Log.e(TAG, "Error releasing after failed start", releaseException)
            }
            recorder = null

            val state = Environment.getExternalStorageState()
            if (state != Environment.MEDIA_MOUNTED) {
                error("SD Card is not mounted.  It is $state")
            }
            // make sure the directory we plan to store the recording in exists
            val directory = File(path).parentFile
            if (!directory.exists() && !directory.mkdirs()) {
                error("Path to file could not be created.")
            }
            if (!isRetry) {
                // Retry once after directory creation. A released mic can take a moment to
                // become available again, so give it a brief head start before retrying.
                Thread.sleep(200)
                start(true)
            } else {
                error("Could not start recording: $e")
            }
        }
    }

    suspend fun playFile() : Boolean {
       return audioPlayer.suspendPlayReturningTrueIfLoadedFileChanged(generatedAudioFileNameWithExtension)
    }

    companion object {
        private const val TAG = "AudioRecorder"
        private val sessionSuffixTwoDigitNumber = createSuffix()
        private val sessionSuffixTwoDigitNumberWithExtension = sessionSuffixTwoDigitNumber + ".m4a"
        private fun createSuffix(): String {
            val random = Random()

            // String with two digit ints between 00 and 99.
            return random.nextInt(10).toString() + "" + random.nextInt(10)
        }

        fun deleteFile(fileName: String?): Boolean {
            if (fileName.isNullOrBlank()) return true
            val path = sanitizePath(fileName)
            val file = File(path)
            return file.delete()
        }
    }
}