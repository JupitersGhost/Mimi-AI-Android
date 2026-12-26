package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.MemoryEntity
import com.chirasu.mimiai.data.MessageEntity
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Decides which memories are worth spending context on for the turn about to be generated.
 *
 * The old behaviour was "newest twenty, always" — on a 4096-token box that spent most of the
 * optional budget on whatever happened to be recorded last, whether or not it had anything to do
 * with what was just asked. This ranks instead: memories that share rare wording with the current
 * turn come first, pinned ones are always kept, and a small floor of recent memories survives even
 * when nothing matches so the character never reads as freshly amnesiac during small talk.
 *
 * Deliberately lexical and dependency-free. There is no embedding model on the other end of this
 * app — the phone is a thin client — so scoring has to be something a phone can do in microseconds
 * against a list the user curated by hand. TF-IDF-flavoured overlap is crude but it reliably beats
 * recency, which is the bar that matters here.
 *
 * Pure Kotlin with no Android or Room dependencies beyond the entity, so it is unit-testable.
 */
object MemoryRanker {

    /** How many of the most recent user turns feed the query, newest first. */
    const val QUERY_TURNS = 3

    /** Unpinned memories kept even with zero lexical overlap, so continuity survives small talk. */
    const val RECENCY_FLOOR = 3

    /** Weight applied to user turn n back; index 0 is the turn being answered. */
    private val TURN_WEIGHTS = doubleArrayOf(1.0, 0.45, 0.2)

    /**
     * Words too common to carry signal. Matching on these is what makes naive overlap scoring
     * useless — every memory contains "the" and "you".
     */
    private val STOPWORDS = setOf(
        "the", "and", "for", "but", "not", "you", "your", "yours", "his", "her", "hers", "its",
        "our", "ours", "their", "theirs", "him", "she", "they", "them", "this", "that", "these",
        "those", "there", "here", "what", "when", "where", "which", "who", "whom", "whose", "why",
        "how", "all", "any", "both", "each", "few", "more", "most", "other", "some", "such", "own",
        "same", "than", "too", "very", "can", "will", "just", "don", "should", "now", "are", "was",
        "were", "been", "being", "have", "has", "had", "having", "does", "did", "doing", "would",
        "could", "shall", "may", "might", "must", "with", "from", "into", "onto", "about", "against",
        "between", "through", "during", "before", "after", "above", "below", "over", "under",
        "again", "once", "only", "also", "even", "still", "get", "got", "let", "say", "said", "like",
        "want", "know", "think", "make", "made", "one", "two", "out", "off", "yes", "yeah", "okay",
    )

    private data class Candidate(
        val memory: MemoryEntity,
        val tokens: Set<String>,
        var score: Double = 0.0,
    )

    /**
     * Orders [memories] best-first for the given conversation turns and trims to [limit].
     *
     * [queryTurns] is the recent user text, newest first. Pass an empty list and the result is
     * simply pinned-then-newest, i.e. the old behaviour.
     */
    fun select(
        memories: List<MemoryEntity>,
        queryTurns: List<String>,
        limit: Int,
    ): List<MemoryEntity> {
        if (memories.isEmpty() || limit <= 0) return emptyList()

        val candidates = memories.map { Candidate(it, tokenize(it.text)) }
        val queryWeights = weighQuery(queryTurns)

        if (queryWeights.isNotEmpty()) {
            val idf = inverseDocumentFrequency(candidates)
            for (c in candidates) {
                if (c.tokens.isEmpty()) continue
                var raw = 0.0
                for (t in c.tokens) {
                    val qw = queryWeights[t] ?: continue
                    raw += qw * (idf[t] ?: 0.0)
                }
                // Length normalisation: without it a rambling memory outscores a precise one purely
                // by owning more tokens and therefore more chances to match.
                c.score = if (raw == 0.0) 0.0 else raw / sqrt(c.tokens.size.toDouble())
            }
        }

        // Best first; ties fall back to newest, which is what the old code did for everything.
        val ordered = candidates.sortedWith(
            compareByDescending<Candidate> { it.score }
                .thenByDescending { it.memory.createdAt }
                .thenByDescending { it.memory.id }
        )

        val pinned = ordered.filter { it.memory.pinned }
        val unpinned = ordered.filterNot { it.memory.pinned }

        // A pin is the user saying "keep this in front of you", so it outranks any score.
        val picked = ArrayList<MemoryEntity>(limit)
        pinned.take(limit).forEach { picked.add(it.memory) }

        val relevant = unpinned.filter { it.score > 0.0 }
        val filler = unpinned.filter { it.score == 0.0 }
            .sortedWith(
                compareByDescending<Candidate> { it.memory.createdAt }.thenByDescending { it.memory.id }
            )
            .take(RECENCY_FLOOR)

        for (c in relevant) {
            if (picked.size >= limit) break
            picked.add(c.memory)
        }
        for (c in filler) {
            if (picked.size >= limit) break
            picked.add(c.memory)
        }
        return picked
    }

    /**
     * Ranks past chat messages against recent query turns for contextual memory (Chat Log RAG).
     * Only returns messages with non-zero lexical overlap with user query terms.
     */
    fun rankMessages(
        messages: List<MessageEntity>,
        queryTurns: List<String>,
        limit: Int = 4,
    ): List<MessageEntity> {
        if (messages.isEmpty() || limit <= 0 || queryTurns.isEmpty()) return emptyList()
        val queryWeights = weighQuery(queryTurns)
        if (queryWeights.isEmpty()) return emptyList()

        data class ScoredMessage(val message: MessageEntity, val score: Double)
        val scored = ArrayList<ScoredMessage>()

        for (m in messages) {
            val content = m.content.trim()
            if (content.isBlank() || content.startsWith("✧ [MoE]") || content.startsWith("[MOE_STATE:")) continue
            val tokens = tokenize(content)
            if (tokens.isEmpty()) continue
            var raw = 0.0
            for (t in tokens) {
                val qw = queryWeights[t] ?: continue
                raw += qw
            }
            if (raw > 0.0) {
                val score = raw / sqrt(tokens.size.toDouble())
                scored.add(ScoredMessage(m, score))
            }
        }

        return scored
            .sortedWith(compareByDescending<ScoredMessage> { it.score }.thenByDescending { it.message.createdAt })
            .take(limit)
            .map { it.message }
    }

    /** Query tokens mapped to the strongest weight they appear at across the supplied turns. */
    private fun weighQuery(queryTurns: List<String>): Map<String, Double> {
        val weights = HashMap<String, Double>()
        queryTurns.forEachIndexed { index, turn ->
            val weight = TURN_WEIGHTS.getOrNull(index) ?: return@forEachIndexed
            for (t in tokenize(turn)) {
                val existing = weights[t]
                if (existing == null || weight > existing) weights[t] = weight
            }
        }
        return weights
    }

    /**
     * Rarity across the memory set itself. A term in one memory out of forty is a strong signal;
     * a term in half of them says nothing, which is how a shared first name stops dominating.
     */
    private fun inverseDocumentFrequency(candidates: List<Candidate>): Map<String, Double> {
        val n = candidates.size.toDouble()
        val df = HashMap<String, Int>()
        for (c in candidates) for (t in c.tokens) df[t] = (df[t] ?: 0) + 1
        return df.mapValues { (_, count) -> ln(1.0 + n / (1.0 + count)) }
    }

    /** Lowercased, de-punctuated, stopword-stripped, crudely stemmed distinct terms. */
    internal fun tokenize(text: String): Set<String> {
        val out = LinkedHashSet<String>()
        val word = StringBuilder()
        fun flush() {
            if (word.isEmpty()) return
            val raw = word.toString()
            word.setLength(0)
            if (raw.length < 3) return
            if (raw in STOPWORDS) return
            // Stemming can land on a stopword ("wants" -> "want"), so filter on both forms.
            val stemmed = stem(raw)
            if (stemmed in STOPWORDS) return
            out.add(stemmed)
        }
        for (ch in text) {
            if (ch.isLetterOrDigit()) word.append(ch.lowercaseChar()) else flush()
        }
        flush()
        return out
    }

    /**
     * Enough suffix stripping to match "guitars" against "guitar" and "recording" against "record".
     * Not a real stemmer — a real one would need a table this app has no reason to carry.
     */
    internal fun stem(word: String): String = when {
        word.length >= 6 && word.endsWith("ies") -> word.dropLast(3) + "y"
        word.length >= 6 && word.endsWith("ing") -> word.dropLast(3)
        word.length >= 5 && word.endsWith("ed") -> word.dropLast(2)
        word.length >= 5 && word.endsWith("ss") -> word
        word.length >= 5 && word.endsWith("s") -> word.dropLast(1)
        else -> word
    }
}
