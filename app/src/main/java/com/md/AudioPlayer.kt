@file:OptIn(ExperimentalCoroutinesApi::class)

package com.md

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.util.LruCache
import com.md.modesetters.TtsSpeaker
import com.md.utils.ToastSingleton
import com.md.application.DefaultDispatcher
import com.md.composeModes.SettingsModeStateModel
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.Exception
import javax.inject.Inject
import kotlin.coroutines.resume

@ActivityScoped
class AudioPlayer @Inject constructor(
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
    private val stateModel: SettingsModeStateModel,
) {
    private var focusedPlayer: MediaPlayerForASingleFile? = null
    private var playbackSpeedBaseOnErrorRates = 1.5f

    private var wantsToPlay = false
        get() = field
        set(value) {
            field = value
        }

    data class ValidatedAudioFileName(val originalMediaFile: String)

    /**
     * Preloads the file and returns true if successful. False if successful.
     * Preloading tends to take 100 milliseconds to load if a new MediaPlayer is needed.
     * Returning an existing player is trivial (1 milliseconds max)
     */
    suspend fun preload(originalMediaFile: String): MediaPlayerForASingleFile? {
        val path = sanitizePath(originalMediaFile)
        // Retrieve from map prior to adding to catch without validating, but always validate
        // prior to adding to cache.
        val validatedFile = ValidatedAudioFileName(path)
        val oldPlayer = fileToMediaPlayerCache.get(validatedFile)
        if (oldPlayer != null && !oldPlayer.isCleanedUp) {
            return oldPlayer
        }

        // Verify the new file exists prior to switching to it.
        val audioFile = File(path)
        val exists = withContext(defaultDispatcher) {
            if (!audioFile.exists()) {
                TtsSpeaker.speak("Missing audio file")
                // This seem like it might be using a branch newly recorded file when it
                // messes up. The missing file it found was:
                // com.jrochest.mp.debug/files/com.md.MemoryPrime/AudioMemo/46/1661565629946.m4a
                // which did not exist.
                System.err.println("$path does not exist. original $originalMediaFile")
                return@withContext false
            }
            true
        }
        if (!exists) {
            return null
        }

        val newPlayer = withContext(defaultDispatcher) {
            // Example time to execute call this call in milliseconds:
            // 194 (first call is the slowest typically)
            // 68, 42,82, 59, 89...
            MediaPlayerForASingleFile(validatedFile)
        }
        fileToMediaPlayerCache.put(validatedFile, newPlayer)
        return newPlayer
    }

    private val fileToMediaPlayerCache =
        object : LruCache<ValidatedAudioFileName, MediaPlayerForASingleFile>(20) {
            override fun entryRemoved(
                evicted: Boolean,
                key: ValidatedAudioFileName,
                oldValue: MediaPlayerForASingleFile,
                newValue: MediaPlayerForASingleFile?
            ) {
                super.entryRemoved(evicted, key, oldValue, newValue)
                oldValue.cleanup()
            }
        }


    /** A wrapper for a combination of a file and media player. */
    inner class MediaPlayerForASingleFile(val fileName: ValidatedAudioFileName) {
        var hasCompletedPlaybackSinceBecomingPrimary: Boolean = false
        var isCleanedUp: Boolean = false
            private set
        private var isAwaitingCompletion = false
        private var releasePending = false
        val mediaPlayer = MediaPlayer()
        private var loudnessEnhancer: LoudnessEnhancer? = null

        init {
            try {
                with(mediaPlayer) {
                    if (stateModel.increaseLoudness.value) {
                        // Assign the field (not a shadowing local) so cleanup() releases it.
                        // AudioEffect instances are a limited system-wide resource.
                        loudnessEnhancer = LoudnessEnhancer(audioSessionId).apply {
                            // As of 2024 Q1 this does increase volume.
                            // 7000 is easily perceivable as loader than 700, and 0 easily
                            // perceivable as quieter than 700. This also makes the audio sound
                            // less clear at high values.
                            setTargetGain(700)
                            enabled = true
                        }
                    }

                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .build()
                    )
                    setDataSource(fileName.originalMediaFile)
                    prepare()

                    // Note playback crashes without this.
                    playbackParams = playbackParams.setSpeed(
                        if (stateModel.speedUpPlayback.value) playbackSpeedBaseOnErrorRates else 1f
                    )

                    isLooping = false
                    pause()
                }
            } catch (e: Exception) {
                // A half-constructed player (e.g. prepare() failed on a corrupt file) still
                // holds native resources; release before letting the failure propagate.
                releaseNow()
                throw e
            }
        }

        /**
         * Starts playback from the beginning and suspends until it finishes.
         *
         * @return true if playback completed, false if the MediaPlayer reported an error.
         */
        suspend fun playAndAwaitCompletion(): Boolean {
            isAwaitingCompletion = true
            try {
                return suspendCancellableCoroutine { continuation ->
                    fun detachListeners() {
                        mediaPlayer.setOnCompletionListener(null)
                        mediaPlayer.setOnErrorListener(null)
                    }
                    mediaPlayer.setOnCompletionListener {
                        detachListeners()
                        if (continuation.isActive) continuation.resume(true)
                    }
                    mediaPlayer.setOnErrorListener { _, what, _ ->
                        // Android MediaPlayer Error -38 typically indicates an Invalid State
                        // Exception from the native multimedia framework. Once a player errors
                        // it stays broken; the caller evicts it and retries with a fresh one.
                        println("OnErrorListener: $what")
                        TtsSpeaker.speak("playback error $what")
                        detachListeners()
                        if (continuation.isActive) continuation.resume(false)
                        true
                    }
                    continuation.invokeOnCancellation { detachListeners() }
                    // The listeners must be attached before start() so that a very short file
                    // can't complete before anyone is listening, which would suspend forever.
                    try {
                        mediaPlayer.seekTo(0)
                        mediaPlayer.start()
                    } catch (e: IllegalStateException) {
                        detachListeners()
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
            } finally {
                isAwaitingCompletion = false
                if (releasePending) releaseNow()
            }
        }

        fun cleanup() {
            isCleanedUp = true
            if (isAwaitingCompletion) {
                // Evicted from the cache mid-playback. Releasing now would kill the audio and
                // strand the awaiting coroutine, so defer until playback finishes.
                releasePending = true
                return
            }
            releaseNow()
        }

        private fun releaseNow() {
            // Release the effect before its audio session disappears with the player.
            loudnessEnhancer?.release()
            loudnessEnhancer = null
            mediaPlayer.release()
        }
    }

    /**
     * Plays the audio for the given [audioFileName].
     *
     * @return Whether the file was successfully played.
     */
    suspend fun suspendPlayReturningTrueIfLoadedFileChanged(
        audioFileName: String?,
    ): Boolean {
        if (audioFileName == null) {
            ToastSingleton.getInstance()
                .error("Null file path. You should probably delete this note Jacob.")
            return false
        }
        // A player that reports an error stays broken until released, so on failure it is
        // evicted from the cache and one retry happens with a freshly created player.
        for (attempt in 1..2) {
            val localCurrentPlayer = try {
                preload(audioFileName)
            } catch (e: Exception) {
                // MediaPlayer creation or prepare() failed (IOException, IllegalStateException).
                e.printStackTrace()
                if (attempt == 2) {
                    TtsSpeaker.speak(
                        "Error loading audio file. Delete or record again: " + e.message)
                }
                continue
            } ?: return false // The file is missing; retrying cannot help.

            val fileNeededToBeFreshlyLoaded = localCurrentPlayer != focusedPlayer
            if (fileNeededToBeFreshlyLoaded) {
                pauseFocusedPlayer()
                focusedPlayer = localCurrentPlayer
                localCurrentPlayer.hasCompletedPlaybackSinceBecomingPrimary = false
            }

            if (localCurrentPlayer.playAndAwaitCompletion()) {
                localCurrentPlayer.hasCompletedPlaybackSinceBecomingPrimary = true
                return fileNeededToBeFreshlyLoaded
            }

            if (focusedPlayer == localCurrentPlayer) {
                focusedPlayer = null
            }
            // Eviction triggers entryRemoved, which releases the broken player.
            fileToMediaPlayerCache.remove(localCurrentPlayer.fileName)
        }
        return false
    }

    fun pause() {
        wantsToPlay = false
        pauseFocusedPlayer()
    }

    private fun pauseFocusedPlayer() {
        val player = focusedPlayer ?: return
        if (player.isCleanedUp) return
        try {
            if (player.mediaPlayer.isPlaying) {
                player.mediaPlayer.pause()
            }
        } catch (e: IllegalStateException) {
            // The player was released or is in an error state; there is nothing to pause.
        }
    }

    companion object {
        private const val NUMBER_OF_DIRS = 100

        @JvmStatic
        fun getAudioDirectory(filename: String): String {
            var basename = filename.replace(".m4a", "")
            // Cut off the negative sign. Just used for dir name.
            basename = basename.substring(1)
            val fileInNumberForm = basename.toLong()
            val whichDirToPutIn = (fileInNumberForm % NUMBER_OF_DIRS).toInt()
            // make this more general some day.
            val zeroPadding: String = if (whichDirToPutIn < 10) {
                "0"
            } else {
                ""
            }
            val twoCharDirectoryString = "$zeroPadding$whichDirToPutIn/"
            return DbContants.getAudioLocation() + twoCharDirectoryString
        }

        @JvmStatic
        fun sanitizePath(fileName: String): String {
            var fullPathPlusFileName = getAudioDirectory(fileName) + fileName
            if (!fullPathPlusFileName.contains("m4a")) {
                fullPathPlusFileName += ".m4a"
                TtsSpeaker.error("m4a had to be concatenated")
            }
            return fullPathPlusFileName
        }
    }
}