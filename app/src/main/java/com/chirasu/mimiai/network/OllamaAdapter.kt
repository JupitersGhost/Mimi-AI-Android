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

class OllamaAdapter(private val client: OkHttpClient) : InferenceAdapter {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private fun base(route: com.chirasu.mimiai.data.RouteEntity): String {
        val (h, p) = TailnetGuard.normalizeHostAndPort(route.host, route.port)
        return "http://${TailnetGuard.formatUrlHost(h)}:$p"
    }

    /**
     * Unlike llama.cpp, Ollama hard-fails on an unknown model name. Route configs go stale as
     * soon as a tag is repulled under a different name, so resolve against what the server
     * actually has: exact match, then prefix match (`qwen3` matches `qwen3:8b`), then any Qwen,
     * then whatever is loaded.
     */
    // resolveModel hits /api/tags before every request; cache briefly so a chat exchange
    // (message + summary) doesn't triple the round-trips on a slow Pi.
    private val modelCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    private fun resolveModel(route: com.chirasu.mimiai.data.RouteEntity, requested: String): String {
        val cacheKey = "${route.id}|$requested"
        modelCache[cacheKey]?.let { (cached, at) ->
            if (System.currentTimeMillis() - at < 60_000L) return cached
        }
        val available = runCatching {
            val resp = client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
                .newCall(Request.Builder().url("${base(route)}/api/tags").get().build()).execute()
            resp.use { r ->
                if (!r.isSuccessful) return@runCatching emptyList()
                val arr = JSONObject(r.body?.string().orEmpty()).optJSONArray("models")
                    ?: return@runCatching emptyList()
                (0 until arr.length()).mapNotNull {
                    arr.getJSONObject(it).optStringOrEmpty("name").takeIf { n -> n.isNotBlank() }
                }
            }
        }.getOrDefault(emptyList())

        val resolved = when {
            available.isEmpty() -> requested
            available.any { it.equals(requested, ignoreCase = true) } -> requested
            else -> {
                val prefix = requested.substringBefore(':')
                available.firstOrNull { it.startsWith("$prefix:", ignoreCase = true) }
                    ?: available.firstOrNull { it.contains("qwen", ignoreCase = true) }
                    ?: available.first()
            }
        }
        modelCache[cacheKey] = resolved to System.currentTimeMillis()
        return resolved
    }

    private fun supportsQwenThinkDirective(req: GenerationRequest, model: String): Boolean {
        if (req.route.thinkingSupport == "off") return false
        if (req.route.thinkingSupport == "on") return true
        val m = model.ifBlank { req.route.model }.lowercase()
        if (m.contains("instruct") || m.contains("gemma") || m.contains("llama") || m.contains("phi")) return false
        return m.contains("qwen3") || m.contains("smollm3")
    }

    private fun body(req: GenerationRequest, stream: Boolean, model: String): JSONObject {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", req.systemPrompt))
        val injectThinkTag = supportsQwenThinkDirective(req, model)
        req.messages.forEachIndexed { index, m ->
            var content = m.content
            if (injectThinkTag && m.role == "user" && index == req.messages.lastIndex) {
                content = "${if (req.effort) "/think" else "/no_think"}\n$content"
            }
            messages.put(JSONObject().put("role", m.role).put("content", content))
        }
        return JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("think", req.effort)
            .put("stream", stream)
            .put("options", JSONObject()
                .put("temperature", req.temperature)
                .put("top_p", req.topP)
                .put("num_predict", req.maxTokens)
                // Ollama defaults to a small window regardless of what the model supports;
                // send the same one the prompt was budgeted against so the two agree.
                .put("num_ctx", req.contextWindow)
            )
    }

    private fun buildCall(route: com.chirasu.mimiai.data.RouteEntity, json: JSONObject): okhttp3.Call =
        client.newCall(
            Request.Builder()
                .url("${base(route)}/api/chat")
                .post(json.toString().toRequestBody(jsonType))
                .build()
        )

    override suspend fun stream(request: GenerationRequest, onDelta: suspend (String) -> Unit): GenerationResult = withContext(Dispatchers.IO) {
        val model = resolveModel(request.route, request.model)
        var activeCall = buildCall(request.route, body(request, true, model))
        // The lambda reads the var at cancel time, so a retried call is aborted too.
        @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
        coroutineContext.job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) activeCall.cancel()
        }
        var resp = activeCall.execute()
        if (!resp.isSuccessful) {
            val errBody = resp.body?.string().orEmpty()
            resp.close()
            // Non-thinking variants (e.g. qwen3:*-instruct) reject the `think` parameter with a
            // 400. Retry once without it rather than failing the whole reply.
            if (resp.code == 400 && errBody.contains("think", ignoreCase = true)) {
                val fallback = body(request, true, model).apply { remove("think") }
                activeCall = buildCall(request.route, fallback)
                resp = activeCall.execute()
            }
            if (!resp.isSuccessful) error("Ollama HTTP ${resp.code}: ${errBody.take(300)}")
        }
        resp.use { r ->
            val source = r.body?.source() ?: error("Ollama returned no response body")
            val raw = StringBuilder()
            // Ollama streams reasoning in `message.thinking`, separate from `message.content`.
            var sawReasoning = false
            var promptTokens: Int? = null
            var completionTokens: Int? = null
            while (!source.exhausted()) {
                ensureStillActive()
                val line = source.readUtf8Line() ?: break
                if (line.isBlank()) continue
                val before = raw.length
                runCatchingCancellable {
                    val obj = JSONObject(line)
                    obj.optInt("prompt_eval_count", 0).takeIf { it > 0 }?.let { promptTokens = it }
                    obj.optInt("eval_count", 0).takeIf { it > 0 }?.let { completionTokens = it }
                    val message = obj.optJSONObject("message")
                    if (message?.optStringOrEmpty("thinking")?.isNotEmpty() == true) {
                        sawReasoning = true
                    }
                    val content = message?.optStringOrEmpty("content").orEmpty()
                    if (content.isNotEmpty()) {
                        raw.append(content)
                    }
                }
                // Outside the try: a cancelled onDelta must propagate and end the loop.
                if (raw.length > before) onDelta(ThinkSanitizer.clean(raw.toString()))
            }
            val cleaned = ThinkSanitizer.clean(raw.toString())
            if (cleaned.isBlank()) {
                val thoughtOnly = sawReasoning ||
                    (raw.contains("<think>", true) && !raw.contains("</think>", true))
                if (thoughtOnly) {
                    error(
                        "The model used its entire ${request.maxTokens}-token budget thinking and " +
                            "never reached an answer. Raise Max output tokens for this character, " +
                            "or switch Effort off."
                    )
                }
            }
            GenerationResult(
                text = cleaned,
                model = model,
                promptTokens = promptTokens,
                completionTokens = completionTokens,
            )
        }
    }

    override suspend fun complete(request: GenerationRequest): GenerationResult = withContext(Dispatchers.IO) {
        val model = resolveModel(request.route, request.model)
        var resp = buildCall(request.route, body(request, false, model)).execute()
        if (!resp.isSuccessful) {
            val errBody = resp.body?.string().orEmpty()
            resp.close()
            if (resp.code == 400 && errBody.contains("think", ignoreCase = true)) {
                resp = buildCall(request.route, body(request, false, model).apply { remove("think") }).execute()
            }
            if (!resp.isSuccessful) error("Ollama HTTP ${resp.code}: ${errBody.take(300)}")
        }
        resp.use { r ->
            val obj = JSONObject(r.body?.string().orEmpty())
            GenerationResult(
                text = ThinkSanitizer.clean(obj.optJSONObject("message")?.optStringOrEmpty("content").orEmpty()),
                model = model,
                promptTokens = obj.optInt("prompt_eval_count", 0).takeIf { it > 0 },
                completionTokens = obj.optInt("eval_count", 0).takeIf { it > 0 },
            )
        }
    }

    override suspend fun health(route: com.chirasu.mimiai.data.RouteEntity): HealthResult = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        val healthClient = client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        try {
            val models = mutableListOf<String>()
            var lastErr: Throwable? = null
            var tagsOk = false
            for (attempt in 0..1) {
                val res = runCatching {
                    healthClient.newCall(Request.Builder().url("${base(route)}/api/tags").get().build()).execute().use { resp ->
                        val ms = (System.nanoTime() - start) / 1_000_000
                        if (!resp.isSuccessful) return@withContext HealthResult(false, ms, "Ollama HTTP ${resp.code}")
                        val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("models")
                        if (arr != null) for (i in 0 until arr.length()) {
                            arr.getJSONObject(i).optStringOrEmpty("name")
                                .takeIf { it.isNotBlank() }?.let { models += it }
                        }
                        tagsOk = true
                    }
                }
                if (res.isSuccess && tagsOk) break
                lastErr = res.exceptionOrNull()
                val isTimeout = lastErr is java.net.SocketTimeoutException ||
                    lastErr?.message?.contains("timeout", ignoreCase = true) == true
                if (attempt == 0 && isTimeout) {
                    kotlinx.coroutines.delay(350L)
                } else {
                    break
                }
            }
            if (!tagsOk) {
                return@withContext HealthResult(false, detail = lastErr?.message ?: "Unreachable")
            }
            // Ollama reports per-model capabilities via /api/show; "thinking" appears for hybrid
            // models and is absent for -instruct variants.
            var supportsThinking: Boolean? = null
            var supportsVision: Boolean? = null
            var contextTokens: Int? = null
            val probe = models.firstOrNull { it.equals(route.model, true) }
                ?: models.firstOrNull { it.startsWith(route.model.substringBefore(':') + ":", true) }
                ?: models.firstOrNull { it.contains("qwen", true) }
                ?: models.firstOrNull()
            if (probe != null) {
                runCatching {
                    val showBody = JSONObject().put("model", probe).toString().toRequestBody(jsonType)
                    healthClient.newCall(Request.Builder().url("${base(route)}/api/show").post(showBody).build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val show = JSONObject(resp.body?.string().orEmpty())
                            val caps = show.optJSONArray("capabilities")
                            if (caps != null) {
                                var found = false
                                var sees = false
                                for (i in 0 until caps.length()) {
                                    val cap = caps.optString(i)
                                    if (cap.equals("thinking", true)) found = true
                                    // "vision" is how a VLM announces itself, which is what lets
                                    // Settings tell you the node can actually do the job.
                                    if (cap.equals("vision", true)) sees = true
                                }
                                supportsThinking = found
                                supportsVision = sees
                            }
                            // Check if the Modelfile explicitly configured num_ctx first.
                            val paramText = show.optStringOrEmpty("parameters")
                            val explicitNumCtx = Regex("""(?im)\bnum_ctx\s+(\d+)""")
                                .find(paramText)
                                ?.groupValues
                                ?.getOrNull(1)
                                ?.toIntOrNull()
                                ?.takeIf { it in 512..1_048_576 }
                            if (explicitNumCtx != null) {
                                contextTokens = explicitNumCtx
                            } else {
                                // Parity with llama.cpp's /props n_ctx: model_info carries the trained
                                // window under an arch-prefixed key ("qwen3.context_length").
                                show.optJSONObject("model_info")?.let { info ->
                                    info.keys().asSequence()
                                        .firstOrNull { it.endsWith(".context_length") }
                                        ?.let { key ->
                                            info.optInt(key, 0).takeIf { it > 0 }?.let { trained ->
                                                // Ollama allocates whatever num_ctx we ask for, so cap
                                                // the ask — a Pi shouldn't try to hold a 40k window.
                                                contextTokens = minOf(trained, OLLAMA_MAX_WINDOW)
                                            }
                                        }
                                }
                            }
                        }
                    }
                }
            }
            val ms = (System.nanoTime() - start) / 1_000_000
            val served = probe
            HealthResult(
                true,
                ms,
                if (served != null) "Ollama reachable • serving $served" else "Ollama reachable",
                models,
                supportsThinking,
                contextTokens,
                supportsVision,
            )
        } catch (e: Exception) {
            HealthResult(false, detail = e.message ?: "Unreachable")
        }
    }

    private companion object {
        /** Ceiling on the window requested from Ollama; guards small hosts like the Pi. */
        const val OLLAMA_MAX_WINDOW = 8192
    }
}
