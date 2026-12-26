package com.chirasu.mimiai.data

/**
 * Lightweight, pure-Kotlin semantic/lexical deduplicator for Mimi's Memory Bank.
 * Prevents Auto-Memory extraction, manual pinning, and cross-device Mirror Sync from
 * accumulating repeated or near-identical facts.
 */
object MemoryDeduplicator {

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "are", "was", "were",
        "have", "has", "had", "not", "but", "you", "your", "user", "likes", "prefers",
        "is", "to", "in", "on", "of", "a", "an", "my", "i",
    )

    fun normalize(text: String): String =
        text.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun tokens(text: String): Set<String> =
        normalize(text)
            .split(' ')
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .toSet()

    /**
     * Jaccard similarity between two memory strings in `[0.0, 1.0]`.
     */
    fun similarity(a: String, b: String): Double {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val intersection = ta.intersect(tb).size.toDouble()
        val union = ta.union(tb).size.toDouble()
        return if (union == 0.0) 0.0 else intersection / union
    }

    /**
     * Returns true if [candidate] is an exact duplicate, strongly contained substring of an
     * existing memory, or exceeds [threshold] Jaccard token overlap with any item in [existing].
     */
    fun isNearDuplicate(
        candidate: String,
        existing: Collection<String>,
        threshold: Double = 0.72,
    ): Boolean {
        val normCand = normalize(candidate)
        if (normCand.length < 3) return true
        return existing.any { item ->
            val normItem = normalize(item)
            if (normCand == normItem) return@any true
            if (normCand.length >= 16 && normItem.length >= 16 &&
                (normItem.contains(normCand) || normCand.contains(normItem))
            ) {
                return@any true
            }
            similarity(normCand, normItem) >= threshold
        }
    }
}
