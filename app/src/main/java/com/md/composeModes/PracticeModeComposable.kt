package com.md.composeModes

import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.md.AudioRecorder
import com.md.ExternalClickCounter
import com.md.RecordingTooQuiet
import com.md.RecordingTooSmallException
import com.md.SpacedRepeaterActivity
import com.md.modesetters.PracticeModeStateHandler
import com.md.composeModes.WorkingMemoryScreen.LARGE_TAP_AREA_LABEL
import com.md.composeStyles.ButtonStyles
import com.md.modesetters.DeckLoadManager
import com.md.modesetters.NoteLocale
import com.md.modesetters.NoteSideText
import com.md.modesetters.NoteTtsText
import com.md.modesetters.ProgressiveAnswerHint
import com.md.modesetters.TtsSpeaker
import com.md.provider.AbstractNote
import com.md.utils.KeepScreenOn
import com.md.viewmodel.InteractionModelFlowProvider
import com.md.viewmodel.InteractionType
import com.md.viewmodel.TopModeFlowProvider
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Provider

object WorkingMemoryScreen {
    const val MAX_FONT_SIZE = 36
    const val MAX_TAP_GAP_DURATION_TO_DELETE_MILLIS = 300
    val LARGE_TAP_AREA_LABEL = """
Tap Navigation Guide:
• Immediate Double Tap = Proceed (Question) / Good (Answer)
• Single tap slowly to step forward through options (voice confirms)
• Triple tap to step backward through options
• Double tap to execute selected option
• Quadruple tap (4+) to cancel anytime

Question Mode (1–6):
1: Proceed (flip to Answer)
2: Hint (speaks progressive NATO/letter hint)
3: Back / Undo
4: Postpone
5: Mark / Unmark
6: Delete

Answer Mode (1–8):
1: Good (capped to Hard if light hint used)
2: Bad (Again — re-queues ~10 cards ahead)
3: Back / Undo
4: Postpone
5: Mark / Unmark
6: Delete
7: Easy (capped if hint used)
8: Hard (capped to Again if >=50% hint revealed)
""".trimMargin()
}

enum class PracticeMode {
    Recording,
    Deleting,
    Marking,
    RecordingFeedback,
    Practicing
}

@ActivityScoped
class PracticeModeViewModel @Inject constructor() {
    data class HintRevealState(val noteId: Int, val step: Int)

    val practiceStateFlow = MutableStateFlow(PracticeMode.Practicing)
    val hasPlayedCurrentNotePartOrIgnoredAProceed = MutableStateFlow(false)
    val hintRevealStateFlow = MutableStateFlow<HintRevealState?>(null)
    val activeNoteHintUsedStepFlow = MutableStateFlow<HintRevealState?>(null)

    data class Metrics(
        val notesPracticed: Int,
        val remainingInQueue: Int
    )

    val metricsFlow = MutableStateFlow(Metrics(0, 0))
}

@ActivityScoped
class PracticeModeComposerManager @Inject constructor(
    @ActivityContext val context: Context,
    private val practiceModeViewModel: PracticeModeViewModel,
    private val stateModel: PracticeModeStateHandler,
    private val topModeProvider: TopModeFlowProvider,
    private val interactionProvider: InteractionModelFlowProvider,
    val currentNotePartManager: CurrentNotePartManager,
    private val deckLoadManager: DeckLoadManager,
    private val keepScreenOn: KeepScreenOn,
    private var externalClickCounter: ExternalClickCounter,
    private val audioRecorderProvider: Provider<AudioRecorder>,
    private val aiNotesNavigationState: AiNotesNavigationState,
) {

    val activity: SpacedRepeaterActivity by lazy {
        context as SpacedRepeaterActivity
    }

    init {
        activity.lifecycleScope.launch {
            topModeProvider.modeModel.collect { mode ->
                if (mode == Mode.Practice) {
                    stateModel.onSwitchToMode()
                }
            }
        }
    }

    @Composable
    fun compose() {
        val pendingCommandCount = externalClickCounter.pendingCommandCountFlow.collectAsState().value
        PracticeModeComposable(
            onEnableRecordMode = {
                activity.lifecycleScope.launch {
                    interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                    activity.lowVolumeClickTone()
                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Recording
                    keepScreenOn.keepScreenOn()
                }
            },
            onDisabledRecordMode = {
                activity.lifecycleScope.launch {
                    interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                    activity.lowVolumeClickTone()
                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                    keepScreenOn.keepScreenOn()
                }
            },
            onDeleteTap = {
                interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                keepScreenOn.keepScreenOn()
                stateModel.deleteNote()
            },
            onMarkTap = {
                interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                keepScreenOn.keepScreenOn()
                stateModel.postponePlaybackRepeat()
                activity.lowVolumeClickTone()
                TtsSpeaker.speak("Mark mode", lowVolume = true)
                practiceModeViewModel.practiceStateFlow.value = PracticeMode.Marking
            },
            onMarkLongPress = {
                interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                keepScreenOn.keepScreenOn()
                activity.lowVolumeClickTone()
                val msg = when (stateModel.toggleMarkCurrentNoteForReview()) {
                    true -> "marked"
                    false -> "unmarked"
                    null -> "no note to mark"
                }
                TtsSpeaker.speak(msg)
            },
            onHintTap = {
                interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                keepScreenOn.keepScreenOn()
                activity.lowVolumeClickTone()
                stateModel.revealNextHintStepForCurrentNote()
            },
            onMiddleButtonTapInPracticeMode = {
                interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                keepScreenOn.keepScreenOn()
                externalClickCounter.handleRhythmUiTaps(
                    SystemClock.uptimeMillis(),
                    SpacedRepeaterActivity.PRESS_GROUP_MAX_GAP_MS_SCREEN
                )
            },
            practiceMode = practiceModeViewModel.practiceStateFlow.collectAsState().value,
            pendingCommandCount = pendingCommandCount,
            currentNotePartManager = currentNotePartManager
        )
    }


    @Composable
    fun PracticeModeComposable(
        onEnableRecordMode: () -> Unit = { },
        onDisabledRecordMode: () -> Unit = { },
        onDeleteTap: () -> Unit = {},
        onMarkTap: () -> Unit = {},
        onMarkLongPress: () -> Unit = {},
        onHintTap: () -> Unit = {},
        onMiddleButtonTapInPracticeMode: () -> Unit = {},
        practiceMode: PracticeMode,
        pendingCommandCount: Int = 0,
        currentNotePartManager: CurrentNotePartManager
    ) {

        val noteState = currentNotePartManager.noteStateFlow.collectAsState()
        val notePart = noteState.value?.notePart
        val isAnswerMode = notePart?.partIsAnswer == true
        val hintRevealState = practiceModeViewModel.hintRevealStateFlow.collectAsState().value
        val activeNoteHintUsed = practiceModeViewModel.activeNoteHintUsedStepFlow.collectAsState().value
        val coroutineScope = rememberCoroutineScope()

        LaunchedEffect(noteState.value?.currentNote?.id, isAnswerMode) {
            externalClickCounter.clearPendingCommand()
        }

        // Holds active/recorded voice feedback clips while in PracticeMode.RecordingFeedback.
        var pendingFeedbackRecorder by remember { mutableStateOf<AudioRecorder?>(null) }
        var savableFeedbackRecorder by remember { mutableStateOf<AudioRecorder?>(null) }
        var isRecordingFeedback by remember { mutableStateOf(false) }

        fun discardPendingFeedbackRecording() {
            pendingFeedbackRecorder?.let { rec ->
                try {
                    rec.stop()
                } catch (_: Exception) {
                }
                rec.deleteFile()
            }
            pendingFeedbackRecorder = null
            savableFeedbackRecorder?.deleteFile()
            savableFeedbackRecorder = null
            isRecordingFeedback = false
        }

        DisposableEffect(practiceMode) {
            onDispose {
                if (practiceMode == PracticeMode.RecordingFeedback) {
                    discardPendingFeedbackRecording()
                }
            }
        }

        // Choose button color based on click mode for visual feedback
        val modeColor = when {
            !isAnswerMode && pendingCommandCount == 2 -> ButtonStyles.ImportantButtonColor()
            pendingCommandCount in listOf(0, 1, 3, 7) -> ButtonStyles.MediumImportanceButtonColor()
            pendingCommandCount in listOf(2, 4, 8) -> ButtonStyles.SecondaryModeButtonColor()
            pendingCommandCount == 5 -> ButtonStyles.ImportantButtonColor()
            pendingCommandCount == 6 -> ButtonStyles.DangerButtonColor()
            else -> ButtonStyles.MediumImportanceButtonColor()
        }

        Column(
            verticalArrangement = Arrangement.Top,
            horizontalAlignment = Alignment.Start
        ) {

            val largeButtonModifier = Modifier
                .fillMaxHeight(fraction = .7f)
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(4.dp)

            // LARGE BUTTON.
            @Composable
            fun showRepState() {
                val metrics = practiceModeViewModel.metricsFlow.collectAsState().value
                Text(
                    text = "Reps: ${metrics.notesPracticed}",
                    style = MaterialTheme.typography.displayMedium
                )
                Text(
                    text = "Remaining: ${metrics.remainingInQueue}",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (notePart == null) {
                Box(modifier = largeButtonModifier) {
                    MiddlePracticeButton(
                        Modifier.fillMaxSize(), onMiddleButtonTapInPracticeMode,
                        colors = modeColor
                    ) {
                        showRepState()
                        Text(
                            text = "Tap for next deck",
                            style = MaterialTheme.typography.displayLarge
                        )
                    }
                    val pendingCommandLabel = ExternalClickCounter.commandDisplayLabel(
                        pendingCommandCount,
                        isAnswerMode = false,
                    )
                    if (pendingCommandLabel != null) {
                        PendingCommandBadge(
                            commandCount = pendingCommandCount,
                            label = pendingCommandLabel,
                            isAnswerMode = false,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(12.dp)
                        )
                    }
                }
                return
            }


            when (practiceMode) {
                PracticeMode.Practicing -> {
                    var showTapCounts by remember { mutableStateOf(false) }

                    Box(modifier = largeButtonModifier) {
                        MiddlePracticeButton(
                            Modifier.fillMaxSize(), onMiddleButtonTapInPracticeMode,
                            colors = modeColor
                        ) {
                            if (showTapCounts) {
                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(44.dp))
                                Text(
                                    text = LARGE_TAP_AREA_LABEL,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState())
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            } else {
                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(60.dp))
                                showRepState()

                                val isAnswer = notePart.partIsAnswer
                                val currentNote = noteState.value?.currentNote
                                val sideText = NoteTtsText.forPart(currentNote, isAnswer)
                                val answerHintSource = NoteTtsText.forAnswer(currentNote).textForProgressiveHint

                                Text(
                                    text = if (isAnswer) "Answer" else "Question",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                val partLocaleBadge = NoteLocale.shortBadge(
                                    if (isAnswer) currentNote?.answerLocale else currentNote?.questionLocale
                                )
                                val ttsForPart = if (isAnswer) {
                                    currentNote?.isUseTtsForAnswer == true
                                } else {
                                    currentNote?.isUseTtsForQuestion == true
                                }
                                val approvedPartText = if (isAnswer) {
                                    currentNote?.aiSuggestedAnswer
                                } else {
                                    currentNote?.aiSuggestedQuestion
                                }
                                val partHasApprovedImprovement = !approvedPartText.isNullOrBlank() && (
                                    currentNote?.aiSuggestionStatus == AbstractNote.AI_STATUS_APPROVED ||
                                        (currentNote?.aiSuggestionStatus == AbstractNote.AI_STATUS_NONE && ttsForPart)
                                    )
                                if (partHasApprovedImprovement) {
                                    val statusText = when {
                                        ttsForPart && partLocaleBadge != null -> "✨ Improved (TTS • $partLocaleBadge)"
                                        ttsForPart -> "✨ Improved (TTS)"
                                        partLocaleBadge != null -> "✨ Improved ($partLocaleBadge)"
                                        else -> "✨ Improved"
                                    }
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary
                                    )
                                } else if (partLocaleBadge != null) {
                                    Text(
                                        text = if (ttsForPart) "🌐 TTS • $partLocaleBadge" else "🌐 $partLocaleBadge",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary
                                    )
                                }

                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.weight(1f))

                                if (sideText.primaryDisplayText.isNotEmpty()) {
                                    DualNoteTextDisplay(
                                        sideText = sideText,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp),
                                    )
                                }

                                val currentHintStep = if (!isAnswer &&
                                    currentNote != null &&
                                    hintRevealState?.noteId == currentNote.id
                                ) {
                                    hintRevealState.step
                                } else {
                                    0
                                }
                                val revealedHintText = if (currentHintStep > 0) {
                                    ProgressiveAnswerHint.hintForStep(
                                        answerHintSource,
                                        currentHintStep
                                    )
                                } else {
                                    null
                                }
                                if (!revealedHintText.isNullOrBlank()) {
                                    androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(12.dp))
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.padding(horizontal = 16.dp)
                                    ) {
                                        Text(
                                            text = "💡 Hint: $revealedHintText",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                } else if (isAnswer &&
                                    currentNote != null &&
                                    activeNoteHintUsed?.noteId == currentNote.id &&
                                    activeNoteHintUsed.step > 0
                                ) {
                                    val resolution = ProgressiveAnswerHint.resolveGradeForHint(
                                        requestedGrade = 4,
                                        answerText = answerHintSource,
                                        hintStep = activeNoteHintUsed.step,
                                    )
                                    val capLabel = when (resolution.reason) {
                                        ProgressiveAnswerHint.HintGradeCapReason.CAPPED_AGAIN_HEAVY_HINT ->
                                            "💡 Heavy hint used · Graded Again"
                                        ProgressiveAnswerHint.HintGradeCapReason.CAPPED_HARD_LIGHT_HINT ->
                                            "💡 Hint used · Good/Easy capped to Hard"
                                        ProgressiveAnswerHint.HintGradeCapReason.NONE -> null
                                    }
                                    if (capLabel != null) {
                                        androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(12.dp))
                                        Surface(
                                            color = MaterialTheme.colorScheme.tertiaryContainer,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.padding(horizontal = 16.dp)
                                        ) {
                                            Text(
                                                text = capLabel,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                                textAlign = TextAlign.Center
                                            )
                                        }
                                    }
                                }

                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.weight(1f))
                            }
                        }

                        val activeNote = noteState.value?.currentNote
                        if (activeNote?.isMarkedForReview == true) {
                            @OptIn(ExperimentalMaterial3Api::class)
                            AssistChip(
                                onClick = {
                                    aiNotesNavigationState.focusedNoteId.value = activeNote.id
                                    topModeProvider.modeModel.value = Mode.AiNoteReview
                                },
                                label = {
                                    val label = when {
                                        activeNote.hasAiFeedbackAudio() -> "🚩 Marked (🎙️ note)"
                                        activeNote.aiFeedback?.contains(PracticeModeStateHandler.AMBIGUOUS_TAG, ignoreCase = true) == true ->
                                            "🚩 Marked (Ambiguous)"
                                        else -> "🚩 Marked for review"
                                    }
                                    Text(label)
                                },
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                            )
                        } else if (activeNote?.aiSuggestionStatus == AbstractNote.AI_STATUS_PENDING) {
                            @OptIn(ExperimentalMaterial3Api::class)
                            AssistChip(
                                onClick = {
                                    aiNotesNavigationState.focusedNoteId.value = activeNote.id
                                    topModeProvider.modeModel.value = Mode.AiNoteReview
                                },
                                label = { Text("✨ Improvement available") },
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                            )
                        }

                        // Active single-tap option badge + Info icon in top-right corner
                        Row(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val pendingCommandLabel = ExternalClickCounter.commandDisplayLabel(
                                pendingCommandCount,
                                isCurrentNoteMarked = activeNote?.isMarkedForReview == true,
                                isAnswerMode = isAnswerMode,
                            )
                            if (pendingCommandLabel != null) {
                                PendingCommandBadge(
                                    commandCount = pendingCommandCount,
                                    label = pendingCommandLabel,
                                    isAnswerMode = isAnswerMode,
                                )
                            }
                            IconButton(
                                onClick = { showTapCounts = !showTapCounts },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Info,
                                    contentDescription = if (showTapCounts) "Hide tap counts" else "Show tap counts",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                PracticeMode.Recording -> {
                    val activeNote = noteState.value?.currentNote
                    val edges = remember { mutableStateListOf<UserDoodleArea.Edge>() }
                    UserDoodleArea.DrawingCanvas(edges = edges, modifier = Modifier.height(120.dp))
                    AudioRecordForPart(
                        modifier = largeButtonModifier,
                        notePart = notePart,
                        audioRecorderProvider = audioRecorderProvider,
                        oldQuestionTranscript = activeNote?.effectiveQuestionText,
                        oldAnswerTranscript = activeNote?.effectiveAnswerText,
                        onInteraction = { keepScreenOn.keepScreenOn() },
                    )
                }

                PracticeMode.Deleting -> {
                    MiddlePracticeButton(
                        largeButtonModifier,
                        {
                            practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                        },
                        colors = ButtonStyles.DangerButtonColor()
                    ) {
                        Text(
                            text = "Exit delete mode",
                            style = MaterialTheme.typography.titleLarge
                        )
                    }
                }

                PracticeMode.Marking -> {
                    val activeNote = noteState.value?.currentNote
                    MiddlePracticeButton(
                        largeButtonModifier,
                        {
                            stateModel.postponePlaybackRepeat()
                            practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                        },
                        colors = ButtonStyles.ImportantButtonColor()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = "🚩 Mark Note #${activeNote?.id ?: ""}",
                                style = MaterialTheme.typography.titleLarge,
                                textAlign = TextAlign.Center
                            )
                            androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(12.dp))
                            val qSide = NoteTtsText.forQuestion(activeNote)
                            val aSide = NoteTtsText.forAnswer(activeNote)
                            if (qSide.primaryDisplayText.isNotEmpty()) {
                                val qLocPrefix = NoteLocale.shortBadge(activeNote?.questionLocale)?.let { "[$it] " }.orEmpty()
                                Text(
                                    text = "Q: $qLocPrefix${qSide.primaryDisplayText}",
                                    style = MaterialTheme.typography.bodyLarge,
                                    textAlign = TextAlign.Center
                                )
                                if (qSide.hasDistinctSpokenText) {
                                    Text(
                                        text = "Spoken Q: ${qSide.spokenOverride}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                            if (aSide.primaryDisplayText.isNotEmpty()) {
                                val aLocPrefix = NoteLocale.shortBadge(activeNote?.answerLocale)?.let { "[$it] " }.orEmpty()
                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "A: $aLocPrefix${aSide.primaryDisplayText}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )
                                if (aSide.hasDistinctSpokenText) {
                                    Text(
                                        text = "Spoken A: ${aSide.spokenOverride}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                            if (!activeNote?.aiFeedback.isNullOrBlank()) {
                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = "Note: ${activeNote!!.aiFeedback}",
                                    style = MaterialTheme.typography.labelMedium,
                                    textAlign = TextAlign.Center
                                )
                            }
                            if (activeNote?.hasAiFeedbackAudio() == true) {
                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "🎙️ Voice feedback attached (syncs on backup)",
                                    style = MaterialTheme.typography.labelMedium,
                                    textAlign = TextAlign.Center
                                )
                            }
                            androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(18.dp))
                            Text(
                                text = "Choose an option below, or tap here to exit mark mode",
                                style = MaterialTheme.typography.labelLarge,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                PracticeMode.RecordingFeedback -> {
                    val edges = remember { mutableStateListOf<UserDoodleArea.Edge>() }
                    UserDoodleArea.DrawingCanvas(edges = edges, modifier = Modifier.height(120.dp))
                    FilledTonalButton(
                        modifier = largeButtonModifier,
                        shape = RoundedCornerShape(28.dp),
                        colors = if (isRecordingFeedback) {
                            ButtonStyles.ImportantButtonColor()
                        } else {
                            ButtonStyles.MediumImportanceButtonColor()
                        },
                        onClick = {
                            interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                            keepScreenOn.keepScreenOn()
                            if (!isRecordingFeedback) {
                                val newRecorder = audioRecorderProvider.get()
                                newRecorder.start()
                                if (newRecorder.isRecording) {
                                    pendingFeedbackRecorder = newRecorder
                                    isRecordingFeedback = true
                                }
                            } else {
                                val rec = pendingFeedbackRecorder
                                if (rec != null) {
                                    try {
                                        rec.stop()
                                        if (rec.isRecorded) {
                                            savableFeedbackRecorder?.deleteFile()
                                            savableFeedbackRecorder = rec
                                        } else {
                                            TtsSpeaker.speak("Recording failed")
                                            rec.deleteFile()
                                        }
                                    } catch (e: RecordingTooSmallException) {
                                        TtsSpeaker.speak("Recording too short")
                                        rec.deleteFile()
                                    } catch (e: RecordingTooQuiet) {
                                        TtsSpeaker.speak("Recording too quiet")
                                        rec.deleteFile()
                                    } finally {
                                        pendingFeedbackRecorder = null
                                        isRecordingFeedback = false
                                    }
                                } else {
                                    isRecordingFeedback = false
                                }
                            }
                        }
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = if (isRecordingFeedback) {
                                    "Tap to stop recording feedback"
                                } else if (savableFeedbackRecorder != null) {
                                    "Feedback recorded — tap to re-record"
                                } else {
                                    "🎙️ Tap to record voice feedback"
                                },
                                style = MaterialTheme.typography.titleLarge,
                                textAlign = TextAlign.Center
                            )
                            androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Synced on backup so AI can listen & improve this note",
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            // END LARGE BUTTON.

            // START Medium button row.
            val bottomButtonHeight = 270.dp
            val bottomButtonModifier = Modifier
                .heightIn(min = bottomButtonHeight)
                .padding(4.dp)

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                val buttonModifier = bottomButtonModifier.weight(1f)

                // BOTTOM LEFT COLUMN
                when (practiceMode) {
                    PracticeMode.Deleting -> {
                        FilledTonalButton(
                            modifier = buttonModifier,
                            shape = RoundedCornerShape(28.dp),
                            colors = ButtonStyles.MediumImportanceButtonColor(),
                            onClick = {
                                practiceModeViewModel.practiceStateFlow.value =
                                    PracticeMode.Practicing
                            }) {
                            Text(text = "Exit delete mode", textAlign = TextAlign.Center)
                        }
                    }

                    PracticeMode.Marking -> {
                        FilledTonalButton(
                            modifier = buttonModifier,
                            shape = RoundedCornerShape(28.dp),
                            colors = ButtonStyles.MediumImportanceButtonColor(),
                            onClick = {
                                stateModel.postponePlaybackRepeat()
                                practiceModeViewModel.practiceStateFlow.value =
                                    PracticeMode.Practicing
                            }) {
                            Text(text = "Exit mark mode", textAlign = TextAlign.Center)
                        }
                    }

                    PracticeMode.RecordingFeedback -> {
                        FilledTonalButton(
                            modifier = buttonModifier,
                            shape = RoundedCornerShape(28.dp),
                            colors = ButtonStyles.MediumImportanceButtonColor(),
                            onClick = {
                                discardPendingFeedbackRecording()
                                practiceModeViewModel.practiceStateFlow.value = PracticeMode.Marking
                            }) {
                            Text(text = "Cancel", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                        }
                    }

                    PracticeMode.Recording -> {
                        UnlockRecordButton(
                            modifier = buttonModifier,
                            onModeChange = {
                                val pendingRecorder = notePart.pendingRecorder
                                if (pendingRecorder != null) {
                                    try {
                                        pendingRecorder.stop()
                                    } catch (e: Exception) {
                                        // The recording is being discarded, so too-small or
                                        // too-quiet failures don't matter here.
                                    }
                                    pendingRecorder.deleteFile()
                                    notePart.pendingRecorder = null
                                }
                                onDisabledRecordMode()
                            },
                            modeDescription = "(Unlocked) - Double tap to disable",
                        )
                    }

                    PracticeMode.Practicing -> {
                        val activeNote = noteState.value?.currentNote
                        val isAnswerSide = notePart.partIsAnswer
                        val maxHintSteps = if (!isAnswerSide) {
                            ProgressiveAnswerHint.maxSteps(
                                NoteTtsText.forAnswer(activeNote).textForProgressiveHint
                            )
                        } else {
                            0
                        }
                        val hasHint = maxHintSteps > 0
                        val revealedStep = if (hasHint && activeNote != null && hintRevealState?.noteId == activeNote.id) {
                            hintRevealState.step.coerceAtMost(maxHintSteps)
                        } else {
                            0
                        }
                        val isHintShown = revealedStep > 0
                        val isHintComplete = hasHint && revealedStep >= maxHintSteps
                        Column(
                            modifier = bottomButtonModifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            UnlockRecordButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                onTap = { stateModel.postponePlaybackRepeat() },
                                onModeChange = onEnableRecordMode,
                                modeDescription = "Double tap to record",
                            )
                            HintButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                noteId = activeNote?.id,
                                isAnswerSide = isAnswerSide,
                                hasHint = hasHint,
                                isHintShown = isHintShown,
                                isHintComplete = isHintComplete,
                                onHintTap = onHintTap
                            )
                        }
                    }
                }

                // BOTTOM MIDDLE COLUMN
                when (practiceMode) {
                    PracticeMode.Practicing -> {
                        Column(
                            modifier = bottomButtonModifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            // BACK button (top)
                            NTapButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                onTap = { stateModel.postponePlaybackRepeat() },
                                onNTap = {
                                    stateModel.undo()
                                },
                                colors = ButtonStyles.MediumImportanceButtonColor()
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = "Back",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(
                                        text = "Double tap to undo",
                                        style = MaterialTheme.typography.labelSmall,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                            // POSTPONE button (bottom)
                            NTapButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                onTap = { stateModel.postponePlaybackRepeat() },
                                onNTap = {
                                    stateModel.postponeNote(shouldQueue = true)
                                },
                                colors = ButtonStyles.MediumImportanceButtonColor()
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = "Postpone",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(
                                        text = "Double tap to postpone",
                                        style = MaterialTheme.typography.labelSmall,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }

                    PracticeMode.Marking -> {
                        val isMarked = noteState.value?.currentNote?.isMarkedForReview == true
                        Column(
                            modifier = bottomButtonModifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            FilledTonalButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                shape = RoundedCornerShape(28.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                colors = ButtonStyles.SecondaryModeButtonColor(),
                                onClick = {
                                    interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                                    keepScreenOn.keepScreenOn()
                                    activity.lowVolumeClickTone()
                                    stateModel.markCurrentNoteAmbiguous()
                                    TtsSpeaker.speak("marked ambiguous")
                                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                                }
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = "Ambiguous",
                                        style = MaterialTheme.typography.titleMedium,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = "Needs hint / clarity",
                                        style = MaterialTheme.typography.labelSmall,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                            FilledTonalButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                shape = RoundedCornerShape(28.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                colors = ButtonStyles.MediumImportanceButtonColor(),
                                onClick = {
                                    interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                                    keepScreenOn.keepScreenOn()
                                    activity.lowVolumeClickTone()
                                    val msg = when (stateModel.toggleMarkCurrentNoteForReview()) {
                                        true -> "marked"
                                        false -> "unmarked"
                                        null -> "no note to mark"
                                    }
                                    TtsSpeaker.speak(msg)
                                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                                }
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = if (isMarked) "Unmark" else "Quick Mark",
                                        style = MaterialTheme.typography.titleMedium,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = if (isMarked) "Clear review flag" else "Flag without note",
                                        style = MaterialTheme.typography.labelSmall,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }

                    PracticeMode.RecordingFeedback -> {
                        val savable = savableFeedbackRecorder
                        if (savable != null) {
                            FilledTonalButton(
                                modifier = buttonModifier,
                                shape = RoundedCornerShape(28.dp),
                                colors = ButtonStyles.MediumImportanceButtonColor(),
                                onClick = {
                                    coroutineScope.launch(Dispatchers.Main) {
                                        savable.playFile()
                                    }
                                }
                            ) {
                                Text(
                                    text = "Play preview",
                                    style = MaterialTheme.typography.titleMedium,
                                    textAlign = TextAlign.Center
                                )
                            }
                        } else {
                            androidx.compose.foundation.layout.Spacer(modifier = buttonModifier)
                        }
                    }

                    else -> {
                        androidx.compose.foundation.layout.Spacer(modifier = buttonModifier)
                    }
                }

                // BOTTOM RIGHT COLUMN
                when (practiceMode) {
                    PracticeMode.Recording -> {
                        SaveButtonForPendingNotePartRecording(
                            modifier = buttonModifier,
                            onSaveTap = {
                                currentNotePartManager.saveNewAudio()
                                practiceModeViewModel.practiceStateFlow.value =
                                    PracticeMode.Practicing
                            },
                            hasSavable = currentNotePartManager.hasSavable
                        )
                    }

                    PracticeMode.Deleting -> {
                        DeleteButton(buttonModifier, onDeleteTap, practiceMode)
                    }

                    PracticeMode.Marking -> {
                        val activeNote = noteState.value?.currentNote
                        Column(
                            modifier = bottomButtonModifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            FilledTonalButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                shape = RoundedCornerShape(28.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                colors = ButtonStyles.ImportantButtonColor(),
                                onClick = {
                                    interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                                    keepScreenOn.keepScreenOn()
                                    activity.lowVolumeClickTone()
                                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.RecordingFeedback
                                }
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = "🎙️ Voice",
                                        style = MaterialTheme.typography.titleMedium,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = "Record feedback",
                                        style = MaterialTheme.typography.labelSmall,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                            FilledTonalButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                shape = RoundedCornerShape(28.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                colors = ButtonStyles.MediumImportanceButtonColor(),
                                onClick = {
                                    interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                                    keepScreenOn.keepScreenOn()
                                    if (activeNote != null) {
                                        aiNotesNavigationState.focusedNoteId.value = activeNote.id
                                    }
                                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                                    topModeProvider.modeModel.value = Mode.AiNoteReview
                                }
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = "AI Notes",
                                        style = MaterialTheme.typography.titleMedium,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = "Edit text / Why?",
                                        style = MaterialTheme.typography.labelSmall,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }

                    PracticeMode.RecordingFeedback -> {
                        val savable = savableFeedbackRecorder
                        if (savable != null) {
                            FilledTonalButton(
                                modifier = buttonModifier,
                                shape = RoundedCornerShape(28.dp),
                                colors = ButtonStyles.ImportantButtonColor(),
                                onClick = {
                                    val filename = savable.generatedAudioFileNameWithExtension
                                    // Detach before exiting mode so DisposableEffect doesn't delete the saved clip.
                                    savableFeedbackRecorder = null
                                    pendingFeedbackRecorder = null
                                    isRecordingFeedback = false
                                    stateModel.saveFeedbackAudioForCurrentNote(filename)
                                    TtsSpeaker.speak("feedback saved")
                                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                                }
                            ) {
                                Text(
                                    text = "Save feedback",
                                    style = MaterialTheme.typography.titleMedium,
                                    textAlign = TextAlign.Center
                                )
                            }
                        } else {
                            androidx.compose.foundation.layout.Spacer(modifier = buttonModifier)
                        }
                    }

                    PracticeMode.Practicing -> {
                        val isMarked = noteState.value?.currentNote?.isMarkedForReview == true
                        Column(
                            modifier = bottomButtonModifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            MarkButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                isMarked = isMarked,
                                onMarkTap = onMarkTap,
                                onMarkLongPress = onMarkLongPress
                            )
                            DeleteButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                onDeleteTap = onDeleteTap,
                                mode = practiceMode
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    internal fun PocketLowEnergyPracticeComposition() {
        val mostRecentPocketModeTapInstant =
            interactionProvider.mostRecentPocketModeTapInstant.collectAsState()
        val unlockUi: State<Boolean> = remember {
            derivedStateOf {
                ((mostRecentPocketModeTapInstant.value + 5_000) > SystemClock.uptimeMillis())
            }
        }
        if (unlockUi.value) {
            NTapButton(
                requiredTaps = 5,
                onNTap = {
                    interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                }
            ) {
                Text(
                    modifier = Modifier
                        .fillMaxHeight(fraction = .3f)
                        .fillMaxWidth(),
                    text = "5 quick taps to unlock",
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                )
            }
        } else {


            Surface(color = MaterialTheme.colorScheme.background,
                content = {
                    // Temporarily show reps upon updated value.
                    val metrics = practiceModeViewModel.metricsFlow.collectAsState()
                    var showing by remember { mutableStateOf(true) }
                    LaunchedEffect(key1 = metrics.value.notesPracticed){
                        showing = true
                        delay(1000)
                        showing = false
                    }
                    val alpha: Float by animateFloatAsState(if (showing) 1f else 0f, label = "Fade out reps performed to save power")
                    Text(text = "${metrics.value.notesPracticed}",
                        style = MaterialTheme.typography.displayLarge,
                        modifier = Modifier.fillMaxSize().graphicsLayer(alpha = alpha),
                        textAlign = TextAlign.Center
                    )
                    // No content. The screen is black to save power.
                }, modifier = Modifier
                    .fillMaxSize()
                    .clickable {
                        keepScreenOn.keepScreenOn(updatedDimScreenAfterBriefDelay = true)
                        interactionProvider.updateMostRecentPocketModeTap()
                    })
        }
    }

    @Composable
    private fun HintButton(
        modifier: Modifier,
        noteId: Int?,
        isAnswerSide: Boolean,
        hasHint: Boolean,
        isHintShown: Boolean,
        isHintComplete: Boolean,
        onHintTap: () -> Unit,
    ) {
        if (!hasHint) {
            FilledTonalButton(
                modifier = modifier,
                enabled = false,
                shape = RoundedCornerShape(28.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                onClick = {}
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "Hint",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = if (isAnswerSide) "Answer shown" else "No answer text",
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else if (!isHintShown) {
            androidx.compose.runtime.key(noteId) {
                NTapButton(
                    requiredTaps = 2,
                    modifier = modifier,
                    onTap = { stateModel.postponePlaybackRepeat() },
                    onNTap = onHintTap,
                    colors = ButtonStyles.MediumImportanceButtonColor()
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "Hint",
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = "Double tap for initials",
                            style = MaterialTheme.typography.labelSmall,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        } else {
            FilledTonalButton(
                modifier = modifier,
                shape = RoundedCornerShape(28.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                colors = ButtonStyles.ImportantButtonColor(),
                onClick = {
                    if (!isHintComplete) {
                        onHintTap()
                    } else {
                        stateModel.postponePlaybackRepeat()
                    }
                }
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "💡 Hint",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = if (isHintComplete) "Full answer shown" else "Tap for more",
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun MarkButton(
        modifier: Modifier,
        isMarked: Boolean,
        onMarkTap: () -> Unit,
        onMarkLongPress: () -> Unit,
    ) {
        var tapCount by remember { mutableStateOf(0) }
        var previousTapTimeMillis by remember { mutableStateOf(0L) }
        val maxTimeBetweenTapsMillis = 1000
        val haptics = LocalHapticFeedback.current
        val containerColor = if (isMarked) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
        }
        val contentColor = if (isMarked) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(28.dp),
            color = containerColor,
            contentColor = contentColor,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .combinedClickable(
                        onClick = {
                            stateModel.postponePlaybackRepeat()
                            val currentTime = SystemClock.uptimeMillis()
                            if (currentTime - previousTapTimeMillis <= maxTimeBetweenTapsMillis) {
                                tapCount++
                                if (tapCount >= 2) {
                                    onMarkTap()
                                    tapCount = 0
                                }
                            } else {
                                tapCount = 1
                            }
                            previousTapTimeMillis = currentTime
                        },
                        onLongClick = {
                            tapCount = 0
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onMarkLongPress()
                        }
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (isMarked) "🚩 Marked" else "Mark",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = if (isMarked) "Hold to unmark · 2x options" else "Hold to mark · 2x options",
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }

    @Composable
    private fun DeleteButton(
        modifier: Modifier,
        onDeleteTap: () -> Unit,
        mode: PracticeMode
    ) {
        NTapButton(
            modifier = modifier,
            onTap = { stateModel.postponePlaybackRepeat() },
            onNTap = {
                interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                if (mode == PracticeMode.Deleting) {
                    TtsSpeaker.speak("Deleted", lowVolume = true)
                    onDeleteTap()
                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                } else {
                    TtsSpeaker.speak("Delete mode", lowVolume = true)
                    activity.lowVolumeClickTone()
                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Deleting
                }
            },
            colors = if (mode == PracticeMode.Deleting) ButtonStyles.ImportantButtonColor() else ButtonStyles.MediumImportanceButtonColor()
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "Delete",
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = if (mode == PracticeMode.Deleting) "Double tap for delete mode" else "Double tap to delete!",
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}


@Composable
internal fun DualNoteTextDisplay(
    sideText: NoteSideText,
    modifier: Modifier = Modifier,
) {
    if (sideText.primaryDisplayText.isEmpty()) return
    if (!sideText.hasDistinctSpokenText) {
        Text(
            text = sideText.primaryDisplayText,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = modifier,
            textAlign = TextAlign.Center,
        )
        return
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = sideText.visualText,
            style = if (sideText.isShortVisualExpression) {
                MaterialTheme.typography.headlineSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
            } else {
                MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = FontWeight.Medium,
                )
            },
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth(0.72f)
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Divider(
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            Text(
                text = "Spoken",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Divider(
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
        }
        Text(
            text = sideText.spokenOverride!!,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun DualNoteTextDisplaySymbolPreview() {
    MaterialTheme {
        Surface {
            DualNoteTextDisplay(
                sideText = NoteTtsText.resolve("!!", "Exclamation point, exclamation point."),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun DualNoteTextDisplayCodePreview() {
    MaterialTheme {
        Surface {
            DualNoteTextDisplay(
                sideText = NoteTtsText.resolve("string | number", "string pipe number."),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            )
        }
    }
}

@Composable
private fun PendingCommandBadge(
    commandCount: Int,
    label: String,
    isAnswerMode: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val (containerColor, contentColor) = when {
        !isAnswerMode && commandCount == 2 ->
            MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
        commandCount in listOf(1, 3, 7) ->
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        commandCount in listOf(2, 4, 8) ->
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        commandCount == 5 ->
            MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.onPrimary
        commandCount == 6 ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "$commandCount: $label",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun MiddlePracticeButton(
    modifier: Modifier,
    onMiddleButtonTap: () -> Unit,
    colors: ButtonColors = ButtonStyles.MediumImportanceButtonColor(),
    content: @Composable ColumnScope.() -> Unit,
) {
    FilledTonalButton(
        modifier = modifier,
        onClick = { onMiddleButtonTap() },
        colors = colors,
        shape = RoundedCornerShape(28.dp),
    ) {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            content()
        }
    }
}


@Composable
fun NTapButton(
    requiredTaps: Int = 2,
    onNTap: () -> Unit,
    modifier: Modifier = Modifier,
    colors: ButtonColors = ButtonStyles.MediumImportanceButtonColor(),
    onTap: () -> Unit = {},
    content: @Composable RowScope.() -> Unit
) {
    var tapCount by remember { mutableStateOf(0) }
    var previousTapTimeMillis by remember { mutableStateOf(0L) }
    val maxTimeBetweenTapsMillis = 1000
    FilledTonalButton(
        modifier = modifier,
        shape = RoundedCornerShape(28.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
        onClick = {
            onTap()
            val currentTime = SystemClock.uptimeMillis()
            if (currentTime - previousTapTimeMillis <= maxTimeBetweenTapsMillis) {
                tapCount++
                if (tapCount >= requiredTaps) {
                    onNTap()
                    tapCount = 0
                }
            } else {
                // Else fresh set of taps.
                tapCount = 1
            }
            previousTapTimeMillis = currentTime

        }, content = content,
        colors = colors
    )
}






