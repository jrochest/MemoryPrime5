package com.md.modesetters

import android.content.Context
import androidx.lifecycle.lifecycleScope
import com.md.*
import com.md.composeModes.CurrentNotePartManager
import com.md.provider.Deck
import com.md.provider.Note
import dagger.hilt.android.qualifiers.ActivityContext
import dagger.hilt.android.scopes.ActivityScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Provider


@ActivityScoped
class DeckLoadManager @Inject constructor(
    @ActivityContext val context: Context,
    private val revisionQueueProvider: Provider<RevisionQueue>,
    val currentNotePartManager: CurrentNotePartManager,) {
    val decks = MutableStateFlow<List<DeckInfo>?>(null)
    val deckIdToDeckSize = MutableStateFlow<Map<Int, Int>?>(null)

    private var needsToLoadDecksFromDatabase = true

    val activity: SpacedRepeaterActivity by lazy {
        context as SpacedRepeaterActivity
    }

    init {
        activity.lifecycleScope.launch {
            refreshDeckListAndFocusFirstActiveNonemptyQueue()
        }
    }

    fun updateNote(note: Note, keepQueueLocation: Boolean) {
        decks.value?.firstOrNull { it.id == note.categoryAkaDeckId }?.let {
            it.revisionQueue.updateNote(note, keepQueueLocation = keepQueueLocation)
        }
    }

    suspend fun refreshAiFieldsInMemory() {
        val editor = DbNoteEditor.instance ?: return
        val currentDecks = decks.value ?: return
        val allIds = currentDecks.flatMap { it.revisionQueue.getAllNoteIds() }.toMutableSet()
        val activeNoteId = currentNotePartManager.noteStateFlow.value?.currentNote?.id
        if (activeNoteId != null) {
            allIds.add(activeNoteId)
        }
        if (allIds.isEmpty()) return
        val startMs = android.os.SystemClock.elapsedRealtime()
        val freshById = withContext(Dispatchers.IO) {
            editor.getNotesByIds(allIds)
        }
        // Refresh the on-screen note BEFORE mutating queue entries in place: the current
        // note is usually the same object as its queue entry, so updating the queue first
        // would make the change look like a no-op and the card would never redraw.
        if (activeNoteId != null) {
            freshById[activeNoteId]?.let { fresh ->
                currentNotePartManager.refreshCurrentNoteIfMatches(fresh)
            }
        }
        for (deck in currentDecks) {
            deck.revisionQueue.refreshAiFieldsFrom(freshById)
        }
        android.util.Log.i(
            "DeckLoadManager",
            "refreshAiFieldsInMemory: ${allIds.size} notes in ${android.os.SystemClock.elapsedRealtime() - startMs} ms"
        )
    }

    suspend fun addInsertedNotesToQueues(noteIds: List<Int>) {
        if (noteIds.isEmpty()) return
        val editor = DbNoteEditor.instance ?: return
        val currentDecks = decks.value ?: return
        val insertedById = withContext(Dispatchers.IO) {
            editor.getNotesByIds(noteIds)
        }
        val deckMap = currentDecks.associateBy { it.id }
        val updatedSizes = deckIdToDeckSize.value?.toMutableMap()
        var addedCount = 0
        for (id in noteIds) {
            val note = insertedById[id] ?: continue
            val deck = deckMap[note.categoryAkaDeckId] ?: continue
            if (id !in deck.revisionQueue.getAllNoteIds()) {
                deck.revisionQueue.add(note)
                addedCount++
                if (updatedSizes != null) {
                    updatedSizes[deck.id] = (updatedSizes[deck.id] ?: 0) + 1
                }
            }
        }
        if (addedCount > 0 && updatedSizes != null) {
            deckIdToDeckSize.value = updatedSizes
        }
        android.util.Log.i("DeckLoadManager", "addInsertedNotesToQueues: added $addedCount new notes")
    }

    suspend fun reloadDecksFromDatabase() {
        withContext(Dispatchers.Main) {
            needsToLoadDecksFromDatabase = true
        }
        refreshDeckListAndFocusFirstActiveNonemptyQueue()
    }

    suspend fun refreshDeckListAndFocusFirstActiveNonemptyQueue() {
        withContext(Dispatchers.Main) {
            // Load deck just once and afterward make the in memory the source of truth and keep
            // DB up to date manually.
            if (this@DeckLoadManager.needsToLoadDecksFromDatabase) {
                this@DeckLoadManager.needsToLoadDecksFromDatabase = false
                val queryDeck = DbNoteEditor.instance!!.queryDeck()
                 withContext(Dispatchers.IO) {
                    val deckInfoList = mutableListOf<DeckInfo>()
                    val deckList = mutableListOf<Deck>()
                    for (deck in queryDeck) {
                        deckList.add(Deck(deck.id, deck.name))
                    }

                    for (deck in deckList) {
                        val revisionQueue = revisionQueueProvider.get()
                        revisionQueue.populate(DbNoteEditor.instance!!, deck.id)
                        val deckInfo = DeckInfo(deck, revisionQueue)
                        deckInfoList.add(deckInfo)
                    }

                    withContext(Dispatchers.Main) {
                        decks.value = deckInfoList
                    }

                    val noteEditor = checkNotNull(DbNoteEditor.instance)
                     // The sizes are not important for starting so delay loading them.
                    val localDeckIdToDeckSize = mutableMapOf<Int, Int>()
                    for (deck in deckList) {
                        val itemsInDeck = noteEditor.getDeckCount(deck.id)
                        localDeckIdToDeckSize[deck.id] = itemsInDeck
                    }
                    withContext(Dispatchers.Main) {
                        deckIdToDeckSize.value = localDeckIdToDeckSize
                    }
                    deckInfoList
                }
            }
        }
    }
}

