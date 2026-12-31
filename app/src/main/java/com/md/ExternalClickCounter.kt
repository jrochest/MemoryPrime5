package com.md

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.lifecycleScope
import com.md.modesetters.PracticeModeStateHandler
import com.md.modesetters.TtsSpeaker
import com.md.utils.ClickToKeepAwakeProvider
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.*
import javax.inject.Inject

@ActivityScoped
class ExternalClickCounter
    @Inject
    constructor(
        private val practiceModeHandler: PracticeModeStateHandler,
        private val clickToKeepAwakeProvider: ClickToKeepAwakeProvider,
    ) {

    @ActivityContext @Inject lateinit var context: Context
    val activity: SpacedRepeaterActivity by lazy {
        context as SpacedRepeaterActivity
    }

    inner class PressGroupInstanceData {
        val isInClickToKeepAwakeMode = clickToKeepAwakeProvider.oneClickToScreenOn.value
        var pressGroupCount = 1
            private set

        fun incrementCount() {
            pressGroupCount++
        }
    }

    private var pressGroupLastPressMs: Long = 0
    private var pressGroupLastPressEventMs: Long = 0
    private var pressGroupInstanceData: PressGroupInstanceData? = null

    private var currentJob: Job? = null

    // Accumulates slow clicks to determine which command to execute
    val pendingCommandCountFlow = kotlinx.coroutines.flow.MutableStateFlow(0)
    var pendingCommandCount: Int
        get() = pendingCommandCountFlow.value
        set(value) { pendingCommandCountFlow.value = value }

    // Tracks which side (Question vs Answer) the current pending command index belongs to.
    private var pendingCommandIsAnswerMode: Boolean? = null

    fun clearPendingCommand() {
        pendingCommandCount = 0
        pendingCommandIsAnswerMode = null
    }

    // Using 500ms for mapping rapid clicks, based on user input
    private val rapidClickGapMs = 500L

    fun handleRhythmUiTaps(eventTimeMs: Long, ignoredMaxGapMs: Long): Boolean {
        val handler = practiceModeHandler
        // Postpone automatic Q/A playback repeat right away so menu tap TTS never overlaps.
        handler.postponePlaybackRepeat()
        currentJob?.cancel()
        currentJob = null
        var pressGroupInstanceDataLocal = pressGroupInstanceData
        val currentTimeMs = SystemClock.uptimeMillis()
        if (pressGroupInstanceDataLocal == null) {
            pressGroupInstanceDataLocal = PressGroupInstanceData()
            this.pressGroupInstanceData = pressGroupInstanceDataLocal
        } else if (pressGroupLastPressEventMs + rapidClickGapMs < eventTimeMs) {
            // Gap larger than 500ms means previous tap group ended.
            // Reset tap count for the new rapid click group.
            pressGroupInstanceDataLocal = PressGroupInstanceData()
            this.pressGroupInstanceData = pressGroupInstanceDataLocal
        } else {
            pressGroupInstanceDataLocal.incrementCount()
        }
        pressGroupLastPressEventMs = eventTimeMs
        pressGroupLastPressMs = currentTimeMs

        val pressGroupCount = pressGroupInstanceDataLocal.pressGroupCount

        currentJob = activity.lifecycleScope.launch(Dispatchers.Main) {
            @Suppress("DeferredResultUnused")
            async { activity.lowVolumeClickTone() }

            delay(rapidClickGapMs)

            if (!isActive) return@launch

            // Handle click-to-keep-awake mode first.
            if (pressGroupInstanceDataLocal.isInClickToKeepAwakeMode) {
                handler.postponePlaybackRepeat()
                TtsSpeaker.speak("awake")
                clickToKeepAwakeProvider.disableOneClickToStayAwakeMode()
                return@launch
            }

            processTapGroup(pressGroupCount, handler)
        }

        return true
    }

    enum class TapGroupAction {
        STEP_FORWARD,
        EXECUTE,
        STEP_BACKWARD,
        CANCEL,
    }

    companion object {
        const val QUESTION_MAX_COMMAND_COUNT = 6
        const val ANSWER_MAX_COMMAND_COUNT = 8
        const val MAX_COMMAND_COUNT = ANSWER_MAX_COMMAND_COUNT

        fun maxCommandCount(isAnswerMode: Boolean = true): Int =
            if (isAnswerMode) ANSWER_MAX_COMMAND_COUNT else QUESTION_MAX_COMMAND_COUNT

        fun nextCommand(current: Int, isAnswerMode: Boolean = true): Int {
            val max = maxCommandCount(isAnswerMode)
            return if (current in 1 until max) current + 1 else 1
        }

        fun previousCommand(current: Int, isAnswerMode: Boolean = true): Int {
            val max = maxCommandCount(isAnswerMode)
            return if (current in 2..max) current - 1 else max
        }

        fun actionForTapCount(tapCount: Int): TapGroupAction? = when {
            tapCount <= 0 -> null
            tapCount == 1 -> TapGroupAction.STEP_FORWARD
            tapCount == 2 -> TapGroupAction.EXECUTE
            tapCount == 3 -> TapGroupAction.STEP_BACKWARD
            else -> TapGroupAction.CANCEL
        }

        /**
         * Spoken menu announcement for [command]:
         * - Question mode (1..6): 1=proceed, 2=hint, 3=back, 4=postpone, 5=mark/unmark, 6=delete
         * - Answer mode   (1..8): 1=good, 2=bad, 3=back, 4=postpone, 5=mark/unmark, 6=delete, 7=easy, 8=hard
         */
        fun commandAnnouncement(
            command: Int,
            isCurrentNoteMarked: Boolean = false,
            isAnswerMode: Boolean = true,
        ): String = if (isAnswerMode) {
            when (command) {
                1 -> "good"
                2 -> "bad"
                3 -> "back"
                4 -> "postpone"
                5 -> if (isCurrentNoteMarked) "unmark" else "mark"
                6 -> "delete"
                7 -> "easy"
                8 -> "hard"
                else -> "unknown command"
            }
        } else {
            when (command) {
                1 -> "proceed"
                2 -> "hint"
                3 -> "back"
                4 -> "postpone"
                5 -> if (isCurrentNoteMarked) "unmark" else "mark"
                6 -> "delete"
                else -> "unknown command"
            }
        }

        fun commandDisplayLabel(
            command: Int,
            isCurrentNoteMarked: Boolean = false,
            isAnswerMode: Boolean = true,
        ): String? = if (isAnswerMode) {
            when (command) {
                1 -> "Good"
                2 -> "Bad"
                3 -> "Back"
                4 -> "Postpone"
                5 -> if (isCurrentNoteMarked) "Unmark" else "Mark"
                6 -> "Delete"
                7 -> "Easy"
                8 -> "Hard"
                else -> null
            }
        } else {
            when (command) {
                1 -> "Proceed"
                2 -> "Hint"
                3 -> "Back"
                4 -> "Postpone"
                5 -> if (isCurrentNoteMarked) "Unmark" else "Mark"
                6 -> "Delete"
                else -> null
            }
        }
    }

    private fun syncModeIfChanged(isAnswerMode: Boolean) {
        if (pendingCommandIsAnswerMode != null && pendingCommandIsAnswerMode != isAnswerMode) {
            pendingCommandCount = 0
        }
        pendingCommandIsAnswerMode = isAnswerMode
    }

    private fun processTapGroup(tapCount: Int, handler: PracticeModeStateHandler) {
        val isAnswerMode = handler.isCurrentPartAnswer()
        syncModeIfChanged(isAnswerMode)

        when (actionForTapCount(tapCount)) {
            TapGroupAction.STEP_FORWARD -> {
                pendingCommandCount = nextCommand(pendingCommandCount, isAnswerMode = isAnswerMode)
                handler.postponePlaybackRepeat()
                announcePendingCommand(isAnswerMode)
            }
            TapGroupAction.EXECUTE -> {
                if (pendingCommandCount == 0) {
                    pendingCommandCount = 1
                }
                executePendingCommand(handler, isAnswerMode)
            }
            TapGroupAction.STEP_BACKWARD -> {
                pendingCommandCount = previousCommand(pendingCommandCount, isAnswerMode = isAnswerMode)
                handler.postponePlaybackRepeat()
                announcePendingCommand(isAnswerMode)
            }
            TapGroupAction.CANCEL -> {
                pendingCommandCount = 0
                pendingCommandIsAnswerMode = null
                handler.postponePlaybackRepeat()
                TtsSpeaker.speak("cancelled")
            }
            null -> Unit
        }
    }

    private fun announcePendingCommand(isAnswerMode: Boolean) {
        TtsSpeaker.speak(
            commandAnnouncement(
                pendingCommandCount,
                isCurrentNoteMarked = practiceModeHandler.isCurrentNoteMarkedForReview(),
                isAnswerMode = isAnswerMode,
            )
        )
    }

    private fun executePendingCommand(handler: PracticeModeStateHandler, isAnswerMode: Boolean) {
        val count = pendingCommandCount
        pendingCommandCount = 0 // Reset after execution
        pendingCommandIsAnswerMode = null

        if (!isAnswerMode) {
            val message: String? = when (count) {
                1 -> {
                    handler.proceedWithGrade(4)
                    null
                }
                2 -> {
                    handler.revealNextHintStepForCurrentNote(speakHint = true)
                    null
                }
                3 -> {
                    handler.undo()
                    "back"
                }
                4 -> {
                    handler.postponeNote(true)
                    "postponed"
                }
                5 -> {
                    handler.postponePlaybackRepeat()
                    when (handler.toggleMarkCurrentNoteForReview()) {
                        true -> "marked"
                        false -> "unmarked"
                        null -> "no note to mark"
                    }
                }
                6 -> {
                    handler.deleteNote()
                    "deleted, double tap to continue"
                }
                else -> null
            }
            message?.let { TtsSpeaker.speak(it) }
            return
        }

        when (count) {
            1 -> {
                handler.proceedWithGrade(4) { cappedAnnouncement ->
                    cappedAnnouncement?.let { TtsSpeaker.speak(it) }
                }
            }
            2 -> {
                handler.proceedWithGrade(1)
                TtsSpeaker.speak("bad")
            }
            3 -> {
                handler.undo()
                TtsSpeaker.speak("back")
            }
            4 -> {
                handler.postponeNote(true)
                TtsSpeaker.speak("postponed")
            }
            5 -> {
                handler.postponePlaybackRepeat()
                val msg = when (handler.toggleMarkCurrentNoteForReview()) {
                    true -> "marked"
                    false -> "unmarked"
                    null -> "no note to mark"
                }
                TtsSpeaker.speak(msg)
            }
            6 -> {
                handler.deleteNote()
                TtsSpeaker.speak("deleted, double tap to continue")
            }
            7 -> {
                handler.proceedWithGrade(5) { cappedAnnouncement ->
                    TtsSpeaker.speak(cappedAnnouncement ?: "easy")
                }
            }
            8 -> {
                handler.proceedWithGrade(2) { cappedAnnouncement ->
                    TtsSpeaker.speak(cappedAnnouncement ?: "hard")
                }
            }
            else -> Unit
        }
    }
}
