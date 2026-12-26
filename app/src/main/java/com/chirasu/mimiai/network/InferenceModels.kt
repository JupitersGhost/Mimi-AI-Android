package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.RouteEntity

data class AiMessage(val role: String, val content: String)

data class GenerationRequest(
    val route: RouteEntity,
    val model: String,
    val systemPrompt: String,
    val messages: List<AiMessage>,
    val temperature: Double,
    val topP: Double,
    val maxTokens: Int,
    val effort: Boolean,
    /** Window the request was budgeted against; Ollama needs it sent explicitly as num_ctx. */
    val contextWindow: Int = TokenBudget.DEFAULT_WINDOW,
)

data class HealthResult(
    val reachable: Boolean,
    val latencyMs: Long? = null,
    val detail: String = "",
    val models: List<String> = emptyList(),
    /**
     * Whether the currently loaded model supports reasoning/thinking.
     * true/false when detected; null when the backend didn't say.
     * llama.cpp: /props chat_template mentions enable_thinking / <think>.
     * Ollama: /api/show capabilities contains "thinking".
     */
    val supportsThinking: Boolean? = null,
    /** Server's configured context window, when it reports one. */
    val contextTokens: Int? = null,
    /**
     * Whether the served model can accept images.
     * Ollama lists "vision" in /api/show capabilities; llama.cpp doesn't say, so it stays null.
     */
    val supportsVision: Boolean? = null,
)

/**
 * [model] is what the server actually served, which is not necessarily what the route was
 * configured with. llama.cpp ignores the requested model entirely and serves whatever GGUF is
 * loaded, so the route's label is only ever a guess.
 */
data class GenerationResult(
    val text: String,
    val model: String? = null,
    /** Exact prompt tokens reported by the backend (`usage.prompt_tokens` / `prompt_eval_count`), when available. */
    val promptTokens: Int? = null,
    /** Exact completion tokens reported by the backend (`usage.completion_tokens` / `eval_count`), when available. */
    val completionTokens: Int? = null,
)

interface InferenceAdapter {
    suspend fun stream(request: GenerationRequest, onDelta: suspend (String) -> Unit): GenerationResult
    suspend fun complete(request: GenerationRequest): GenerationResult
    suspend fun health(route: RouteEntity): HealthResult
}
