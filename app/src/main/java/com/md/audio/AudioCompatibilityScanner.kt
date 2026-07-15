package com.md.audio

import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import java.io.File

/**
 * Scans recorded audio files and reports, per codec/AAC profile, how many of them this
 * device can actually play. Exists to diagnose intermittent playback errors caused by codec
 * compatibility — e.g. AAC-ELD recordings on devices whose decoders handle them poorly.
 */
object AudioCompatibilityScanner {

    data class Report(
        val scannedFileCount: Int,
        val playableCountByCodec: Map<String, Int>,
        val unplayableCountByCodec: Map<String, Int>,
        val unplayableFiles: List<String>,
    ) {
        fun summary(): String = buildString {
            appendLine("Scanned $scannedFileCount files.")
            (playableCountByCodec.keys + unplayableCountByCodec.keys).sorted().forEach { codec ->
                val playable = playableCountByCodec[codec] ?: 0
                val unplayable = unplayableCountByCodec[codec] ?: 0
                appendLine("$codec: $playable playable, $unplayable failed")
            }
            if (unplayableFiles.isNotEmpty()) {
                appendLine("Failing files (first ${unplayableFiles.size}):")
                unplayableFiles.forEach { appendLine(it) }
            }
        }
    }

    /**
     * Walks the AudioMemo numbered directories under [audioMemoRoot] and checks up to
     * [maxFilesToScan] recordings, newest first (filenames are timestamps).
     *
     * Playability is tested with a real MediaPlayer prepare, the same path review playback
     * uses, so expect roughly 50-200ms per file. Call from a background dispatcher.
     */
    fun scan(
        audioMemoRoot: File,
        maxFilesToScan: Int = 200,
        onProgress: ((scanned: Int, total: Int) -> Unit)? = null,
    ): Report {
        val audioFiles = audioMemoRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".m4a") }
            .sortedByDescending { it.name }
            .take(maxFilesToScan)
            .toList()

        val playableCountByCodec = mutableMapOf<String, Int>()
        val unplayableCountByCodec = mutableMapOf<String, Int>()
        val unplayableFiles = mutableListOf<String>()

        audioFiles.forEachIndexed { index, file ->
            val codec = describeCodec(file) ?: "unreadable container"
            if (isPlayable(file)) {
                playableCountByCodec.merge(codec, 1, Int::plus)
            } else {
                unplayableCountByCodec.merge(codec, 1, Int::plus)
                if (unplayableFiles.size < MAX_FAILING_FILES_LISTED) {
                    unplayableFiles.add(file.parentFile?.name + "/" + file.name)
                }
            }
            onProgress?.invoke(index + 1, audioFiles.size)
        }

        return Report(
            scannedFileCount = audioFiles.size,
            playableCountByCodec = playableCountByCodec,
            unplayableCountByCodec = unplayableCountByCodec,
            unplayableFiles = unplayableFiles,
        )
    }

    /** Returns e.g. "audio/mp4a-latm AAC-LC", or null if the container can't be read. */
    private fun describeCodec(file: File): String? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.path)
            var description: String? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue
                val profile = when {
                    format.containsKey(MediaFormat.KEY_AAC_PROFILE) ->
                        format.getInteger(MediaFormat.KEY_AAC_PROFILE)
                    format.containsKey(MediaFormat.KEY_PROFILE) ->
                        format.getInteger(MediaFormat.KEY_PROFILE)
                    else -> null
                }
                description = mime + (profile?.let { " " + aacProfileName(it) } ?: "")
                break
            }
            description
        } catch (e: Exception) {
            null
        } finally {
            extractor.release()
        }
    }

    private fun aacProfileName(profile: Int): String = when (profile) {
        MediaCodecInfo.CodecProfileLevel.AACObjectLC -> "AAC-LC"
        MediaCodecInfo.CodecProfileLevel.AACObjectELD -> "AAC-ELD"
        MediaCodecInfo.CodecProfileLevel.AACObjectHE -> "HE-AAC"
        MediaCodecInfo.CodecProfileLevel.AACObjectHE_PS -> "HE-AACv2"
        else -> "profile $profile"
    }

    private fun isPlayable(file: File): Boolean {
        val player = MediaPlayer()
        return try {
            player.setDataSource(file.path)
            player.prepare()
            player.duration > 0
        } catch (e: Exception) {
            false
        } finally {
            player.release()
        }
    }

    private const val MAX_FAILING_FILES_LISTED = 20
}
