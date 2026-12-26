package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.AppDatabase
import com.chirasu.mimiai.data.ConversationEntity
import com.chirasu.mimiai.data.RouteEntity

class SummaryEngine(
    private val db: AppDatabase,
    private val router: InferenceRouter,
) {
    suspend fun maybeSummarize(conversation: ConversationEntity, route: RouteEntity, model: String) {
        val messages = db.messageDao().getAllForConversation(conversation.id)
            // Search rows are raw JSON payloads, not conversation — never summarise them.
            .filter { !it.isStreaming && it.error == null && it.content.isNotBlank() }
            .filter { it.role == "user" || it.role == "assistant" }
        if (messages.size <= 28) return

        val keepRecent = 18
        val cutoffIndex = messages.size - keepRecent
        if (cutoffIndex <= 0) return
        val candidates = messages.take(cutoffIndex)
            .filter { conversation.summaryUpToMessageId == null || it.id > conversation.summaryUpToMessageId }
        if (candidates.size < 8) return

        val transcript = buildString {
            if (conversation.summary.isNotBlank()) {
                append("Existing summary:\n").append(conversation.summary).append("\n\n")
            }
            append("New older messages to fold in:\n")
            candidates.forEach { append(it.role.uppercase()).append(": ").append(it.content.take(1200)).append('\n') }
        }
        val req = GenerationRequest(
            route = route,
            model = model,
            systemPrompt = """
Summarize earlier conversation for continuity in a private character chat. Preserve concrete facts, decisions, preferences, unresolved questions, project state, promises, and emotionally relevant context. Do not invent anything. Do not write in character. Keep it compact and useful for continuing the conversation later.
""".trimIndent(),
            messages = listOf(AiMessage("user", transcript)),
            temperature = 0.2,
            topP = 0.8,
            maxTokens = 420,
            effort = false,
        )
        runCatching {
            val summary = router.adapter(route).complete(req).text.trim()
            if (summary.isNotBlank()) {
                db.conversationDao().updateSummary(
                    conversation.id,
                    summary,
                    candidates.last().id,
                )
            }
        }
    }
}
