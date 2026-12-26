package com.chirasu.mimiai.util

/**
 * Low-latency incremental sentence chunker for Voice Companion Mode.
 *
 * Extracts completed clauses/sentences as tokens stream in while avoiding false splits on:
 * - IPv4 addresses (`100.64.99.24`)
 * - Decimal/version numbers (`3.14`, `v2.10`)
 * - Common abbreviations (`Dr.`, `Mr.`, `Mrs.`, `Ms.`, `e.g.`, `i.e.`, `etc.`, `vs.`)
 * - Markdown fenced code blocks (skips raw code instead of reading syntax aloud)
 */
object StreamingTtsBuffer {

    data class ChunkResult(
        val spokenChunk: String,
        val nextOffset: Int,
    )

    private val ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "eg", "ie", "fig", "no", "vol",
    )

    private val CODE_BLOCK_REGEX = Regex("```[\\s\\S]*?```")
    private val UNCLOSED_CODE_BLOCK_REGEX = Regex("```[\\s\\S]*$")
    private val INLINE_MARKDOWN_REGEX = Regex("[*_~`#>]+")
    private val MARKDOWN_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]+\\)")
    private val MOE_TAG_REGEX = Regex("^\\[MOE:[^\\]]+]\\n?")

    /**
     * Strips markdown formatting and fenced code blocks while preserving punctuation for speech.
     * Unclosed code fences while streaming are truncated until closed so raw code isn't spoken.
     */
    fun sanitizeForSpeech(raw: String, isStreaming: Boolean): String {
        var s = raw.replace(MOE_TAG_REGEX, "")
        // Strip <think>...</think> blocks if any leaked
        s = s.replace(Regex("<think>[\\s\\S]*?</think>"), "")
        if (isStreaming) {
            val openThink = s.indexOf("<think>")
            if (openThink >= 0) s = s.substring(0, openThink)
        }
        s = s.replace(CODE_BLOCK_REGEX, " Code block omitted. ")
        if (isStreaming) {
            val unclosedFence = s.indexOf("```")
            if (unclosedFence >= 0) s = s.substring(0, unclosedFence)
        } else {
            s = s.replace(UNCLOSED_CODE_BLOCK_REGEX, " Code block omitted. ")
        }
        s = s.replace(MARKDOWN_LINK_REGEX, "$1")
        s = s.replace(INLINE_MARKDOWN_REGEX, " ")
        return s.replace(Regex("[ \\t]+"), " ")
    }

    /**
     * Extracts the next speakable sentence/clause starting at [consumedOffset] from [sanitizedText].
     *
     * When [isStreaming] is true, waits for a genuine sentence/newline boundary (or a long comma clause
     * >= 120 chars) so TTS starts speaking within ~1 sentence of first token.
     * When [isStreaming] is false, flushes any remaining tail text.
     */
    fun extractNextChunk(
        sanitizedText: String,
        consumedOffset: Int,
        isStreaming: Boolean,
    ): ChunkResult? {
        if (consumedOffset >= sanitizedText.length) return null
        val remaining = sanitizedText.substring(consumedOffset)
        if (remaining.isBlank()) return null

        val boundaryIdx = findNextBoundary(remaining)
        if (boundaryIdx >= 0) {
            val end = boundaryIdx + 1
            val piece = remaining.substring(0, end).trim()
            val nextPos = consumedOffset + end
            return if (piece.isNotBlank()) {
                ChunkResult(piece, nextPos)
            } else {
                // Skip empty whitespace/newline chunk and try recursively
                extractNextChunk(sanitizedText, nextPos, isStreaming)
            }
        }

        // If streaming a very long run-on sentence, flush at a comma/semicolon after 120 chars for low latency
        if (isStreaming && remaining.length >= 120) {
            val clauseIdx = remaining.indexOfAny(charArrayOf(',', ';', ':'), startIndex = 80)
            if (clauseIdx in 80 until remaining.length - 1 && remaining[clauseIdx + 1].isWhitespace()) {
                val end = clauseIdx + 1
                val piece = remaining.substring(0, end).trim()
                if (piece.isNotBlank()) {
                    return ChunkResult(piece, consumedOffset + end)
                }
            }
        }

        // End of stream: flush remaining tail
        if (!isStreaming) {
            val tail = remaining.trim()
            if (tail.isNotBlank()) {
                return ChunkResult(tail, sanitizedText.length)
            }
        }
        return null
    }

    private fun findNextBoundary(text: String): Int {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '\n') return i
            if (ch == '!' || ch == '?') {
                // Ensure followed by whitespace or end-of-string (if finished) or quotes
                val next = text.getOrNull(i + 1)
                if (next == null) continue // Wait for next char while streaming unless caller flushes
                if (next.isWhitespace() || next == '"' || next == '\'' || next == ')') {
                    return i
                }
            }
            if (ch == '.') {
                val prev = text.getOrNull(i - 1)
                val next = text.getOrNull(i + 1)
                // Don't split on ellipsis (...) or when next char isn't known yet while streaming
                if (next == null) continue
                if (next == '.' || prev == '.') continue
                // Don't split inside numbers/IPs/versions like 100.64.99.24 or 3.14
                if (prev != null && prev.isDigit() && next.isDigit()) continue
                // Must be followed by whitespace or closing quote/paren
                if (!next.isWhitespace() && next != '"' && next != '\'' && next != ')') continue
                // Check abbreviation immediately before period (e.g. "Dr.", "e.g.", "Mr.")
                val wordBefore = extractWordBefore(text, i).lowercase()
                if (wordBefore in ABBREVIATIONS) continue
                // Single-letter initials like "J." or "e." in "e.g."
                if (wordBefore.length == 1 && wordBefore[0].isLetter()) continue
                return i
            }
        }
        return -1
    }

    private fun extractWordBefore(text: String, periodIdx: Int): String {
        var start = periodIdx - 1
        while (start >= 0 && text[start].isLetter()) {
            start--
        }
        return text.substring(start + 1, periodIdx)
    }
}
