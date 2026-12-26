package com.chirasu.mimiai.util

import org.json.JSONArray

/**
 * Attachments for one message, stored in a single TEXT column.
 *
 * Schema v6 shipped exactly one ref per message as a bare `img:<file>` string. Rather than
 * migrate the column a second time, several images are stored as a JSON array in that same
 * field and [decode] accepts both shapes — so rows written before multi-image existed keep
 * reading correctly forever, with no migration to get wrong.
 */
object ImageRefs {
    /**
     * Each image is its own describe call on the vision node, so this is a latency budget as
     * much as a UI limit: four images on a CPU-only host is already a long wait.
     */
    const val MAX_PER_MESSAGE = 4

    fun decode(raw: String?): List<String> {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return emptyList()
        if (!value.startsWith("[")) return listOf(value)
        return runCatching {
            val arr = JSONArray(value)
            (0 until arr.length()).mapNotNull { i ->
                arr.optString(i).takeIf { it.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    /** null for an empty list, a bare ref for one, a JSON array for several. */
    fun encode(refs: List<String>): String? = when {
        refs.isEmpty() -> null
        refs.size == 1 -> refs.first()
        else -> JSONArray().apply { refs.forEach { put(it) } }.toString()
    }
}
