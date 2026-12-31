package com.md.fsrs

import com.md.provider.Note
import java.util.Locale
import kotlin.math.max

/**
 * Science-grounded review queue ordering for Memory Prime:
 *
 * 1. **Priority & Retrievability (FSRS-6 Descending Retrievability):**
 *    - Active acquisition/relearning notes (`grade < 2` or Learning/Relearning) come first.
 *    - Overdue review notes are grouped into 5%-wide FSRS retrievability bands in
 *      descending order (highest R first — rescuing cards near the forgetting threshold
 *      before grinding deeply decayed items, per FSRS backlog simulations).
 *
 * 2. **Hard-Repel Spoiler & Sibling Dispersion:**
 *    - Detects one-way spoilers (Card A's answer appears verbatim in Card B's question),
 *      reciprocal pairs (e.g., Capital <-> Country), duplicate answers, and high-RIF
 *      question siblings (Jaccard >= 0.55 on content tokens).
 *    - Separates repelling pairs by at least [REPEL_WINDOW] queue slots (~1+ full session)
 *      so one card never primes/spoils or inhibits another in the same study session.
 *
 * 3. **Soft Mini-Clustering (Within Each Retrievability Band):**
 *    - Groups up to [MAX_CLUSTER_SIZE] safe, non-spoiling cards sharing a broad topic
 *      domain (e.g. "In European geography, ...", "In Kotlin, ...") into mini-chapters
 *      to reduce audio-only context-switching overhead without breaking FSRS urgency.
 */
object QueueOrderOptimizer {

    const val REPEL_WINDOW = 40
    const val MAX_CLUSTER_SIZE = 7
    const val RETRIEVABILITY_BAND_SIZE = 0.05

    private val NON_DISTINCTIVE_ANSWER_PREFIX = Regex(
        "^(yes|no|true|false|both|neither|about|roughly|around|approximately|none|all)\\b",
        RegexOption.IGNORE_CASE
    )
    private val PAREN_REGEX = Regex("\\([^)]*\\)")
    private val WORD_REGEX = Regex("[a-z0-9]+")
    private val DOMAIN_PREFIX_REGEX = Regex(
        "^(?:in|during|on|for|under|within)\\s+([^,]{2,36}),\\s+",
        RegexOption.IGNORE_CASE
    )

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "what", "which", "who",
        "when", "where", "why", "how", "into", "onto", "over", "under", "about",
        "above", "below", "between", "through", "during", "before", "after", "does",
        "did", "are", "was", "were", "has", "have", "had", "not", "but", "its",
        "his", "her", "their", "our", "your", "one", "two", "three", "four", "five",
        "first", "second", "third", "most", "more", "less", "than", "also", "used",
        "uses", "using", "called", "known", "name", "named", "term", "word", "phrase",
        "hint", "blank", "besides", "unlike", "rather", "instead", "make", "makes",
        "made", "being", "been", "only", "other", "many", "some", "such", "very",
        "just", "like", "same", "part", "form", "type", "kind", "group", "main",
        "major", "new", "old", "world", "time", "year", "years", "people", "person",
        "alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel",
        "india", "juliett", "juliet", "kilo", "lima", "mike", "november", "oscar",
        "papa", "quebec", "romeo", "sierra", "tango", "uniform", "victor", "whiskey",
        "xray", "yankee", "zulu"
    )

    /**
     * Compute estimated current retrievability R in [0.0, 1.0] for a review note.
     */
    fun estimatedRetrievability(note: Note, daysSinceStart: Int): Double {
        if (note.grade < 2 || note.last_rep <= 0) return 0.0
        val elapsed = max(0, daysSinceStart - note.last_rep).toDouble()
        if (note.isFsrsMigrated && note.fsrsStability > 0f) {
            return FsrsScheduler.retrievability(note.fsrsStability.toDouble(), elapsed)
        }
        val ivl = max(1, note.interval).toDouble()
        return FsrsScheduler.retrievability(ivl, elapsed)
    }

    /**
     * Extract a normalized broad domain topic key from a note's effective question
     * (e.g., "In U.S. history, ..." -> "u.s. history"), or null if none is present.
     */
    fun extractTopicKey(questionText: String?): String? {
        if (questionText.isNullOrBlank()) return null
        val match = DOMAIN_PREFIX_REGEX.find(questionText.trim()) ?: return null
        val raw = match.groupValues[1]
            .trim()
            .lowercase(Locale.US)
            .removePrefix("the ")
            .trim()
        if (raw.length < 3) return null
        return raw
    }

    /**
     * Build the symmetric Hard-Repel adjacency map over a list of notes.
     * Two notes repel if one's answer appears in the other's question (one-way or
     * reciprocal spoiler), if they share an identical distinctive answer (duplicate),
     * or if their questions have high content-token overlap (Jaccard >= 0.55, RIF risk).
     */
    fun buildRepelGraph(notes: List<Note>): Map<Int, Set<Int>> {
        if (notes.size <= 1) return emptyMap()

        val qLowerById = HashMap<Int, String>(notes.size)
        val qTokensById = HashMap<Int, Set<String>>(notes.size)
        val qTokenToIds = HashMap<String, MutableList<Int>>(notes.size * 4)
        val distinctAnsById = HashMap<Int, String>(notes.size)
        val ansToIds = HashMap<String, MutableList<Int>>(notes.size)

        for (note in notes) {
            val qRaw = (note.effectiveQuestionText ?: "").trim()
            val aRaw = (note.effectiveAnswerText ?: "").trim()
            val qLow = PAREN_REGEX.replace(qRaw, " ").lowercase(Locale.US)
            qLowerById[note.id] = qLow

            val qToks = extractContentTokens(qLow, minLen = 4)
            qTokensById[note.id] = qToks
            for (tok in qToks) {
                qTokenToIds.getOrPut(tok) { ArrayList(4) }.add(note.id)
            }

            val aClean = PAREN_REGEX.replace(aRaw, " ")
                .trim()
                .trimEnd('.', '!', '?')
                .trim()
                .lowercase(Locale.US)
            val aWords = WORD_REGEX.findAll(aClean).map { it.value }.toList()
            if (aWords.size in 1..3 &&
                aClean.length >= 5 &&
                !NON_DISTINCTIVE_ANSWER_PREFIX.containsMatchIn(aClean) &&
                !aClean.all { it.isDigit() || it == '.' || it == '%' || it == ',' }
            ) {
                distinctAnsById[note.id] = aClean
                if (aClean.length >= 6) {
                    ansToIds.getOrPut(aClean) { ArrayList(2) }.add(note.id)
                }
            }
        }

        val repel = HashMap<Int, MutableSet<Int>>()
        fun addEdge(a: Int, b: Int) {
            if (a == b) return
            repel.getOrPut(a) { HashSet() }.add(b)
            repel.getOrPut(b) { HashSet() }.add(a)
        }

        // 1. Exact duplicate distinctive answers
        for (ids in ansToIds.values) {
            if (ids.size in 2..8) {
                for (i in ids.indices) {
                    for (j in i + 1 until ids.size) {
                        addEdge(ids[i], ids[j])
                    }
                }
            }
        }

        // 2. One-way & reciprocal lexical answer spoilers (answer phrase appears in another question)
        for ((nid, ansPhrase) in distinctAnsById) {
            val anchorTokens = extractContentTokens(ansPhrase, minLen = 4)
            if (anchorTokens.isEmpty()) continue
            // Pick rarest anchor token first to keep candidate set tiny.
            val lists = anchorTokens.mapNotNull { qTokenToIds[it] }
            if (lists.size != anchorTokens.size) continue
            val smallest = lists.minByOrNull { it.size } ?: continue
            if (smallest.size > 60) continue

            val candidates = HashSet(smallest)
            for (otherList in lists) {
                if (otherList !== smallest) {
                    candidates.retainAll(otherList.toSet())
                    if (candidates.isEmpty()) break
                }
            }
            candidates.remove(nid)
            if (candidates.isEmpty()) continue

            val phraseRegex = Regex("\\b${Regex.escape(ansPhrase)}\\b")
            for (cid in candidates) {
                val otherQ = qLowerById[cid] ?: continue
                if (phraseRegex.containsMatchIn(otherQ)) {
                    addEdge(nid, cid)
                }
            }
        }

        // 3. High-RIF sibling questions (Jaccard >= 0.55 on >= 3 shared distinctive tokens)
        val sharedCounts = HashMap<Int, Int>()
        for (note in notes) {
            val nid = note.id
            val toks = qTokensById[nid] ?: continue
            if (toks.size < 3) continue
            sharedCounts.clear()
            for (t in toks) {
                val posting = qTokenToIds[t] ?: continue
                if (posting.size > 30) continue // skip overly common domain tokens
                for (otherId in posting) {
                    if (otherId > nid) {
                        sharedCounts[otherId] = (sharedCounts[otherId] ?: 0) + 1
                    }
                }
            }
            for ((otherId, shared) in sharedCounts) {
                if (shared < 3) continue
                val otherToks = qTokensById[otherId] ?: continue
                val union = toks.size + otherToks.size - shared
                if (union > 0 && shared.toDouble() / union.toDouble() >= 0.55) {
                    addEdge(nid, otherId)
                }
            }
        }

        return repel
    }

    /**
     * Order a deck's queue with Descending Retrievability, Hard-Repel dispersion,
     * and Soft Mini-Clustering within each retrievability band.
     */
    fun orderQueue(
        notes: List<Note>,
        daysSinceStart: Int,
        repelWindow: Int = REPEL_WINDOW,
        maxClusterSize: Int = MAX_CLUSTER_SIZE,
    ): MutableList<Note> {
        if (notes.size <= 1) return notes.toMutableList()

        val repelGraph = buildRepelGraph(notes)

        val acquisition = ArrayList<Note>()
        val review = ArrayList<Note>()
        for (note in notes) {
            val fsrsState = if (note.isFsrsMigrated) {
                FsrsScheduler.CardState.fromInt(note.fsrsState)
            } else {
                null
            }
            val isAcq = note.grade < 2 ||
                fsrsState == FsrsScheduler.CardState.Learning ||
                fsrsState == FsrsScheduler.CardState.Relearning
            if (isAcq) {
                acquisition.add(note)
            } else {
                review.add(note)
            }
        }

        // Acquisition cards first (higher priority first, then older ID first).
        acquisition.sortWith(compareBy<Note>({ -it.priority }, { it.id }))

        // Review cards sorted by Descending Retrievability (higher R first among due cards),
        // respecting priority differences first if user explicitly deprioritized a card.
        val rById = HashMap<Int, Double>(review.size)
        for (note in review) {
            rById[note.id] = estimatedRetrievability(note, daysSinceStart)
        }
        review.sortWith(
            compareBy<Note>(
                { -it.priority },
                { -(rById[it.id] ?: 0.0) },
                { it.interval },
                { it.id }
            )
        )

        val topicById = HashMap<Int, String?>(notes.size)
        for (note in notes) {
            topicById[note.id] = extractTopicKey(note.effectiveQuestionText)
        }

        val ordered = ArrayList<Note>(notes.size)
        val lastPlacedIndex = HashMap<Int, Int>(notes.size)

        fun isRepelled(noteId: Int, nextIndex: Int): Boolean {
            val enemies = repelGraph[noteId] ?: return false
            for (enemyId in enemies) {
                val prev = lastPlacedIndex[enemyId]
                if (prev != null && nextIndex - prev <= repelWindow) {
                    return true
                }
            }
            return false
        }

        // Place acquisition cards while still dispersing intra-batch spoilers (e.g. newly drafted siblings).
        val deferredAcq = ArrayList<Note>()
        for (note in acquisition) {
            if (!isRepelled(note.id, ordered.size)) {
                lastPlacedIndex[note.id] = ordered.size
                ordered.add(note)
            } else {
                deferredAcq.add(note)
            }
        }

        // Group review cards into 5% retrievability bands (descending R) and apply
        // soft mini-clustering + hard-repel dispersion within each band.
        val remaining = review.toMutableList()
        // Re-inject any deferred acquisition spoilers after enough spacing or among early review cards.
        val pendingSpillover = ArrayDeque<Note>()
        pendingSpillover.addAll(deferredAcq)

        var currentTopic: String? = null
        var currentTopicRun = 0

        // Partition review cards by (priority, 5% R-band) while preserving Descending R order.
        val bands = LinkedHashMap<Pair<Int, Int>, MutableList<Note>>()
        for (note in remaining) {
            val r = rById[note.id] ?: 0.0
            val bandIdx = (r / RETRIEVABILITY_BAND_SIZE).toInt()
            val key = note.priority to bandIdx
            bands.getOrPut(key) { ArrayList() }.add(note)
        }

        val deferredReview = ArrayList<Note>()
        for (bandList in bands.values) {
            val pool = bandList.toMutableList()
            while (pool.isNotEmpty()) {
                val nextIdx = ordered.size
                // First, if a deferred acquisition card is now safe from its spoiler, place it promptly!
                val safeDeferredAcq = pendingSpillover.firstOrNull { !isRepelled(it.id, nextIdx) }
                if (safeDeferredAcq != null) {
                    pendingSpillover.remove(safeDeferredAcq)
                    lastPlacedIndex[safeDeferredAcq.id] = ordered.size
                    ordered.add(safeDeferredAcq)
                    continue
                }

                // Prefer continuing the active soft mini-cluster (same broad domain, up to maxClusterSize)
                // as long as the candidate is not repelled.
                var chosenIdx = -1
                if (currentTopic != null && currentTopicRun < maxClusterSize) {
                    for (i in pool.indices) {
                        val cand = pool[i]
                        if (topicById[cand.id] == currentTopic && !isRepelled(cand.id, nextIdx)) {
                            chosenIdx = i
                            break
                        }
                    }
                }
                // Otherwise pick the highest-R non-repelled card in this band (starting a new topic chapter).
                if (chosenIdx == -1) {
                    for (i in pool.indices) {
                        if (!isRepelled(pool[i].id, nextIdx)) {
                            chosenIdx = i
                            break
                        }
                    }
                }

                if (chosenIdx != -1) {
                    val chosen = pool.removeAt(chosenIdx)
                    val t = topicById[chosen.id]
                    if (t != null && t == currentTopic) {
                        currentTopicRun++
                    } else {
                        currentTopic = t
                        currentTopicRun = if (t != null) 1 else 0
                    }
                    lastPlacedIndex[chosen.id] = ordered.size
                    ordered.add(chosen)
                } else {
                    // Every card left in this band conflicts with a recently placed card: defer them
                    // so later bands create natural spacing before retrying them.
                    deferredReview.addAll(pool)
                    pool.clear()
                }
            }
        }

        // Append any remaining deferred acquisition cards, then deferred review cards.
        // If all remaining cards have a recent enemy, pick the one maximizing distance
        // from its most recently placed enemy so separation is always as wide as possible.
        fun minEnemyDistance(noteId: Int, nextIndex: Int): Int {
            val enemies = repelGraph[noteId] ?: return Int.MAX_VALUE
            var minDist = Int.MAX_VALUE
            for (enemyId in enemies) {
                val prev = lastPlacedIndex[enemyId]
                if (prev != null) {
                    minDist = minOf(minDist, nextIndex - prev)
                }
            }
            return minDist
        }

        val tail = ArrayList<Note>(pendingSpillover.size + deferredReview.size)
        tail.addAll(pendingSpillover)
        tail.addAll(deferredReview)
        while (tail.isNotEmpty()) {
            val nextIdx = ordered.size
            val safeIdx = tail.indexOfFirst { !isRepelled(it.id, nextIdx) }
            val bestIdx = if (safeIdx >= 0) {
                safeIdx
            } else {
                tail.indices.maxByOrNull { idx -> minEnemyDistance(tail[idx].id, nextIdx) } ?: 0
            }
            val chosen = tail.removeAt(bestIdx)
            lastPlacedIndex[chosen.id] = ordered.size
            ordered.add(chosen)
        }

        return ordered
    }

    private fun extractContentTokens(text: String, minLen: Int): Set<String> {
        val out = HashSet<String>()
        for (m in WORD_REGEX.findAll(text)) {
            val w = m.value
            if (w.length >= minLen && w !in STOP_WORDS && !w.all { it.isDigit() }) {
                out.add(w)
            }
        }
        return out
    }
}
