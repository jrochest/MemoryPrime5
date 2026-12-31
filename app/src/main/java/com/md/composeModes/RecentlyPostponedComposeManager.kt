package com.md.composeModes

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Divider
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import com.md.AudioPlayer
import com.md.DbNoteEditor
import com.md.modesetters.PracticeModeStateHandler
import com.md.modesetters.TtsSpeaker
import com.md.provider.Note
import com.md.workers.AiSuggestionEvents
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@ActivityScoped
class RecentlyPostponedComposeManager @Inject constructor(
    @ActivityContext val context: Context,
    private val audioPlayer: AudioPlayer,
    private val settingsStateModel: SettingsModeStateModel,
    private val practiceModeStateHandler: PracticeModeStateHandler,
) {
    private val dateFormatter = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())

    @Composable
    fun compose() {
        val dbVersion by AiSuggestionEvents.dbChangedVersion.collectAsState()
        val scope = rememberCoroutineScope()

        var reloadCounter by remember { mutableStateOf(0) }
        var notes by remember { mutableStateOf<List<Note>>(emptyList()) }
        var deckNames by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
        var isLoading by remember { mutableStateOf(true) }
        var playingNoteId by remember { mutableStateOf<Int?>(null) }
        var playbackJob by remember { mutableStateOf<Job?>(null) }

        fun stopPlayback() {
            playbackJob?.cancel()
            playbackJob = null
            playingNoteId = null
            audioPlayer.pause()
            TtsSpeaker.stop()
        }

        DisposableEffect(Unit) {
            onDispose {
                stopPlayback()
            }
        }

        LaunchedEffect(dbVersion, reloadCounter) {
            isLoading = true
            val loaded = withContext(Dispatchers.IO) {
                val editor = DbNoteEditor.instance
                if (editor == null) {
                    emptyList<Note>() to emptyMap<Int, String>()
                } else {
                    editor.getRecentlyPostponedNotes(14) to editor.getDeckIdToNameMap()
                }
            }
            notes = loaded.first
            deckNames = loaded.second
            isLoading = false
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            Text(
                text = "Recently Postponed (last 14 days)",
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${notes.size} postponed note${if (notes.size == 1) "" else "s"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))

            if (isLoading) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Loading postponed notes...")
                }
                return@Column
            }

            if (notes.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "No notes postponed in the last 14 days.",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                return@Column
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(notes, key = { it.id }) { note ->
                    val isPlayingThis = playingNoteId == note.id
                    val deckName = deckNames[note.categoryAkaDeckId] ?: "Deck #${note.categoryAkaDeckId}"
                    val postponedTime = note.postponedAt
                    val relativeStr = DateUtils.getRelativeTimeSpanString(
                        postponedTime,
                        System.currentTimeMillis(),
                        DateUtils.MINUTE_IN_MILLIS
                    )
                    val dateStr = dateFormatter.format(Date(postponedTime))

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Note #${note.id} • $deckName",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Postponed $relativeStr ($dateStr)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "Q: ${note.effectiveQuestionText?.takeIf { it.isNotBlank() } ?: "(no transcript)"}",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            val qSpoken = note.effectiveQuestionTtsOverride
                            if (!qSpoken.isNullOrBlank()) {
                                Text(
                                    text = "Spoken Q: $qSpoken",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Divider(modifier = Modifier.padding(vertical = 6.dp))
                            Text(
                                text = "A: ${note.effectiveAnswerText?.takeIf { it.isNotBlank() } ?: "(no transcript)"}",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            val aSpoken = note.effectiveAnswerTtsOverride
                            if (!aSpoken.isNullOrBlank()) {
                                Text(
                                    text = "Spoken A: $aSpoken",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(onClick = {
                                    if (isPlayingThis) {
                                        stopPlayback()
                                    } else {
                                        stopPlayback()
                                        playingNoteId = note.id
                                        val speedUp = settingsStateModel.speedUpPlayback.value
                                        playbackJob = scope.launch {
                                            try {
                                                val qText = note.effectiveQuestionTtsText
                                                val playedQTts = if ((note.isUseTtsForQuestion || note.question.isNullOrBlank()) && !qText.isNullOrBlank()) {
                                                    TtsSpeaker.speakAndAwaitCompletion(qText, speedUp = speedUp, localeTag = note.questionLocale)
                                                } else {
                                                    false
                                                }
                                                if (!playedQTts && !note.question.isNullOrBlank()) {
                                                    audioPlayer.suspendPlayReturningTrueIfLoadedFileChanged(note.question)
                                                }

                                                val aText = note.effectiveAnswerTtsText
                                                val playedATts = if ((note.isUseTtsForAnswer || note.answer.isNullOrBlank()) && !aText.isNullOrBlank()) {
                                                    TtsSpeaker.speakAndAwaitCompletion(aText, speedUp = speedUp, localeTag = note.answerLocale)
                                                } else {
                                                    false
                                                }
                                                if (!playedATts && !note.answer.isNullOrBlank()) {
                                                    audioPlayer.suspendPlayReturningTrueIfLoadedFileChanged(note.answer)
                                                }
                                            } finally {
                                                if (playingNoteId == note.id) {
                                                    playingNoteId = null
                                                }
                                            }
                                        }
                                    }
                                }) {
                                    Text(if (isPlayingThis) "Stop" else "Play")
                                }

                                Button(
                                    onClick = {
                                        stopPlayback()
                                        practiceModeStateHandler.practiceNoteNow(note)
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Practice now")
                                }

                                FilledTonalButton(onClick = {
                                    if (isPlayingThis) stopPlayback()
                                    scope.launch(Dispatchers.IO) {
                                        DbNoteEditor.instance?.clearPostponedAt(note.id)
                                        withContext(Dispatchers.Main) {
                                            reloadCounter++
                                            AiSuggestionEvents.notifyDbChanged()
                                        }
                                    }
                                }) {
                                    Text("Clear")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
