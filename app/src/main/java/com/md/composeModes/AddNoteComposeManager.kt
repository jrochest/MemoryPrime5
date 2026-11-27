package com.md.composeModes

import android.content.Context
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.md.AudioRecorder
import com.md.DbNoteEditor
import com.md.DefaultDeckToAddNewNotesToSharedPreference
import com.md.RecordingTooQuiet
import com.md.RecordingTooSmallException
import com.md.SpacedRepeaterActivity
import com.md.composeStyles.ButtonStyles.ImportantButtonColor
import com.md.composeStyles.ButtonStyles.MediumImportanceButtonColor
import com.md.modesetters.DeckLoadManager
import com.md.modesetters.TtsSpeaker
import com.md.provider.Note
import com.md.viewmodel.TopModeFlowProvider
import dagger.Lazy
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Provider


@ActivityScoped
class AddNoteComposeManager @Inject constructor(
    @ActivityContext val context: Context,
    private val audioRecorderProvider: Provider<AudioRecorder>,
    private val topModeFlowProvider: TopModeFlowProvider,
    private val workingModeSetter: Lazy<ComposeModeSetter>,
    private val deckModeStateModel: DeckModeStateModel,
    private val deckLoadManager: DeckLoadManager,
) {
    val activity: SpacedRepeaterActivity by lazy {
        context as SpacedRepeaterActivity
    }

    @Stable
    class State(
        val hasQuestion: MutableState<Boolean> = mutableStateOf(false),
        val hasAnswer: MutableState<Boolean> = mutableStateOf(false)
    )

    val state = State()

    private val notePartQuestion = NotePart(
        updateHasPart = { value: Boolean -> state.hasQuestion.value = value },
        partIsAnswer = false
    )
    private val notePartAnswer = NotePart(
        partIsAnswer = true,
        updateHasPart = { value: Boolean -> state.hasAnswer.value = value }
    )

    @Composable
    fun compose() {
        ShowUiForState(state)
    }

    @Composable
    fun ShowUiForState(state: State) {
        val edges = remember { mutableStateListOf<UserDoodleArea.Edge>() }
        val buttonModifier = Modifier.fillMaxHeight()
        val firstButtonModifier = buttonModifier.fillMaxWidth(.5f)
        val secondButtonModifier = buttonModifier.fillMaxWidth(1f)
        Column {
            Row(Modifier.fillMaxHeight(.25f).padding(top = 8.dp)) {
                UserDoodleArea.DrawingCanvas(edges = edges)
            }
            Row(Modifier.fillMaxHeight(.35f).padding(top = 8.dp)) {
                AudioRecordForPart(
                    firstButtonModifier, notePart = notePartQuestion,
                    audioRecorderProvider
                )
                PlayButtonForRecorderIfPending(
                    secondButtonModifier, notePart = notePartQuestion,
                    hasSavable = state.hasQuestion
                )
            }
            Row(Modifier.fillMaxHeight(.60f).padding(top = 8.dp)) {
                AudioRecordForPart(
                    firstButtonModifier, notePart = notePartAnswer, audioRecorderProvider
                )
                PlayButtonForRecorderIfPending(
                    secondButtonModifier, notePart = notePartAnswer,
                    hasSavable = state.hasAnswer
                )
            }
            Row(Modifier.fillMaxHeight(100f).padding(top = 8.dp)) {
                FilledTonalButton(modifier = firstButtonModifier,
                    shape = RoundedCornerShape(28.dp),
                    onClick = {
                        notePartQuestion.pendingRecorder?.deleteFile()
                        notePartQuestion.pendingRecorder = null
                        notePartQuestion.savableRecorder?.deleteFile()
                        notePartQuestion.savableRecorder = null
                        notePartAnswer.pendingRecorder?.deleteFile()
                        notePartAnswer.pendingRecorder = null
                        notePartAnswer.savableRecorder?.deleteFile()
                        notePartAnswer.savableRecorder = null
                        edges.clear()
                    }) {
                    RecorderButtonText(text = "Reset")
                }
                if (state.hasAnswer.value && state.hasQuestion.value) {
                    val text = "Save note"
                    FilledTonalButton(modifier = secondButtonModifier.semantics {
                                                                             contentDescription = text
                    },
                        shape = RoundedCornerShape(28.dp),
                        colors = ImportantButtonColor(),
                        onClick = {
                            val deck = DefaultDeckToAddNewNotesToSharedPreference.getDeck(activity)
                            if (deck == null) {
                                TtsSpeaker.error("Choose a default deck to save to")
                                deckModeStateModel.modeModel.value = DeckMode.ChooseDeckToAddNewItemsTo
                                topModeFlowProvider.modeModel.value = Mode.DeckChooser
                                workingModeSetter.get().switchMode(context = activity)
                                return@FilledTonalButton
                            }

                            val questionFile =
                                checkNotNull(notePartQuestion.savableRecorder).generatedAudioFileNameWithExtension
                            val answerFile =
                                checkNotNull(notePartAnswer.savableRecorder).generatedAudioFileNameWithExtension
                            val noteEditor = checkNotNull(DbNoteEditor.instance)
                            var note = Note(questionFile, answerFile, deck.id)

                            note = noteEditor.insert(note) as Note

                            val decks = deckLoadManager.decks.value
                            decks?.firstOrNull { it.id == deck.id }?.let {
                                it.revisionQueue.add(note)
                            }

                            notePartQuestion.pendingRecorder = null
                            notePartQuestion.savableRecorder = null
                            notePartAnswer.pendingRecorder = null
                            notePartAnswer.savableRecorder = null
                        }) {
                        RecorderButtonText(text = text)
                    }

                }
            }
        }
    }
}


internal data class OldNoteTranscriptContent(
    val question: String?,
    val answer: String?,
) {
    val hasContent: Boolean
        get() = question != null || answer != null

    companion object {
        fun from(
            questionTranscript: String?,
            answerTranscript: String?,
        ): OldNoteTranscriptContent {
            return OldNoteTranscriptContent(
                question = questionTranscript?.trim()?.takeIf { it.isNotEmpty() },
                answer = answerTranscript?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}


@Composable
fun AudioRecordForPart(
    modifier: Modifier,
    notePart: NotePart,
    audioRecorderProvider: Provider<AudioRecorder>,
    oldQuestionTranscript: String? = null,
    oldAnswerTranscript: String? = null,
    onInteraction: () -> Unit = {},
) {
    val isRecording = remember { mutableStateOf(false) }
    val oldContent = OldNoteTranscriptContent.from(oldQuestionTranscript, oldAnswerTranscript)
    val transcriptScrollState = rememberScrollState()
    LaunchedEffect(oldContent) {
        transcriptScrollState.scrollTo(0)
    }

    val text = if (!isRecording.value) {
        "Tap to record ${notePart.name}"
    } else {
        "Tap to stop recording ${notePart.name}"
    }

    FilledTonalButton(
        modifier = modifier.semantics(mergeDescendants = true) {
            contentDescription = text
        },
        shape = RoundedCornerShape(28.dp),
        colors = if (!isRecording.value) MediumImportanceButtonColor() else ImportantButtonColor(),
        contentPadding = if (oldContent.hasContent) {
            PaddingValues(horizontal = 16.dp, vertical = 16.dp)
        } else {
            ButtonDefaults.ContentPadding
        },
        onClick = {
            onInteraction()
            if (!isRecording.value) {
                if (notePart.pendingRecorder == null) {
                    val newRecorder = audioRecorderProvider.get()
                    newRecorder.start()
                    Log.d("AddNoteComposeManager", "record tap: started=${newRecorder.isRecording} for ${notePart.name}")
                    // start() reports failure by leaving isRecording false (and toasts why);
                    // don't flip to the "stop recording" UI over a recorder that never started.
                    if (newRecorder.isRecording) {
                        notePart.pendingRecorder = newRecorder
                        isRecording.value = true
                    }
                } else {
                    isRecording.value = true
                }
            } else {
                fun handleFailedPendingRecording() {
                    val recorder = checkNotNull(notePart.pendingRecorder)
                    notePart.pendingRecorder = null
                    recorder.deleteFile()
                }

                val recorder = notePart.pendingRecorder
                if (recorder != null) {
                    try {
                        recorder.stop()
                        if (recorder.isRecorded) {
                            Log.d("AddNoteComposeManager", "stop tap: recorded ok for ${notePart.name}")
                            // The old savable recorder is already stopped and released
                            // (that's how it became savable) — calling stop() again threw
                            // IllegalStateException and surfaced a bogus error toast.
                            notePart.savableRecorder?.deleteFile()
                            notePart.savableRecorder = recorder
                        } else {
                            Log.d("AddNoteComposeManager", "stop tap: isRecorded false for ${notePart.name}")
                            TtsSpeaker.speak("Recording failed")
                            handleFailedPendingRecording()
                        }
                        notePart.pendingRecorder = null
                    } catch (e: RecordingTooSmallException) {
                        Log.d("AddNoteComposeManager", "stop tap: too small for ${notePart.name}")
                        TtsSpeaker.speak("Recording too short")
                        handleFailedPendingRecording()
                    } catch (e: RecordingTooQuiet) {
                        Log.d("AddNoteComposeManager", "stop tap: too quiet for ${notePart.name}")
                        TtsSpeaker.speak("Recording too quiet")
                        handleFailedPendingRecording()
                    }
                }
                isRecording.value = false
            }
        }
    ) {
        if (!oldContent.hasContent) {
            RecorderButtonText(text = text)
        } else {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val maxTranscriptHeight = if (constraints.hasBoundedHeight) {
                    (maxHeight - 56.dp).coerceAtLeast(0.dp)
                } else {
                    Dp.Unspecified
                }
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = maxTranscriptHeight)
                            .clip(RoundedCornerShape(16.dp))
                            .background(LocalContentColor.current.copy(alpha = 0.08f))
                            .verticalScroll(transcriptScrollState)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Old content:",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = LocalContentColor.current.copy(alpha = 0.75f),
                        )
                        if (oldContent.question != null) {
                            OldTranscriptLine(
                                label = "Q:",
                                transcript = oldContent.question,
                                isActivePart = !notePart.partIsAnswer,
                            )
                        }
                        if (oldContent.answer != null) {
                            OldTranscriptLine(
                                label = "A:",
                                transcript = oldContent.answer,
                                isActivePart = notePart.partIsAnswer,
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        RecorderButtonText(text = text)
                    }
                }
            }
        }
    }
}

@Composable
private fun OldTranscriptLine(
    label: String,
    transcript: String,
    isActivePart: Boolean,
) {
    val contentColor = LocalContentColor.current
    val textColor = if (isActivePart) contentColor else contentColor.copy(alpha = 0.78f)
    val textStyle = if (isActivePart) {
        MaterialTheme.typography.bodyLarge
    } else {
        MaterialTheme.typography.bodyMedium
    }
    Text(
        text = buildAnnotatedString {
            withStyle(
                SpanStyle(
                    fontWeight = if (isActivePart) FontWeight.Bold else FontWeight.SemiBold,
                    fontStyle = FontStyle.Normal,
                )
            ) {
                append("$label ")
            }
            withStyle(
                SpanStyle(
                    fontStyle = FontStyle.Italic,
                )
            ) {
                append(transcript)
            }
        },
        style = textStyle,
        color = textColor,
        textAlign = TextAlign.Start,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun PlayButtonForRecorderIfPending(
    modifier: Modifier,
    notePart: NotePart,
    hasSavable: MutableState<Boolean> = mutableStateOf(false)
) {
    // https://developer.android.com/jetpack/compose/kotlin#coroutines
    // Create a CoroutineScope that follows this composable's lifecycle
    val coroutineScope = rememberCoroutineScope()
    if (hasSavable.value) {
        FilledTonalButton(modifier = modifier,
            shape = RoundedCornerShape(28.dp),
            onClick = {
                coroutineScope.launch(context = Dispatchers.Main) {
                    notePart.savableRecorder?.playFile()
                }
            }) {
            RecorderButtonText(text = "Play ${notePart.name}")
        }
    }
}


@Composable
fun SaveButtonForPendingNotePartRecording(
    modifier: Modifier,
    onSaveTap: () -> Unit = {},
    hasSavable: MutableState<Boolean> = mutableStateOf(false),
) {
    if (hasSavable.value) {
        FilledTonalButton(modifier = modifier,
            shape = RoundedCornerShape(28.dp),
            colors = ImportantButtonColor(),
            onClick = { onSaveTap() }) {
            RecorderButtonText(text = "Save")
        }
    }
}


@Composable
fun RecorderButtonText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center,
    )
}