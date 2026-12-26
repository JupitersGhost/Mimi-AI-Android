package com.chirasu.mimiai.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.job
import kotlin.coroutines.coroutineContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class LlamaCppAdapter(private val client: OkHttpClient) : InferenceAdapter {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun base(route: com.chirasu.mimiai.data.RouteEntity): String {
        val (h, p) = TailnetGuard.normalizeHostAndPort(route.host, route.port)
        return "http://${TailnetGuard.formatUrlHost(h)}:$p"
    }

    private fun supportsQwenThinkDirective(req: GenerationRequest): Boolean {
        if (req.route.thinkingSupport == "off") return false
        if (req.route.thinkingSupport == "on") return true
        val m = req.model.ifBlank { req.route.model }.lowercase()
        if (m.contains("instruct") || m.contains("gemma") || m.contains("llama") || m.contains("phi")) return false
        return m.contains("qwen3") || m.contains("smollm3")
    }

    private fun body(req: GenerationRequest, stream: Boolean): JSONObject {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", req.systemPrompt))
        val injectThinkTag = supportsQwenThinkDirective(req)
        req.messages.forEachIndexed { index, m ->
            var content = m.content
            if (injectThinkTag && m.role == "user" && index == req.messages.lastIndex) {
                val directive = if (req.effort) "/think" else "/no_think"
                content = "$directive\n$content"
            }
            messages.put(JSONObject().put("role", m.role).put("content", content))
        }
        val payload = JSONObject()
            .put("messages", messages)
            .put("temperature", req.temperature)
            .put("top_p", req.topP)
            .put("max_tokens", req.maxTokens)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", req.effort))
            .put("stream", stream)
        if (stream) {
            payload.put("stream_options", JSONObject().put("include_usage", true))
        }
        // OpenAI /v1 compatible servers (vLLM, llama-swap, SGLang, TabbyAPI on :8080/v1) require
        // a non-empty `model` field, while standalone llama-server accepts or ignores it cleanly.
        val modelTag = req.model.ifBlank { req.route.model }.trim()
        if (modelTag.isNotBlank()) {
            payload.put("model", modelTag)
        }
        return payload
    }

    override suspend fun stream(request: GenerationRequest, onDelta: suspend (String) -> Unit): GenerationResult = withContext(Dispatchers.IO) {
        val httpReq = Request.Builder()
            .url("${base(request.route)}/v1/chat/completions")
            .post(body(request, true).toString().toRequestBody(jsonType))
            .build()
        val call = client.newCall(httpReq)
        call.cancelWithCoroutine()
        val response = call.execute()
        response.use { resp ->
            if (!resp.isSuccessful) error("llama.cpp HTTP ${resp.code}: ${resp.body?.string()?.take(300)}")
            val source = resp.body?.source() ?: error("llama.cpp returned no response body")
            val raw = StringBuilder()
            // Recent llama.cpp builds split Qwen reasoning out of `content` into its own
            // `reasoning_content` field rather than leaving it inline as <think>…</think>.
            var sawReasoning = false
            var finishReason = ""
            var servedModel = ""
            var promptTokens: Int? = null
            var completionTokens: Int? = null
            while (!source.exhausted()) {
                ensureStillActive()
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") break
                if (payload.isBlank()) continue
                val before = raw.length
                runCatchingCancellable {
                    val obj = JSONObject(payload)
                    obj.optStringOrEmpty("model").takeIf { it.isNotBlank() }?.let { servedModel = it }
                    obj.optJSONObject("usage")?.let { u ->
                        u.optInt("prompt_tokens", 0).takeIf { it > 0 }?.let { promptTokens = it }
                        u.optInt("completion_tokens", 0).takeIf { it > 0 }?.let { completionTokens = it }
                    }
                    obj.optJSONObject("timings")?.let { t ->
                        if (promptTokens == null) t.optInt("prompt_n", 0).takeIf { it > 0 }?.let { promptTokens = it }
                        if (completionTokens == null) t.optInt("predicted_n", 0).takeIf { it > 0 }?.let { completionTokens = it }
                    }
                    val choices = obj.optJSONArray("choices") ?: return@runCatchingCancellable
                    if (choices.length() == 0) return@runCatchingCancellable
                    val choice = choices.getJSONObject(0)
                    choice.optStringOrEmpty("finish_reason").takeIf { it.isNotBlank() }
                        ?.let { finishReason = it }
                    val delta = choice.optJSONObject("delta")
                    if (delta?.optStringOrEmpty("reasoning_content")?.isNotEmpty() == true) {
                        sawReasoning = true
                    }
                    val content = delta?.optStringOrEmpty("content").orEmpty()
                    if (content.isNotEmpty()) {
                        raw.append(content)
                    }
                }
                // Outside the try: a cancelled onDelta must propagate and end the loop.
                if (raw.length > before) onDelta(ThinkSanitizer.clean(raw.toString()))
            }
            val cleaned = ThinkSanitizer.clean(raw.toString())
            if (cleaned.isBlank()) {
                // Reasoning tokens are billed against the same max_tokens budget as the answer.
                // A thinking model can burn the whole allowance before emitting a single visible
                // token, which previously surfaced as a silent "…" bubble.
                val thoughtOnly = sawReasoning ||
                    (raw.contains("<think>", true) && !raw.contains("</think>", true))
                if (thoughtOnly) {
                    error(
                        "The model used its entire ${request.maxTokens}-token budget thinking and " +
                            "never reached an answer. Raise Max output tokens for this character, " +
                            "or switch Effort off."
                    )
                }
                if (finishReason == "length") {
                    error("Response hit the ${request.maxTokens}-token limit before producing any text.")
                }
            }
            GenerationResult(
                text = cleaned,
                model = servedModel.takeIf { it.isNotBlank() },
                promptTokens = promptTokens,
                completionTokens = completionTokens,
            )
        }
    }

    override suspend fun complete(request: GenerationRequest): GenerationResult = withContext(Dispatchers.IO) {
        val httpReq = Request.Builder()
            .url("${base(request.route)}/v1/chat/completions")
            .post(body(request, false).toString().toRequestBody(jsonType))
            .build()
        val call = client.newCall(httpReq)
        call.cancelWithCoroutine()
        call.execute().use { resp ->
            if (!resp.isSuccessful) error("llama.cpp HTTP ${resp.code}")
            val obj = JSONObject(resp.body?.string().orEmpty())
            val text = obj.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optStringOrEmpty("content")
            val usage = obj.optJSONObject("usage")
            val timings = obj.optJSONObject("timings")
            val pTok = usage?.optInt("prompt_tokens", 0)?.takeIf { it > 0 }
                ?: timings?.optInt("prompt_n", 0)?.takeIf { it > 0 }
            val cTok = usage?.optInt("completion_tokens", 0)?.takeIf { it > 0 }
                ?: timings?.optInt("predicted_n", 0)?.takeIf { it > 0 }
            GenerationResult(
                text = ThinkSanitizer.clean(text),
                model = obj.optStringOrEmpty("model").takeIf { it.isNotBlank() },
                promptTokens = pTok,
                completionTokens = cTok,
            )
        }
    }

    override suspend fun health(route: com.chirasu.mimiai.data.RouteEntity): HealthResult = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        // Cellular Tailscale / DERP relays + model loading need a wider connect/call window so
        // healthy remote GPUs (e.g. 1080 Ti) don't falsely flash red while reachable for chat.
        val healthClient = client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        val models = mutableListOf<String>()
        var reachable = false
        var httpResponded = false
        var detail = ""
        try {
            // 1 fast retry on timeout: cold Tailscale WireGuard/DERP wakeup over cellular often
            // drops the first SYN and succeeds immediately on the second attempt.
            for (attempt in 0..1) {
                val res = runCatching {
                    healthClient.newCall(Request.Builder().url("${base(route)}/health").get().build()).execute().use { resp ->
                        httpResponded = true
                        when {
                            resp.isSuccessful -> { reachable = true; detail = "Reachable" }
                            // llama.cpp answers 503 while loading a model and, on some builds, while
                            // every slot is busy generating. The server is up either way.
                            resp.code == 503 -> { reachable = true; detail = "Busy or loading model" }
                            else -> detail = "HTTP ${resp.code}"
                        }
                    }
                }
                if (res.isSuccess) break
                val err = res.exceptionOrNull()
                detail = err?.message ?: "Unreachable"
                val isTimeout = err is java.net.SocketTimeoutException || detail.contains("timeout", ignoreCase = true)
                if (attempt == 0 && isTimeout) {
                    kotlinx.coroutines.delay(350L)
                } else {
                    break
                }
            }

            // Query /v1/models when /health responded OR when a pure OpenAI /v1 endpoint (e.g.
            // 100.64.99.26:8080/v1 serving Qwen3.6-32B) doesn't expose /health at root.
            var modelsContextTokens: Int? = null
            var modelsTrainedContext: Int? = null
            if (httpResponded || !detail.contains("timeout", ignoreCase = true)) {
                runCatching {
                    healthClient.newCall(Request.Builder().url("${base(route)}/v1/models").get().build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            reachable = true
                            if (detail.isBlank() || detail.startsWith("HTTP") || detail == "Unreachable") detail = "Reachable (/v1)"
                            val rootObj = JSONObject(resp.body?.string().orEmpty())
                            val data = rootObj.optJSONArray("data")
                            val wantedModel = route.model.trim()
                            if (data != null) {
                                for (i in 0 until data.length()) {
                                    val entry = data.getJSONObject(i)
                                    val id = entry.optStringOrEmpty("id")
                                    if (id.isNotBlank()) models += id
                                    val isMatch = wantedModel.isBlank() ||
                                        id.equals(wantedModel, ignoreCase = true) ||
                                        id.contains(wantedModel, ignoreCase = true) ||
                                        i == 0
                                    if (isMatch) {
                                        val activeCtx = listOf(
                                            entry.optInt("n_ctx", 0),
                                            entry.optInt("context_length", 0),
                                            entry.optInt("max_model_len", 0),
                                            entry.optInt("max_context_length", 0),
                                            entry.optJSONObject("meta")?.optInt("n_ctx", 0) ?: 0,
                                        ).firstOrNull { it in 512..1_048_576 }
                                        if (activeCtx != null && (modelsContextTokens == null || id.equals(wantedModel, ignoreCase = true))) {
                                            modelsContextTokens = activeCtx
                                        }
                                        val trainedCtx = entry.optJSONObject("meta")
                                            ?.optInt("n_ctx_train", 0)
                                            ?.takeIf { it in 512..1_048_576 }
                                        if (trainedCtx != null && (modelsTrainedContext == null || id.equals(wantedModel, ignoreCase = true))) {
                                            modelsTrainedContext = trainedCtx
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // Thinking capability & live active context window:
            // Priority: /props (exact live llama.cpp n_ctx) -> /slots (live per-slot n_ctx) ->
            // /v1/models active context field (vLLM / llama-swap / TabbyAPI / LM Studio) ->
            // /v1/models trained context fallback.
            var supportsThinking: Boolean? = null
            var contextTokens: Int? = null
            if (reachable) {
                runCatching {
                    healthClient.newCall(Request.Builder().url("${base(route)}/props").get().build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val props = JSONObject(resp.body?.string().orEmpty())
                            val template = props.optStringOrEmpty("chat_template")
                            if (template.isNotBlank()) {
                                supportsThinking = template.contains("enable_thinking", true) ||
                                    template.contains("<think>", true)
                            }
                            contextTokens = props.optJSONObject("default_generation_settings")
                                ?.optInt("n_ctx", 0)?.takeIf { it > 0 }
                                ?: props.optInt("n_ctx", 0).takeIf { it > 0 }
                        }
                    }
                }
                if (contextTokens == null) {
                    runCatching {
                        healthClient.newCall(Request.Builder().url("${base(route)}/slots").get().build()).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val arr = JSONArray(resp.body?.string().orEmpty())
                                if (arr.length() > 0) {
                                    val slotCtx = arr.getJSONObject(0).optInt("n_ctx", 0)
                                    if (slotCtx in 512..1_048_576) {
                                        contextTokens = slotCtx
                                    }
                                }
                            }
                        }
                    }
                }
                if (contextTokens == null) {
                    contextTokens = modelsContextTokens ?: modelsTrainedContext?.coerceAtMost(131_072)
                }
            }
            val ms = (System.nanoTime() - start) / 1_000_000
            val served = models.firstOrNull()
            HealthResult(
                reachable,
                ms,
                if (reachable && served != null) "$detail • serving $served"
                else detail.ifBlank { "Health check failed" },
                models,
                supportsThinking,
                contextTokens,
            )
        } catch (e: Exception) {
            HealthResult(false, detail = e.message ?: "Unreachable")
        }
    }
}
