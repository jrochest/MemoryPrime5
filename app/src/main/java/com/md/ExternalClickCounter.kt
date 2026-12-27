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
        const val MAX_COMMAND_COUNT = 8

        fun nextCommand(current: Int): Int =
            if (current in 1 until MAX_COMMAND_COUNT) current + 1 else 1

        fun previousCommand(current: Int): Int =
            if (current in 2..MAX_COMMAND_COUNT) current - 1 else MAX_COMMAND_COUNT

        fun actionForTapCount(tapCount: Int): TapGroupAction? = when {
            tapCount <= 0 -> null
            tapCount == 1 -> TapGroupAction.STEP_FORWARD
            tapCount == 2 -> TapGroupAction.EXECUTE
            tapCount == 3 -> TapGroupAction.STEP_BACKWARD
            else -> TapGroupAction.CANCEL
        }

        fun commandAnnouncement(command: Int, isCurrentNoteMarked: Boolean = false): String = when (command) {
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

        fun commandDisplayLabel(command: Int, isCurrentNoteMarked: Boolean = false): String? = when (command) {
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
    }

    private fun processTapGroup(tapCount: Int, handler: PracticeModeStateHandler) {
        when (actionForTapCount(tapCount)) {
            TapGroupAction.STEP_FORWARD -> {
                pendingCommandCount = nextCommand(pendingCommandCount)
                handler.postponePlaybackRepeat()
                announcePendingCommand()
            }
            TapGroupAction.EXECUTE -> {
                if (pendingCommandCount == 0) {
                    pendingCommandCount = 1
                }
                executePendingCommand(handler)
            }
            TapGroupAction.STEP_BACKWARD -> {
                pendingCommandCount = previousCommand(pendingCommandCount)
                handler.postponePlaybackRepeat()
                announcePendingCommand()
            }
            TapGroupAction.CANCEL -> {
                pendingCommandCount = 0
                handler.postponePlaybackRepeat()
                TtsSpeaker.speak("cancelled")
            }
            null -> Unit
        }
    }

    private fun announcePendingCommand() {
        TtsSpeaker.speak(
            commandAnnouncement(
                pendingCommandCount,
                isCurrentNoteMarked = practiceModeHandler.isCurrentNoteMarkedForReview()
            )
        )
    }

    private fun executePendingCommand(handler: PracticeModeStateHandler) {
        val count = pendingCommandCount
        pendingCommandCount = 0 // Reset after execution

        val message: String? = when (count) {
            1 -> {
                handler.proceedWithGrade(4)
                null
            }
            2 -> {
                handler.proceedWithGrade(1)
                "bad"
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
            7 -> {
                handler.proceedWithGrade(5)
                "easy"
            }
            8 -> {
                handler.proceedWithGrade(2)
                "hard"
            }
            else -> {
                null
            }
        }
        message?.let { TtsSpeaker.speak(it) }
    }
}