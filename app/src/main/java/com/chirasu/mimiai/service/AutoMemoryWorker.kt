package com.chirasu.mimiai.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.MemoryEntity
import com.chirasu.mimiai.network.AiMessage
import com.chirasu.mimiai.network.GenerationRequest
import kotlinx.coroutines.flow.first

/**
 * Project Resonance: Auto-Memory RAG Extractor
 * Background worker that silently reads recent conversations and uses the local Nano (or offline)
 * models to extract explicit facts, user preferences, and lore into the Memory Database for future RAG retrieval.
 */
class AutoMemoryWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val db = AppGraph.db
        if (!AppGraph.preferences.autoMemory.first()) return Result.success()

        val activeRoutes = db.routeDao().getAll()
        val statuses = AppGraph.routeMonitor.statuses.value
        val isLocalGgufWarm = AppGraph.localGguf.engineStatus.value.state == com.chirasu.mimiai.network.LocalGgufManager.EngineState.RUNNING

        // Pick an actually ONLINE route (preferring ONBOARD if online, or a live network/warm local route).
        val extractorRoute = activeRoutes.firstOrNull {
            it.backendType == "ONBOARD" && it.isEnabled && statuses[it.id] == com.chirasu.mimiai.network.RouteMonitor.Status.ONLINE
        } ?: activeRoutes.firstOrNull {
            it.isEnabled && it.backendType != "AUTO" && it.backendType != "SMART_AUTO" && it.backendType != "LOCAL_GGUF" &&
                statuses[it.id] == com.chirasu.mimiai.network.RouteMonitor.Status.ONLINE
        } ?: activeRoutes.firstOrNull {
            it.isEnabled && it.backendType == "LOCAL_GGUF" && isLocalGgufWarm
        } ?: return Result.success()

        val adapter = AppGraph.inferenceRouter.adapter(extractorRoute)
        val workerPrefs = applicationContext.getSharedPreferences("auto_memory_worker", Context.MODE_PRIVATE)

        // Find recent conversations that have new user/assistant messages since last extraction
        val recentConversations = db.conversationDao().getAll().take(5)

        for (conv in recentConversations) {
            val messages = db.messageDao().getAllForConversation(conv.id)
                .filter { (it.role == "user" || it.role == "assistant") && it.error == null && it.content.isNotBlank() }
                .takeLast(10)
            if (messages.isEmpty()) continue

            val newestId = messages.last().id
            val lastProcessedId = workerPrefs.getLong("last_msg_${conv.id}", 0L)
            if (newestId <= lastProcessedId) continue

            val chatHistory = messages.joinToString("\n") { "${it.role}: ${it.content}" }

            val prompt = """
                Analyze the following recent chat history. Extract any explicit facts, user preferences, 
                important lore, or permanent instructions the user gave to the assistant.
                Output ONLY the extracted facts as a succinct bulleted list. If there are no permanent 
                facts to remember, output exactly 'NONE'.
                
                Chat History:
                $chatHistory
            """.trimIndent()

            val req = GenerationRequest(
                route = extractorRoute,
                model = extractorRoute.model,
                systemPrompt = "You are a core memory extraction utility. You output only raw facts.",
                messages = listOf(AiMessage("user", prompt)),
                temperature = 0.1,
                topP = 0.8,
                maxTokens = 256,
                effort = false
            )

            try {
                val res = adapter.complete(req)
                val facts = res.text.trim()
                val looksLikeError = facts.contains("unavailable", ignoreCase = true) ||
                    facts.contains("inference error", ignoreCase = true) ||
                    facts.contains("No local .gguf", ignoreCase = true)
                if (facts.isNotBlank() && !facts.contains("NONE", ignoreCase = true) && !looksLikeError) {
                    val existing = db.memoryDao().activeForCharacter(conv.characterId, 100).map { it.text }
                    val isDuplicate = com.chirasu.mimiai.data.MemoryDeduplicator.isNearDuplicate(facts, existing)
                    if (!isDuplicate) {
                        db.memoryDao().insert(
                            MemoryEntity(
                                characterId = conv.characterId,
                                text = facts,
                                createdAt = System.currentTimeMillis(),
                                pinned = false
                            )
                        )
                    }
                }
                workerPrefs.edit().putLong("last_msg_${conv.id}", newestId).apply()
            } catch (e: Exception) {
                continue
            }
        }

        return Result.success()
    }
}
