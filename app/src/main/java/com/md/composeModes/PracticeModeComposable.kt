package com.md.composeModes

import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.md.AudioRecorder
import com.md.ExternalClickCounter
import com.md.SpacedRepeaterActivity
import com.md.modesetters.PracticeModeStateHandler
import com.md.composeModes.WorkingMemoryScreen.LARGE_TAP_AREA_LABEL
import com.md.composeStyles.ButtonStyles
import com.md.modesetters.DeckLoadManager
import com.md.modesetters.TtsSpeaker
import com.md.utils.KeepScreenOn
import com.md.viewmodel.InteractionModelFlowProvider
import com.md.viewmodel.InteractionType
import com.md.viewmodel.TopModeFlowProvider
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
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
• Immediate Double Tap = Good / proceed
• Single tap slowly to cycle through options (voice will confirm)
• Double tap to execute selected option
• Triple tap to cancel anytime

Options (counted by slow taps):
1: Good / proceed (normal recall)
2: Again (failed recall)
3: Back / Undo
4: Postpone (until future session)
5: Delete
6: Easy (effortless recall)
7: Hard (difficult recall)
""".trimMargin()
}

enum class PracticeMode {
    Recording,
    Deleting,
    Practicing
}

@ActivityScoped
class PracticeModeViewModel @Inject constructor() {
    val practiceStateFlow = MutableStateFlow(PracticeMode.Practicing)
    val hasPlayedCurrentNotePartOrIgnoredAProceed = MutableStateFlow(false)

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
                    keepScreenOn.keepScreenOn()
                    activity.lowVolumeClickTone()
                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Recording
                }
            },
            onDisabledRecordMode = {
                activity.lifecycleScope.launch {
                    interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                    keepScreenOn.keepScreenOn()
                    activity.lowVolumeClickTone()
                    practiceModeViewModel.practiceStateFlow.value = PracticeMode.Practicing
                }
            },
            onDeleteTap = {
                interactionProvider.mostRecentInteraction.value = InteractionType.TouchScreen
                keepScreenOn.keepScreenOn()
                stateModel.deleteNote()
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
        onMiddleButtonTapInPracticeMode: () -> Unit = {},
        practiceMode: PracticeMode,
        pendingCommandCount: Int = 0,
        currentNotePartManager: CurrentNotePartManager
    ) {

        val noteState = currentNotePartManager.noteStateFlow.collectAsState()
        val notePart = noteState.value?.notePart

        // Choose button color based on click mode for visual feedback
        val modeColor = when (pendingCommandCount) {
            0, 1, 3, 6 -> ButtonStyles.MediumImportanceButtonColor()
            2, 4, 7 -> ButtonStyles.SecondaryModeButtonColor()
            5 -> ButtonStyles.DangerButtonColor()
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
                MiddlePracticeButton(
                    largeButtonModifier, onMiddleButtonTapInPracticeMode,
                    colors = modeColor
                ) {
                    showRepState()
                    Text(
                        text = "Tap for next deck",
                        style = MaterialTheme.typography.displayLarge
                    )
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
                            showRepState()

                            val isAnswer = notePart.partIsAnswer
                            val currentNote = currentNotePartManager.noteStateFlow.collectAsState().value?.currentNote
                            val transcription = if (isAnswer) currentNote?.answerTranscript else currentNote?.questionTranscript

                            Text(
                                text = if (isAnswer) "Answer" else "Question",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.primary
                            )

                            androidx.compose.foundation.layout.Spacer(modifier = Modifier.weight(1f))

                            if (showTapCounts) {
                                Text(
                                    text = LARGE_TAP_AREA_LABEL,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                if (!transcription.isNullOrBlank()) {
                                    Text(
                                        text = transcription,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }

                            androidx.compose.foundation.layout.Spacer(modifier = Modifier.weight(1f))
                        }

                        // Info icon in top-right corner
                        IconButton(
                            onClick = { showTapCounts = !showTapCounts },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp)
                                .size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Info,
                                contentDescription = if (showTapCounts) "Hide tap counts" else "Show tap counts",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                PracticeMode.Recording -> {
                    val edges = remember { mutableStateListOf<UserDoodleArea.Edge>() }
                    UserDoodleArea.DrawingCanvas(edges = edges, modifier = Modifier.height(120.dp))
                    AudioRecordForPart(
                        modifier = largeButtonModifier,
                        notePart = notePart,
                        audioRecorderProvider = audioRecorderProvider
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
            }

            // END LARGE BUTTON.

            // START Medium button row.
            val bottomButtonHeight = 270.dp
            val bottomButtonModifier = Modifier
                .heightIn(min = bottomButtonHeight)
                .padding(4.dp)

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                val buttonModifier = bottomButtonModifier.weight(1f)

                // BOTTOM LEFT BUTTON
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
                        UnlockRecordButton(
                            modifier = buttonModifier,
                            onModeChange = onEnableRecordMode,
                            modeDescription = "(Locked) - Double tap to record",
                        )
                    }
                }

                // MIDDLE BUTTONS (BACK + POSTPONE) stacked vertically
                when (practiceMode) {
                    PracticeMode.Practicing -> {
                        Column(
                            modifier = bottomButtonModifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            // BACK button (top)
                            NTapButton(
                                modifier = Modifier.fillMaxWidth().weight(1f),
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
                    else -> {
                        androidx.compose.foundation.layout.Spacer(modifier = buttonModifier)
                    }
                }

                // BOTTOM RIGHT BUTTON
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

                    PracticeMode.Deleting,
                    PracticeMode.Practicing -> {
                        DeleteButton(buttonModifier, onDeleteTap, practiceMode)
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
    private fun DeleteButton(
        modifier: Modifier,
        onDeleteTap: () -> Unit,
        mode: PracticeMode
    ) {
        NTapButton(
            modifier = modifier,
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
    content: @Composable RowScope.() -> Unit
) {
    var tapCount = 0
    var previousTapTimeMillis = 0L
    val maxTimeBetweenTapsMillis = 1000
    FilledTonalButton(
        modifier = modifier,
        shape = RoundedCornerShape(28.dp),
        onClick = {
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






