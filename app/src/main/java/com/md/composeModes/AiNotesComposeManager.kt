package com.md.composeModes

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.md.AudioPlayer
import com.md.DbNoteEditor
import com.md.modesetters.DeckLoadManager
import com.md.modesetters.NoteLocale
import com.md.modesetters.NoteTtsText
import com.md.modesetters.TtsSpeaker
import com.md.provider.AbstractNote
import com.md.provider.Note
import com.md.viewmodel.TopModeFlowProvider
import com.md.workers.AiSuggestionEvents
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@ActivityScoped
class AiNotesNavigationState @Inject constructor() {
    val focusedNoteId = MutableStateFlow<Int?>(null)
}

@ActivityScoped
class AiNotesComposeManager @Inject constructor(
    @ActivityContext val context: Context,
    private val audioPlayer: AudioPlayer,
    private val deckLoadManager: DeckLoadManager,
    private val currentNotePartManager: CurrentNotePartManager,
    private val settingsStateModel: SettingsModeStateModel,
    private val topModeFlowProvider: TopModeFlowProvider,
    private val aiNotesNavigationState: AiNotesNavigationState,
) {

    @Composable
    fun compose() {
        val dbVersion by AiSuggestionEvents.dbChangedVersion.collectAsState()
        val focusedId by aiNotesNavigationState.focusedNoteId.collectAsState()
        val scope = rememberCoroutineScope()

        var selectedTab by remember { mutableStateOf(0) }
        var pendingIndex by remember { mutableStateOf(0) }
        var markedNotes by remember { mutableStateOf<List<Note>>(emptyList()) }
        var pendingNotes by remember { mutableStateOf<List<Note>>(emptyList()) }
        var improvedNotes by remember { mutableStateOf<List<Note>>(emptyList()) }
        var dismissedNotes by remember { mutableStateOf<List<Note>>(emptyList()) }
        var deckNames by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
        var isLoading by remember { mutableStateOf(true) }
        var activePlaybackJob by remember { mutableStateOf<Job?>(null) }
        var editingImprovedNote by remember { mutableStateOf<Note?>(null) }

        fun stopPlayback() {
            activePlaybackJob?.cancel()
            activePlaybackJob = null
            audioPlayer.pause()
            TtsSpeaker.stop()
        }

        DisposableEffect(Unit) {
            onDispose {
                stopPlayback()
            }
        }

        LaunchedEffect(dbVersion, focusedId) {
            isLoading = true
            val loaded = withContext(Dispatchers.IO) {
                val editor = DbNoteEditor.instance
                if (editor == null) {
                    LoadedAiNotes(emptyList(), emptyList(), emptyList(), emptyList(), emptyMap())
                } else {
                    LoadedAiNotes(
                        marked = editor.getMarkedForReviewNotes(200),
                        improved = editor.getAiNotesByStatus(AbstractNote.AI_STATUS_APPROVED, 200),
                        dismissed = editor.getAiNotesByStatus(AbstractNote.AI_STATUS_DISMISSED, 200),
                        pending = editor.getAiNotesByStatus(AbstractNote.AI_STATUS_PENDING, 200),
                        deckNames = editor.getDeckIdToNameMap()
                    )
                }
            }
            markedNotes = loaded.marked
            improvedNotes = loaded.improved
            dismissedNotes = loaded.dismissed
            pendingNotes = loaded.pending
            deckNames = loaded.deckNames
            isLoading = false

            if (focusedId != null) {
                val pendingIdx = pendingNotes.indexOfFirst { it.id == focusedId }
                when {
                    markedNotes.any { it.id == focusedId } -> {
                        selectedTab = 0
                    }
                    pendingIdx >= 0 -> {
                        selectedTab = 3
                        pendingIndex = pendingIdx
                    }
                    improvedNotes.any { it.id == focusedId } -> {
                        selectedTab = 1
                    }
                }
                aiNotesNavigationState.focusedNoteId.value = null
            } else {
                if (selectedTab == 3 && pendingNotes.isEmpty()) {
                    selectedTab = 0
                }
                pendingIndex = if (pendingNotes.isNotEmpty()) {
                    pendingIndex.coerceIn(0, pendingNotes.lastIndex)
                } else {
                    0
                }
            }
        }

        fun persistAndSync(updatedNote: Note, toastMessage: String) {
            stopPlayback()
            scope.launch(Dispatchers.IO) {
                DbNoteEditor.instance?.updateAiReview(updatedNote)
                withContext(Dispatchers.Main) {
                    deckLoadManager.updateNote(updatedNote, keepQueueLocation = true)
                    currentNotePartManager.refreshCurrentNoteIfMatches(updatedNote)
                    AiSuggestionEvents.notifyDbChanged()
                    Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
                }
            }
        }

        fun playOriginalFiles(vararg files: String?) {
            stopPlayback()
            activePlaybackJob = scope.launch {
                for (f in files) {
                    if (!f.isNullOrBlank()) {
                        audioPlayer.suspendPlayReturningTrueIfLoadedFileChanged(f)
                    }
                }
            }
        }

        fun playTtsParts(vararg parts: Pair<String?, String?>) {
            stopPlayback()
            val speedUp = settingsStateModel.speedUpPlayback.value
            activePlaybackJob = scope.launch {
                for ((text, localeTag) in parts) {
                    if (!text.isNullOrBlank()) {
                        TtsSpeaker.speakAndAwaitCompletion(
                            message = text,
                            speedUp = speedUp,
                            localeTag = localeTag,
                        )
                    }
                }
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            val showPendingTab = pendingNotes.isNotEmpty()
            val effectiveTab = if (!showPendingTab && selectedTab == 3) 0 else selectedTab
            TabRow(selectedTabIndex = effectiveTab) {
                Tab(
                    selected = effectiveTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("Marked\n(${markedNotes.size})", textAlign = TextAlign.Center, maxLines = 2) }
                )
                Tab(
                    selected = effectiveTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("Improved\n(${improvedNotes.size})", textAlign = TextAlign.Center, maxLines = 2) }
                )
                Tab(
                    selected = effectiveTab == 2,
                    onClick = { selectedTab = 2 },
                    text = { Text("Dismissed\n(${dismissedNotes.size})", textAlign = TextAlign.Center, maxLines = 2) }
                )
                if (showPendingTab) {
                    Tab(
                        selected = effectiveTab == 3,
                        onClick = { selectedTab = 3 },
                        text = { Text("Pending\n(${pendingNotes.size})", textAlign = TextAlign.Center, maxLines = 2) }
                    )
                }
            }

            if (isLoading) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Loading AI notes...", style = MaterialTheme.typography.bodyLarge)
                }
                return@Column
            }

            when (effectiveTab) {
                0 -> MarkedTab(
                    notes = markedNotes,
                    deckNames = deckNames,
                    onPlayOriginal = { note -> playOriginalFiles(note.question, note.answer) },
                    onPlayTts = { note ->
                        playTtsParts(
                            note.effectiveQuestionTtsText to note.questionLocale,
                            note.effectiveAnswerTtsText to note.answerLocale,
                        )
                    },
                    onPlayFeedbackAudio = { note -> playOriginalFiles(note.aiFeedbackAudio) },
                    onStopAudio = { stopPlayback() },
                    onEdit = { note -> editingImprovedNote = note },
                    onRevertVoice = { note ->
                        val updated = note.clone().apply {
                            isUseTtsForQuestion = false
                            isUseTtsForAnswer = false
                            aiDecidedAt = System.currentTimeMillis()
                        }
                        persistAndSync(updated, "Reverted to original voice (kept marked)")
                    },
                    onUnmark = { note ->
                        val updated = note.clone().apply {
                            markedForReviewAt = 0L
                        }
                        persistAndSync(updated, "Unmarked")
                    }
                )

                1 -> ImprovedTab(
                    notes = improvedNotes,
                    deckNames = deckNames,
                    onPlayOriginal = { note -> playOriginalFiles(note.question, note.answer) },
                    onPlayTts = { note ->
                        playTtsParts(
                            note.effectiveQuestionTtsText to note.questionLocale,
                            note.effectiveAnswerTtsText to note.answerLocale,
                        )
                    },
                    onStopAudio = { stopPlayback() },
                    onEdit = { note -> editingImprovedNote = note },
                    onToggleMark = { note ->
                        val nowMarked = !note.isMarkedForReview
                        val updated = note.clone().apply {
                            markedForReviewAt = if (nowMarked) System.currentTimeMillis() else 0L
                        }
                        persistAndSync(updated, if (nowMarked) "Marked for review" else "Unmarked")
                    },
                    onRevert = { note ->
                        val updated = note.clone().apply {
                            aiSuggestionStatus = AbstractNote.AI_STATUS_DISMISSED
                            isUseTtsForQuestion = false
                            isUseTtsForAnswer = false
                            aiDecidedAt = System.currentTimeMillis()
                        }
                        persistAndSync(updated, "Reverted to original voice")
                    }
                )

                2 -> DismissedTab(
                    notes = dismissedNotes,
                    deckNames = deckNames,
                    onRestoreToPending = { note ->
                        val updated = note.clone().apply {
                            aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
                            isUseTtsForQuestion = !aiSuggestedQuestion.isNullOrBlank()
                            isUseTtsForAnswer = !aiSuggestedAnswer.isNullOrBlank()
                            aiDecidedAt = System.currentTimeMillis()
                        }
                        persistAndSync(updated, "Restored to Improved + TTS")
                    }
                )

                3 -> PendingTab(
                    notes = pendingNotes,
                    currentIndex = pendingIndex.coerceIn(0, (pendingNotes.size - 1).coerceAtLeast(0)),
                    onIndexChange = { pendingIndex = it },
                    deckNames = deckNames,
                    onPlayOriginal = { file -> playOriginalFiles(file) },
                    onPreviewTts = { text, locale -> playTtsParts(text to locale) },
                    onStopAudio = { stopPlayback() },
                    onApproveAllTts = {
                        stopPlayback()
                        scope.launch(Dispatchers.IO) {
                            val approvedCount = DbNoteEditor.instance?.approveAllPendingWithTts() ?: 0
                            withContext(Dispatchers.Main) {
                                AiSuggestionEvents.notifyDbChanged()
                                Toast.makeText(
                                    context,
                                    "Applied $approvedCount notes with TTS",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    onApproveTts = { note, q, a, qTts, aTts, qLoc, aLoc, feedback ->
                        val updated = note.clone().apply {
                            aiSuggestedQuestion = q
                            aiSuggestedAnswer = a
                            questionTtsText = NoteTtsText.normalizeOverride(q, qTts)
                            answerTtsText = NoteTtsText.normalizeOverride(a, aTts)
                            questionLocale = NoteLocale.normalize(qLoc)
                            answerLocale = NoteLocale.normalize(aLoc)
                            aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
                            isUseTtsForQuestion = true
                            isUseTtsForAnswer = true
                            recordDecision(feedback)
                        }
                        persistAndSync(updated, "Approved with TTS")
                    },
                    onApproveTextOnly = { note, q, a, qTts, aTts, qLoc, aLoc, feedback ->
                        val updated = note.clone().apply {
                            aiSuggestedQuestion = q
                            aiSuggestedAnswer = a
                            questionTtsText = NoteTtsText.normalizeOverride(q, qTts)
                            answerTtsText = NoteTtsText.normalizeOverride(a, aTts)
                            questionLocale = NoteLocale.normalize(qLoc)
                            answerLocale = NoteLocale.normalize(aLoc)
                            aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
                            isUseTtsForQuestion = false
                            isUseTtsForAnswer = false
                            recordDecision(feedback)
                        }
                        persistAndSync(updated, "Approved text (keeping original voice)")
                    },
                    onDismiss = { note, feedback ->
                        val updated = note.clone().apply {
                            aiSuggestionStatus = AbstractNote.AI_STATUS_DISMISSED
                            isUseTtsForQuestion = false
                            isUseTtsForAnswer = false
                            recordDecision(feedback)
                        }
                        persistAndSync(updated, "Suggestion dismissed")
                    },
                    onOpenSettings = {
                        topModeFlowProvider.modeModel.value = Mode.Settings
                    }
                )
            }
        }

        val noteToEdit = editingImprovedNote
        if (noteToEdit != null) {
            EditImprovedNoteDialog(
                note = noteToEdit,
                onPreviewTts = { text, locale -> playTtsParts(text to locale) },
                onDismiss = {
                    stopPlayback()
                    editingImprovedNote = null
                },
                onSave = { newQ, newA, newQTts, newATts, ttsQ, ttsA, qLoc, aLoc, feedback, keepMarked ->
                    editingImprovedNote = null
                    val updated = noteToEdit.clone().apply {
                        aiSuggestedQuestion = newQ
                        aiSuggestedAnswer = newA
                        questionTtsText = NoteTtsText.normalizeOverride(newQ, newQTts)
                        answerTtsText = NoteTtsText.normalizeOverride(newA, newATts)
                        isUseTtsForQuestion = ttsQ
                        isUseTtsForAnswer = ttsA
                        questionLocale = NoteLocale.normalize(qLoc)
                        answerLocale = NoteLocale.normalize(aLoc)
                        if (newQ.isNotBlank() || newA.isNotBlank()) {
                            aiSuggestionStatus = AbstractNote.AI_STATUS_APPROVED
                        }
                        markedForReviewAt = if (keepMarked) {
                            markedForReviewAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                        } else {
                            0L
                        }
                        recordDecision(feedback)
                    }
                    persistAndSync(updated, if (keepMarked) "Saved (kept marked for review)" else "Saved")
                }
            )
        }
    }

    /**
     * Stamps a user decision. A non-blank reason replaces the stored feedback; a blank one
     * keeps any earlier reason so editing later doesn't erase what was already written.
     */
    private fun Note.recordDecision(feedback: String) {
        val trimmed = feedback.trim()
        if (trimmed.isNotEmpty()) {
            aiFeedback = trimmed
        }
        aiDecidedAt = System.currentTimeMillis()
    }

    @Composable
    private fun MarkedTab(
        notes: List<Note>,
        deckNames: Map<Int, String>,
        onPlayOriginal: (Note) -> Unit,
        onPlayTts: (Note) -> Unit,
        onPlayFeedbackAudio: (Note) -> Unit,
        onStopAudio: () -> Unit,
        onEdit: (Note) -> Unit,
        onRevertVoice: (Note) -> Unit,
        onUnmark: (Note) -> Unit,
    ) {
        if (notes.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "No notes marked for review.",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Use option 5 (Mark) during practice whenever a transcript or TTS needs fixing. Antigravity picks up marked notes in your cumulative report.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            return
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(notes, key = { it.id }) { note ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        val deckName = deckNames[note.categoryAkaDeckId] ?: "Deck #${note.categoryAkaDeckId}"
                        val ttsBadge = formatTtsAndLocaleBadge(note, textOnlyLabel = "Original voice")
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "🚩 Note #${note.id} • $deckName",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f).padding(end = 8.dp)
                            )
                            Text(
                                text = ttsBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Current Q: ${note.effectiveQuestionText ?: "(no transcript)"}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        val qSpoken = note.effectiveQuestionTtsOverride
                        if (!qSpoken.isNullOrBlank()) {
                            Text(
                                text = "Spoken Q (TTS): $qSpoken",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "Current A: ${note.effectiveAnswerText ?: "(no transcript)"}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        val aSpoken = note.effectiveAnswerTtsOverride
                        if (!aSpoken.isNullOrBlank()) {
                            Text(
                                text = "Spoken A (TTS): $aSpoken",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (note.aiSuggestionStatus == AbstractNote.AI_STATUS_PENDING &&
                            (!note.aiSuggestedQuestion.isNullOrBlank() || !note.aiSuggestedAnswer.isNullOrBlank())
                        ) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Pending AI Q: ${note.aiSuggestedQuestion ?: "(none)"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "Pending AI A: ${note.aiSuggestedAnswer ?: "(none)"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else if (note.aiSuggestionStatus == AbstractNote.AI_STATUS_APPROVED) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Original Q: ${note.questionTranscript ?: "(none)"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "Original A: ${note.answerTranscript ?: "(none)"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        AiEditAndFeedbackLines(note)
                        Spacer(Modifier.height(10.dp))
                        val compactPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        val hasOriginalAudio = !note.question.isNullOrBlank() || !note.answer.isNullOrBlank()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(
                                enabled = hasOriginalAudio,
                                contentPadding = compactPadding,
                                onClick = { onPlayOriginal(note) }
                            ) {
                                Text(if (hasOriginalAudio) "Play Original" else "TTS Only", maxLines = 1)
                            }
                            FilledTonalButton(
                                contentPadding = compactPadding,
                                onClick = { onPlayTts(note) }
                            ) {
                                Text("Play TTS", maxLines = 1)
                            }
                            if (note.hasAiFeedbackAudio()) {
                                FilledTonalButton(
                                    contentPadding = compactPadding,
                                    onClick = { onPlayFeedbackAudio(note) }
                                ) {
                                    Text("🎙️ Note", maxLines = 1)
                                }
                            }
                            TextButton(
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                onClick = onStopAudio
                            ) {
                                Text("Stop", maxLines = 1)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Button(
                                contentPadding = compactPadding,
                                onClick = { onEdit(note) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Edit / Why?", maxLines = 1)
                            }
                            if (note.isUseTtsForQuestion || note.isUseTtsForAnswer) {
                                OutlinedButton(
                                    contentPadding = compactPadding,
                                    onClick = { onRevertVoice(note) }
                                ) {
                                    Text("Orig Voice", maxLines = 1)
                                }
                            }
                            OutlinedButton(
                                contentPadding = compactPadding,
                                onClick = { onUnmark(note) }
                            ) {
                                Text("Unmark", maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun PendingTab(
        notes: List<Note>,
        currentIndex: Int,
        onIndexChange: (Int) -> Unit,
        deckNames: Map<Int, String>,
        onPlayOriginal: (String?) -> Unit,
        onPreviewTts: (String, String) -> Unit,
        onStopAudio: () -> Unit,
        onApproveAllTts: () -> Unit,
        onApproveTts: (Note, String, String, String, String, String, String, String) -> Unit,
        onApproveTextOnly: (Note, String, String, String, String, String, String, String) -> Unit,
        onDismiss: (Note, String) -> Unit,
        onOpenSettings: () -> Unit,
    ) {
        if (notes.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "No pending AI note suggestions.",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Run a Gemini batch from Settings or push an Antigravity review batch to stage suggestions here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(16.dp))
                FilledTonalButton(onClick = onOpenSettings) {
                    Text("Open Gemini Settings")
                }
            }
            return
        }

        val note = notes[currentIndex]
        var editedQuestion by remember(note.id, note.aiSuggestedQuestion, note.questionTranscript) {
            mutableStateOf(
                note.aiSuggestedQuestion?.takeIf { it.isNotBlank() }
                    ?: note.questionTranscript.orEmpty()
            )
        }
        var editedAnswer by remember(note.id, note.aiSuggestedAnswer, note.answerTranscript) {
            mutableStateOf(
                note.aiSuggestedAnswer?.takeIf { it.isNotBlank() }
                    ?: note.answerTranscript.orEmpty()
            )
        }
        var editedQuestionTts by remember(note.id, note.questionTtsText) {
            mutableStateOf(note.questionTtsText.orEmpty())
        }
        var editedAnswerTts by remember(note.id, note.answerTtsText) {
            mutableStateOf(note.answerTtsText.orEmpty())
        }
        var showSpokenFields by remember(note.id, note.questionTtsText, note.answerTtsText) {
            mutableStateOf(!note.questionTtsText.isNullOrBlank() || !note.answerTtsText.isNullOrBlank())
        }
        var editedQuestionLocale by remember(note.id, note.questionLocale) {
            mutableStateOf(NoteLocale.normalize(note.questionLocale))
        }
        var editedAnswerLocale by remember(note.id, note.answerLocale) {
            mutableStateOf(NoteLocale.normalize(note.answerLocale))
        }
        var feedbackText by remember(note.id) { mutableStateOf(note.aiFeedback.orEmpty()) }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            FilledTonalButton(
                onClick = onApproveAllTts,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Auto-apply all ${notes.size} pending with TTS")
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    enabled = currentIndex > 0,
                    onClick = { onIndexChange(currentIndex - 1) }
                ) {
                    Text("Prev")
                }
                Text(
                    text = "${currentIndex + 1} / ${notes.size}",
                    style = MaterialTheme.typography.titleMedium
                )
                OutlinedButton(
                    enabled = currentIndex < notes.lastIndex,
                    onClick = { onIndexChange(currentIndex + 1) }
                ) {
                    Text("Next")
                }
            }

            Spacer(Modifier.height(12.dp))

            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    val deckName = deckNames[note.categoryAkaDeckId] ?: "Deck #${note.categoryAkaDeckId}"
                    Text(
                        text = "Note #${note.id} • $deckName",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (!note.aiReviewModel.isNullOrBlank()) {
                        Text(
                            text = "Reviewed by: ${note.aiReviewModel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (!note.aiDubiousReason.isNullOrBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(
                                    text = "Why flagged",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = note.aiDubiousReason,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text("Original Transcripts", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Q: ${note.questionTranscript?.takeIf { it.isNotBlank() } ?: "(no transcript)"}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "A: ${note.answerTranscript?.takeIf { it.isNotBlank() } ?: "(no transcript)"}",
                        style = MaterialTheme.typography.bodyMedium
                    )

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val compactPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        OutlinedButton(
                            enabled = !note.question.isNullOrBlank(),
                            contentPadding = compactPadding,
                            onClick = { onPlayOriginal(note.question) }
                        ) {
                            Text("Play Original Q", maxLines = 1)
                        }
                        OutlinedButton(
                            enabled = !note.answer.isNullOrBlank(),
                            contentPadding = compactPadding,
                            onClick = { onPlayOriginal(note.answer) }
                        ) {
                            Text("Play Original A", maxLines = 1)
                        }
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            onClick = onStopAudio
                        ) {
                            Text("Stop", maxLines = 1)
                        }
                    }

                    Divider(modifier = Modifier.padding(vertical = 12.dp))

                    Text("Suggested Improvement (Editable)", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = editedQuestion,
                        onValueChange = { editedQuestion = it },
                        label = { Text("Suggested Question") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = editedAnswer,
                        onValueChange = { editedAnswer = it },
                        label = { Text("Suggested Answer") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2
                    )
                    Spacer(Modifier.height(6.dp))
                    FilterChip(
                        selected = showSpokenFields,
                        onClick = { showSpokenFields = !showSpokenFields },
                        label = { Text(if (showSpokenFields) "Hide separate spoken TTS text" else "+ Separate spoken TTS text") }
                    )
                    if (showSpokenFields) {
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = editedQuestionTts,
                            onValueChange = { editedQuestionTts = it },
                            label = { Text("Question Spoken / TTS (optional)") },
                            placeholder = { Text("Leave blank to speak question as written") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 1
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = editedAnswerTts,
                            onValueChange = { editedAnswerTts = it },
                            label = { Text("Answer Spoken / TTS (optional)") },
                            placeholder = { Text("e.g. Exclamation point, exclamation point.") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 1
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    LocalePartSelector(
                        label = "Question TTS Locale",
                        selectedLocale = editedQuestionLocale,
                        onLocaleChange = { editedQuestionLocale = it },
                        resetKey = note.id,
                    )
                    Spacer(Modifier.height(6.dp))
                    LocalePartSelector(
                        label = "Answer TTS Locale",
                        selectedLocale = editedAnswerLocale,
                        onLocaleChange = { editedAnswerLocale = it },
                        resetKey = note.id,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val compactPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        val previewQ = editedQuestionTts.trim().ifEmpty { editedQuestion.trim() }
                        val previewA = editedAnswerTts.trim().ifEmpty { editedAnswer.trim() }
                        FilledTonalButton(
                            enabled = previewQ.isNotBlank(),
                            contentPadding = compactPadding,
                            onClick = { onPreviewTts(previewQ, editedQuestionLocale) }
                        ) {
                            Text("Preview TTS Q", maxLines = 1)
                        }
                        FilledTonalButton(
                            enabled = previewA.isNotBlank(),
                            contentPadding = compactPadding,
                            onClick = { onPreviewTts(previewA, editedAnswerLocale) }
                        ) {
                            Text("Preview TTS A", maxLines = 1)
                        }
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            onClick = onStopAudio
                        ) {
                            Text("Stop", maxLines = 1)
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = feedbackText,
                        onValueChange = { feedbackText = it },
                        label = { Text("Why? (optional, helps improve the rules)") },
                        placeholder = { Text("e.g. keep my hint as \"Tango phrase\"") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2
                    )

                    Spacer(Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                onApproveTts(
                                    note,
                                    editedQuestion.trim(),
                                    editedAnswer.trim(),
                                    editedQuestionTts.trim(),
                                    editedAnswerTts.trim(),
                                    editedQuestionLocale,
                                    editedAnswerLocale,
                                    feedbackText
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Approve + TTS")
                        }
                        FilledTonalButton(
                            onClick = {
                                onApproveTextOnly(
                                    note,
                                    editedQuestion.trim(),
                                    editedAnswer.trim(),
                                    editedQuestionTts.trim(),
                                    editedAnswerTts.trim(),
                                    editedQuestionLocale,
                                    editedAnswerLocale,
                                    feedbackText
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Approve Text")
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { onDismiss(note, feedbackText) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Dismiss Suggestion")
                    }
                }
            }
        }
    }

    @Composable
    private fun ImprovedTab(
        notes: List<Note>,
        deckNames: Map<Int, String>,
        onPlayOriginal: (Note) -> Unit,
        onPlayTts: (Note) -> Unit,
        onStopAudio: () -> Unit,
        onEdit: (Note) -> Unit,
        onToggleMark: (Note) -> Unit,
        onRevert: (Note) -> Unit,
    ) {
        if (notes.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("No approved note improvements yet.", style = MaterialTheme.typography.titleMedium)
            }
            return
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(notes, key = { it.id }) { note ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        val deckName = deckNames[note.categoryAkaDeckId] ?: "Deck #${note.categoryAkaDeckId}"
                        val ttsBadge = formatTtsAndLocaleBadge(note, textOnlyLabel = "Text only (original voice)")
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            val markPrefix = if (note.isMarkedForReview) "🚩 " else ""
                            Text(
                                text = "${markPrefix}Note #${note.id} • $deckName",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f).padding(end = 8.dp)
                            )
                            Text(
                                text = ttsBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Improved Q: ${note.effectiveQuestionText.orEmpty()}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        val qSpoken = note.effectiveQuestionTtsOverride
                        if (!qSpoken.isNullOrBlank()) {
                            Text(
                                text = "Spoken Q (TTS): $qSpoken",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "Improved A: ${note.effectiveAnswerText.orEmpty()}",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        val aSpoken = note.effectiveAnswerTtsOverride
                        if (!aSpoken.isNullOrBlank()) {
                            Text(
                                text = "Spoken A (TTS): $aSpoken",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val hasOriginalAudio = !note.question.isNullOrBlank() || !note.answer.isNullOrBlank()
                        Spacer(Modifier.height(6.dp))
                        if (hasOriginalAudio) {
                            Text(
                                text = "Original Q: ${note.questionTranscript ?: "(none)"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "Original A: ${note.answerTranscript ?: "(none)"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = "Source: Split / TTS-only card (no audio recording)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        AiEditAndFeedbackLines(note)
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                enabled = hasOriginalAudio,
                                onClick = { onPlayOriginal(note) }
                            ) {
                                Text(if (hasOriginalAudio) "Play Original" else "TTS Only")
                            }
                            FilledTonalButton(onClick = { onPlayTts(note) }) {
                                Text("Play TTS")
                            }
                            TextButton(onClick = onStopAudio) {
                                Text("Stop")
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        val compactActionPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilledTonalButton(
                                contentPadding = compactActionPadding,
                                onClick = { onEdit(note) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Edit", maxLines = 1)
                            }
                            OutlinedButton(
                                contentPadding = compactActionPadding,
                                onClick = { onToggleMark(note) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(if (note.isMarkedForReview) "Unmark" else "Mark", maxLines = 1)
                            }
                            OutlinedButton(
                                contentPadding = compactActionPadding,
                                onClick = { onRevert(note) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Revert", maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun DismissedTab(
        notes: List<Note>,
        deckNames: Map<Int, String>,
        onRestoreToPending: (Note) -> Unit,
    ) {
        if (notes.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("No dismissed suggestions.", style = MaterialTheme.typography.titleMedium)
            }
            return
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(notes, key = { it.id }) { note ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        val deckName = deckNames[note.categoryAkaDeckId] ?: "Deck #${note.categoryAkaDeckId}"
                        Text(
                            text = "Note #${note.id} • $deckName",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (!note.aiDubiousReason.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "Reason: ${note.aiDubiousReason}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("Original Q: ${note.questionTranscript ?: "(none)"}", style = MaterialTheme.typography.bodySmall)
                        Text("Original A: ${note.answerTranscript ?: "(none)"}", style = MaterialTheme.typography.bodySmall)
                        Divider(modifier = Modifier.padding(vertical = 6.dp))
                        Text("Suggested Q: ${note.aiSuggestedQuestion ?: "(none)"}", style = MaterialTheme.typography.bodyMedium)
                        val dismissedQSpoken = NoteTtsText.normalizeOverride(note.aiSuggestedQuestion, note.questionTtsText)
                        if (dismissedQSpoken.isNotEmpty()) {
                            Text("Spoken Q (TTS): $dismissedQSpoken", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text("Suggested A: ${note.aiSuggestedAnswer ?: "(none)"}", style = MaterialTheme.typography.bodyMedium)
                        val dismissedASpoken = NoteTtsText.normalizeOverride(note.aiSuggestedAnswer, note.answerTtsText)
                        if (dismissedASpoken.isNotEmpty()) {
                            Text("Spoken A (TTS): $dismissedASpoken", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        AiEditAndFeedbackLines(note)
                        Spacer(Modifier.height(8.dp))
                        FilledTonalButton(onClick = { onRestoreToPending(note) }) {
                            Text("Restore + TTS")
                        }
                    }
                }
            }
        }
    }

    /** Shows what the AI originally suggested (only if you edited it) and your feedback. */
    @Composable
    private fun AiEditAndFeedbackLines(note: Note) {
        val origQ = note.aiOriginalSuggestedQuestion
        val origA = note.aiOriginalSuggestedAnswer
        val editedQ = !origQ.isNullOrBlank() && origQ != note.aiSuggestedQuestion
        val editedA = !origA.isNullOrBlank() && origA != note.aiSuggestedAnswer
        if (editedQ || editedA) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "You edited the AI's version:",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (editedQ) {
                Text("AI Q: $origQ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (editedA) {
                Text("AI A: $origA", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (!note.aiFeedback.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Your feedback: ${note.aiFeedback}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        if (note.hasAiFeedbackAudio()) {
            Spacer(Modifier.height(4.dp))
            val transcriptSuffix = note.aiFeedbackAudioTranscript?.takeIf { it.isNotBlank() }?.let { ": \"$it\"" } ?: " (syncs on backup)"
            Text(
                text = "🎙️ Voice feedback attached$transcriptSuffix",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }
    }

    private fun formatTtsAndLocaleBadge(note: Note, textOnlyLabel: String): String {
        val base = when {
            note.isUseTtsForQuestion && note.isUseTtsForAnswer -> "TTS: Q & A"
            note.isUseTtsForQuestion -> "TTS: Question only"
            note.isUseTtsForAnswer -> "TTS: Answer only"
            else -> textOnlyLabel
        }
        val qLoc = NoteLocale.shortBadge(note.questionLocale)
        val aLoc = NoteLocale.shortBadge(note.answerLocale)
        val localeSuffix = when {
            qLoc != null && aLoc != null && qLoc == aLoc -> "🌐 $qLoc"
            qLoc != null && aLoc != null -> "🌐 Q:$qLoc A:$aLoc"
            qLoc != null -> "🌐 Q:$qLoc"
            aLoc != null -> "🌐 A:$aLoc"
            else -> null
        }
        return if (localeSuffix != null) "$base • $localeSuffix" else base
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun LocalePartSelector(
        label: String,
        selectedLocale: String,
        onLocaleChange: (String) -> Unit,
        resetKey: Any = label,
        onTestTts: (() -> Unit)? = null,
    ) {
        val normalized = NoteLocale.normalize(selectedLocale)
        val presetTags = remember { NoteLocale.COMMON_PRESETS.map { it.tag }.toSet() }
        var showCustomInput by remember(label, resetKey) {
            mutableStateOf(normalized.isNotEmpty() && normalized !in presetTags)
        }
        var customTagText by remember(label, resetKey) {
            mutableStateOf(if (normalized !in presetTags) normalized else "")
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$label: ${NoteLocale.displayLabel(normalized)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (onTestTts != null) {
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = onTestTts
                    ) {
                        Text("Test TTS", maxLines = 1)
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (preset in NoteLocale.COMMON_PRESETS) {
                    FilterChip(
                        selected = !showCustomInput && normalized == preset.tag,
                        onClick = {
                            showCustomInput = false
                            customTagText = ""
                            onLocaleChange(preset.tag)
                        },
                        label = { Text(preset.shortLabel, maxLines = 1) }
                    )
                }
                FilterChip(
                    selected = showCustomInput,
                    onClick = { showCustomInput = !showCustomInput },
                    label = { Text("Other", maxLines = 1) }
                )
            }
            if (showCustomInput) {
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = customTagText,
                    onValueChange = { raw ->
                        customTagText = raw
                        onLocaleChange(NoteLocale.normalize(raw))
                    },
                    label = { Text("BCP-47 locale tag (e.g. es-MX, ru, la)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun EditImprovedNoteDialog(
        note: Note,
        onPreviewTts: (String, String) -> Unit,
        onDismiss: () -> Unit,
        onSave: (String, String, String, String, Boolean, Boolean, String, String, String, Boolean) -> Unit
    ) {
        var qText by remember(note.id) { mutableStateOf(note.aiSuggestedQuestion ?: note.questionTranscript.orEmpty()) }
        var aText by remember(note.id) { mutableStateOf(note.aiSuggestedAnswer ?: note.answerTranscript.orEmpty()) }
        var qTtsText by remember(note.id) { mutableStateOf(note.questionTtsText.orEmpty()) }
        var aTtsText by remember(note.id) { mutableStateOf(note.answerTtsText.orEmpty()) }
        var showSpokenFields by remember(note.id) {
            mutableStateOf(!note.questionTtsText.isNullOrBlank() || !note.answerTtsText.isNullOrBlank())
        }
        var ttsQ by remember(note.id) { mutableStateOf(note.isUseTtsForQuestion) }
        var ttsA by remember(note.id) { mutableStateOf(note.isUseTtsForAnswer) }
        var qLocale by remember(note.id) { mutableStateOf(NoteLocale.normalize(note.questionLocale)) }
        var aLocale by remember(note.id) { mutableStateOf(NoteLocale.normalize(note.answerLocale)) }
        var feedbackText by remember(note.id) { mutableStateOf(note.aiFeedback.orEmpty()) }
        var keepMarked by remember(note.id) { mutableStateOf(note.isMarkedForReview) }

        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Edit Note #${note.id}") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = qText,
                        onValueChange = { qText = it },
                        label = { Text("Improved Question") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = aText,
                        onValueChange = { aText = it },
                        label = { Text("Improved Answer") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(6.dp))
                    FilterChip(
                        selected = showSpokenFields,
                        onClick = { showSpokenFields = !showSpokenFields },
                        label = { Text(if (showSpokenFields) "Hide separate spoken TTS text" else "+ Separate spoken TTS text") }
                    )
                    if (showSpokenFields) {
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = qTtsText,
                            onValueChange = { qTtsText = it },
                            label = { Text("Question Spoken / TTS (optional)") },
                            placeholder = { Text("Leave blank to speak question as written") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = aTtsText,
                            onValueChange = { aTtsText = it },
                            label = { Text("Answer Spoken / TTS (optional)") },
                            placeholder = { Text("e.g. Exclamation point, exclamation point.") },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Speak Question via TTS")
                        Switch(checked = ttsQ, onCheckedChange = { ttsQ = it })
                    }
                    val previewQ = qTtsText.trim().ifEmpty { qText.trim() }
                    LocalePartSelector(
                        label = "Question Locale",
                        selectedLocale = qLocale,
                        onLocaleChange = { qLocale = it },
                        resetKey = note.id,
                        onTestTts = if (previewQ.isNotBlank()) {
                            { onPreviewTts(previewQ, qLocale) }
                        } else {
                            null
                        }
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Speak Answer via TTS")
                        Switch(checked = ttsA, onCheckedChange = { ttsA = it })
                    }
                    val previewA = aTtsText.trim().ifEmpty { aText.trim() }
                    LocalePartSelector(
                        label = "Answer Locale",
                        selectedLocale = aLocale,
                        onLocaleChange = { aLocale = it },
                        resetKey = note.id,
                        onTestTts = if (previewA.isNotBlank()) {
                            { onPreviewTts(previewA, aLocale) }
                        } else {
                            null
                        }
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Keep marked for Antigravity")
                        Switch(checked = keepMarked, onCheckedChange = { keepMarked = it })
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = feedbackText,
                        onValueChange = { feedbackText = it },
                        label = { Text("Why? (optional, helps improve the rules)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    onSave(
                        qText.trim(),
                        aText.trim(),
                        qTtsText.trim(),
                        aTtsText.trim(),
                        ttsQ,
                        ttsA,
                        qLocale,
                        aLocale,
                        feedbackText,
                        keepMarked
                    )
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        )
    }

    private data class LoadedAiNotes(
        val marked: List<Note>,
        val improved: List<Note>,
        val dismissed: List<Note>,
        val pending: List<Note>,
        val deckNames: Map<Int, String>
    )
}
