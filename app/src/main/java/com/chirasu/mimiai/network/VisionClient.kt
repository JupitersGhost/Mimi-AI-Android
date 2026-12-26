package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.RouteEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Asks a vision-capable Ollama host what an image contains.
 *
 * Deliberately separate from [OllamaAdapter]. That one prepends /think markers, sends a num_ctx
 * budgeted for a character prompt, and streams; a describe call wants none of it. It also needs a
 * far longer deadline than a chat reply — a small VLM on a CPU-only host is minutes, not seconds,
 * and the shared client's 150s read timeout would give up before the server did.
 */
class VisionClient(client: OkHttpClient) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient = client.newBuilder()
        .callTimeout(VISION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(VISION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** One model installed on the node, and whether it can be used as a describer. */
    data class VisionModel(
        val name: String,
        val supportsVision: Boolean,
        /** e.g. "1B", "2.2B" — from /api/show details, absent when the node doesn't say. */
        val parameterSize: String?,
        val sizeBytes: Long,
    )

    /**
     * Lists what the node has installed, and which of those can actually see.
     *
     * /api/tags gives the names and nothing else; only /api/show reports the "vision"
     * capability, so this costs one extra round-trip per installed model. Worth paying: without
     * it the picker would cheerfully offer an embedding model as an image describer, and the
     * failure would only surface later as an empty description in a chat.
     */
    private fun base(route: RouteEntity): String {
        val (h, p) = TailnetGuard.normalizeHostAndPort(route.host, route.port)
        return "http://${TailnetGuard.formatUrlHost(h)}:$p"
    }

    suspend fun catalog(route: RouteEntity): List<VisionModel> = withContext(Dispatchers.IO) {
        val base = base(route)
        val probe = http.newBuilder()
            .callTimeout(CATALOG_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(CATALOG_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        val installed = probe.newCall(
            Request.Builder().url("$base/api/tags").get().build()
        ).execute().use { resp ->
            if (!resp.isSuccessful) error("Ollama HTTP ${resp.code} listing models")
            val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("models")
                ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optStringOrEmpty("name")
                if (name.isBlank()) null else name to o.optLong("size", 0L)
            }
        }

        // Probed concurrently: sequential /api/show calls made opening the picker feel broken
        // on a node with a handful of models.
        coroutineScope {
            installed.map { (name, bytes) ->
                async {
                    runCatching {
                        val body = JSONObject().put("model", name).toString().toRequestBody(jsonType)
                        probe.newCall(
                            Request.Builder().url("$base/api/show").post(body).build()
                        ).execute().use { resp ->
                            if (!resp.isSuccessful) return@use VisionModel(name, false, null, bytes)
                            val show = JSONObject(resp.body?.string().orEmpty())
                            var sees = false
                            show.optJSONArray("capabilities")?.let { caps ->
                                for (i in 0 until caps.length()) {
                                    if (caps.optString(i).equals("vision", true)) sees = true
                                }
                            }
                            VisionModel(
                                name = name,
                                supportsVision = sees,
                                parameterSize = show.optJSONObject("details")
                                    ?.optStringOrEmpty("parameter_size")?.takeIf { it.isNotBlank() },
                                sizeBytes = bytes,
                            )
                        }
                    }.getOrDefault(VisionModel(name, false, null, bytes))
                }
            }.awaitAll()
        }.sortedWith(compareByDescending<VisionModel> { it.supportsVision }.thenBy { it.name })
    }

    /** One image's description. */
    data class Shot(
        val text: String,
        /** 1 when the detailed prompt worked; higher means the ladder had to fall back. */
        val attempts: Int,
    )

    /** What a describe call produced, plus enough to tell why it was slow or thin. */
    data class Description(
        val shots: List<Shot>,
        val elapsedMs: Long,
    ) {
        val attempts: Int get() = shots.maxOfOrNull { it.attempts } ?: 1
    }

    private class Attempt(val text: String, val diagnostic: String)

    /**
     * Walks [PROMPT_LADDER] until something comes back.
     *
     * A capable VLM answers the detailed prompt and stops after one call. A 1.8B model will
     * sometimes return a completely empty response to a long multi-clause instruction — memes and
     * other text-heavy images are the usual trigger — and yet answer "Describe this image."
     * perfectly well. One wasted call is a much better outcome than telling the user their
     * character couldn't see a picture she could actually have described.
     */
    suspend fun describe(
        route: RouteEntity,
        model: String,
        imagesBase64: List<String>,
    ): Description = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        // One request per image rather than several images in a single message. Ollama accepts
        // an images array, but the small models this is built around reliably describe only the
        // first — silently ignoring the rest is a worse failure than being a bit slower.
        val shots = imagesBase64.mapIndexed { index, b64 ->
            try {
                describeOne(route, model, b64)
            } catch (e: Exception) {
                if (imagesBase64.size == 1) throw e
                error("image ${index + 1} of ${imagesBase64.size}: ${e.message}")
            }
        }
        Description(shots, System.currentTimeMillis() - started)
    }

    private fun describeOne(route: RouteEntity, model: String, imageBase64: String): Shot {
        val notes = mutableListOf<String>()
        for ((index, prompt) in PROMPT_LADDER.withIndex()) {
            val attempt = attempt(route, model, imageBase64, prompt)
            if (attempt.text.isNotBlank()) return Shot(attempt.text, index + 1)
            notes += "try ${index + 1} empty (${attempt.diagnostic})"
        }
        error("$model returned nothing usable after ${PROMPT_LADDER.size} prompts - ${notes.joinToString("; ")}")
    }

    private fun attempt(
        route: RouteEntity,
        model: String,
        imageBase64: String,
        prompt: String,
    ): Attempt {
        val body = JSONObject()
            .put("model", model)
            .put("stream", false)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", prompt)
                        .put("images", JSONArray().put(imageBase64))
                )
            )
            // Low temperature on purpose: this output is fed to another model as fact, so
            // invention here becomes the character confidently describing something that
            // isn't there.
            .put(
                "options",
                JSONObject()
                    .put("temperature", 0.2)
                    .put("num_predict", MAX_DESCRIPTION_TOKENS)
            )

        val request = Request.Builder()
            .url("${base(route)}/api/chat")
            .post(body.toString().toRequestBody(jsonType))
            .build()

        return http.newCall(request).execute().use { resp ->
            val payload = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Vision HTTP ${resp.code}: ${payload.take(240)}")
            val obj = JSONObject(payload)
            val text = obj.optJSONObject("message")?.optStringOrEmpty("content").orEmpty()
            // Kept even on success paths: when a model returns nothing, done_reason and
            // eval_count are the only evidence of whether it stopped early or never started.
            val diagnostic = "done_reason=" + obj.optString("done_reason").ifBlank { "?" } +
                " eval_count=" + obj.optInt("eval_count", -1)
            Attempt(ThinkSanitizer.clean(text).trim(), diagnostic)
        }
    }

    companion object {
        /** A 1.8B VLM on an i3 with no GPU can genuinely take minutes on an unlucky image. */
        const val VISION_TIMEOUT_SECONDS = 600L
        const val WRITE_TIMEOUT_SECONDS = 120L

        /** Listing models is metadata only — it must not inherit the describe deadline. */
        const val CATALOG_TIMEOUT_SECONDS = 15L

        /** Descriptions land in a 4096-token window; keep them short by construction. */
        const val MAX_DESCRIPTION_TOKENS = 220

        const val DEFAULT_PROMPT =
            "Describe this image in 2-4 plain sentences. Cover the main subject, the setting, " +
                "and anything notable or unusual. If there is legible text, quote it exactly. " +
                "Describe only what you can actually see - do not guess, and do not invent " +
                "details that are not visible."

        /**
         * Tried in order until one returns text. Detailed first so a capable model still gives
         * its best answer in a single call; the shorter forms are the phrasing the small
         * edge-class VLMs were actually trained on.
         */
        val PROMPT_LADDER = listOf(
            DEFAULT_PROMPT,
            "Describe this image in detail, including any text you can read.",
            "Describe this image.",
        )
    }
}
