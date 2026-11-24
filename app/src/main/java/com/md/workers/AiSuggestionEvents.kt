package com.md.workers

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * In-process event bus notifying open UI screens and in-memory deck queues when
 * AI note reviews or transcript imports update SQLite.
 */
object AiSuggestionEvents {
    val batchLandedFlow = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val notesInsertedFlow = MutableSharedFlow<List<Int>>(extraBufferCapacity = 16)
    val deckMembershipChangedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val dbChangedVersion = MutableStateFlow(0L)

    fun notifyDbChanged() {
        dbChangedVersion.update { it + 1L }
    }

    fun notifyBatchLanded(newPendingCount: Int) {
        notifyDbChanged()
        if (newPendingCount > 0) {
            batchLandedFlow.tryEmit(newPendingCount)
        }
    }

    fun notifyNotesInserted(insertedIds: List<Int>) {
        if (insertedIds.isNotEmpty()) {
            notesInsertedFlow.tryEmit(insertedIds)
        }
    }

    fun notifyDeckMembershipChanged() {
        deckMembershipChangedFlow.tryEmit(Unit)
    }
}
