package com.chirasu.mimiai.network

import android.graphics.Bitmap
import com.chirasu.mimiai.data.RouteEntity
import com.chirasu.mimiai.util.DevicePlatform
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.PromptPrefix
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Cross-platform on-device inference adapter powered by Android AICore & Gemini Nano.
 * Automatically adapts to:
 * - Samsung Galaxy S25 Ultra (Snapdragon 8 Elite • Qualcomm Hexagon NPU)
 * - Google Pixel 11 Pro XL (Google Tensor TPU)
 * Runs 100% offline with zero cloud dependency.
 */
class OnboardAdapter : InferenceAdapter {

    @Volatile private var modelClient: GenerativeModel? = null

    @Synchronized
    private fun getModel(): GenerativeModel {
        return modelClient ?: Generation.getClient().also { modelClient = it }
    }

    override suspend fun stream(
        request: GenerationRequest,
        onDelta: suspend (String) -> Unit
    ): GenerationResult = withContext(Dispatchers.IO) {
        val model = getModel()
        val npu = DevicePlatform.npuShortName
        val device = DevicePlatform.deviceShortName
        var status = runCatching { model.checkStatus() }.getOrDefault(FeatureStatus.UNAVAILABLE)

        if (status == FeatureStatus.DOWNLOADABLE) {
            onDelta("✧ Initializing onboard Gemini Nano on $device ($npu) — downloading AICore weights...\n")
            runCatching {
                model.download().collect { dlStatus ->
                    when (dlStatus) {
                        is DownloadStatus.DownloadProgress -> {
                            onDelta("✧ Downloading Gemini Nano to $device ($npu)... (${dlStatus.totalBytesDownloaded / (1024 * 1024)} MB)\n")
                        }
                        is DownloadStatus.DownloadCompleted -> {
                            status = FeatureStatus.AVAILABLE
                        }
                        else -> Unit
                    }
                }
            }
            status = runCatching { model.checkStatus() }.getOrDefault(status)
        }

        if (status != FeatureStatus.AVAILABLE) {
            val errorMsg = when (status) {
                FeatureStatus.DOWNLOADABLE -> "Onboard Gemini Nano ($npu) is ready to download. Connect $device to Wi-Fi and ensure Android AICore is enabled."
                FeatureStatus.DOWNLOADING -> "Onboard Gemini Nano model is currently downloading via AICore on your $device ($npu)..."
                else -> "Onboard Gemini Nano (AICore • $npu) is currently unavailable on $device. Verify AICore is updated in Settings."
            }
            onDelta(errorMsg)
            return@withContext GenerationResult(text = errorMsg, model = "Gemini Nano ($npu • Unavailable)")
        }

        val promptBuilder = StringBuilder()
        request.messages.forEach { m ->
            val roleTag = if (m.role == "user") "User" else "Assistant"
            promptBuilder.append("$roleTag: ${m.content}\n\n")
        }
        promptBuilder.append("Assistant: ")

        // Keep prompt strictly within AICore's context window (larger budget on Pixel Tensor TPU)
        val maxPromptChars = if (DevicePlatform.isPixel) 10_000 else 6_000
        val rawPrompt = promptBuilder.toString().trim()
        var promptString = if (rawPrompt.length > maxPromptChars) {
            "…[earlier context trimmed for onboard NPU]\n" + rawPrompt.takeLast(maxPromptChars)
        } else {
            rawPrompt
        }
        val perPassCap = if (DevicePlatform.isPixel) 512 else 256
        val accumulated = StringBuilder()
        var loops = 0
        
        while (loops < 3) {
            val req = generateContentRequest(TextPart(promptString)) {
                if (request.systemPrompt.isNotBlank()) {
                    promptPrefix = PromptPrefix(request.systemPrompt.trim().take(if (DevicePlatform.isPixel) 3_000 else 1_800))
                }
                temperature = request.temperature.toFloat()
                maxOutputTokens = minOf(request.maxTokens, perPassCap)
            }
            
            var localDelta = StringBuilder()
            try {
                model.generateContentStream(req).collect { resp ->
                    val text = resp.candidates.firstOrNull()?.text.orEmpty()
                    if (text.isNotEmpty()) {
                        localDelta.append(text)
                        accumulated.append(text)
                        onDelta(ThinkSanitizer.clean(accumulated.toString()))
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Stop button: end immediately instead of reporting it as an inference error.
                throw e
            } catch (e: Exception) {
                accumulated.append("\n[Onboard inference error ($npu): ${e.message}]")
                onDelta(accumulated.toString())
                break
            }
            
            val output = localDelta.toString().trimEnd()
            val endsWithPunctuation = output.endsWith(".") || output.endsWith("!") || output.endsWith("?") || output.endsWith("\"") || output.endsWith("~") || output.endsWith("✧")
            
            if (output.isNotEmpty() && !endsWithPunctuation && localDelta.length > 300) {
                promptString += " " + output
                loops++
            } else {
                break
            }
        }

        GenerationResult(text = accumulated.toString(), model = DevicePlatform.onboardModelAttribution)
    }

    override suspend fun complete(request: GenerationRequest): GenerationResult = withContext(Dispatchers.IO) {
        val model = getModel()
        val status = runCatching { model.checkStatus() }.getOrDefault(FeatureStatus.UNAVAILABLE)
        if (status != FeatureStatus.AVAILABLE) {
            throw IllegalStateException("Onboard Gemini Nano unavailable on ${DevicePlatform.deviceShortName} (Status: $status)")
        }

        val promptBuilder = StringBuilder()
        request.messages.forEach { m ->
            val roleTag = if (m.role == "user") "User" else "Assistant"
            promptBuilder.append("$roleTag: ${m.content}\n\n")
        }
        promptBuilder.append("Assistant: ")

        val maxPromptChars = if (DevicePlatform.isPixel) 10_000 else 6_000
        val rawPrompt = promptBuilder.toString().trim()
        val boundedPrompt = if (rawPrompt.length > maxPromptChars) rawPrompt.takeLast(maxPromptChars) else rawPrompt
        val req = generateContentRequest(TextPart(boundedPrompt)) {
            if (request.systemPrompt.isNotBlank()) {
                promptPrefix = PromptPrefix(request.systemPrompt.trim().take(if (DevicePlatform.isPixel) 3_000 else 1_800))
            }
            temperature = request.temperature.toFloat()
            maxOutputTokens = minOf(request.maxTokens, if (DevicePlatform.isPixel) 512 else 256)
        }

        val resp = model.generateContent(req)
        val text = resp.candidates.firstOrNull()?.text.orEmpty()
        GenerationResult(text = text, model = DevicePlatform.onboardModelAttribution)
    }

    override suspend fun health(route: RouteEntity): HealthResult = withContext(Dispatchers.IO) {
        val npu = DevicePlatform.npuFullName
        val device = DevicePlatform.deviceShortName
        val status = runCatching {
            getModel().checkStatus()
        }.getOrNull()

        when (status) {
            FeatureStatus.AVAILABLE -> HealthResult(
                reachable = true,
                latencyMs = 1L,
                detail = "Gemini Nano ready on $device ($npu • AICore)",
                models = listOf("gemini-nano"),
                supportsThinking = false,
                contextTokens = if (DevicePlatform.isPixel) 4096 else 2048,
                supportsVision = true,
            )
            FeatureStatus.DOWNLOADING -> HealthResult(
                reachable = false,
                detail = "Gemini Nano model is downloading in background on $device ($npu)",
                models = listOf("gemini-nano"),
            )
            FeatureStatus.DOWNLOADABLE -> HealthResult(
                reachable = false,
                detail = "Gemini Nano not downloaded in Android AICore on $device ($npu) — Local GGUF engine active as offline fallback",
                models = listOf("gemini-nano"),
                supportsThinking = false,
                supportsVision = false,
            )
            else -> HealthResult(
                reachable = false,
                detail = "AICore / Gemini Nano not ready on $device ($npu)",
                models = emptyList(),
            )
        }
    }

    /**
     * Describes attached images using onboard NPU (Hexagon NPU on S25 Ultra / Tensor TPU on Pixel) 100% offline.
     */
    suspend fun describe(
        bitmaps: List<Bitmap>,
        prompt: String = VisionClient.DEFAULT_PROMPT,
    ): VisionClient.Description = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val model = getModel()
        val status = runCatching { model.checkStatus() }.getOrDefault(FeatureStatus.UNAVAILABLE)
        if (status != FeatureStatus.AVAILABLE) {
            error("Onboard Gemini Nano (${DevicePlatform.npuShortName}) is not available on ${DevicePlatform.deviceShortName} (status: $status)")
        }

        val shots = bitmaps.mapIndexed { index, bmp ->
            var text = ""
            var attempts = 0
            for ((idx, p) in VisionClient.PROMPT_LADDER.withIndex()) {
                attempts = idx + 1
                try {
                    val req = generateContentRequest(ImagePart(bmp), TextPart(p)) {
                        temperature = 0.2f
                        maxOutputTokens = 256
                    }
                    val resp = model.generateContent(req)
                    val candidateText = resp.candidates.firstOrNull()?.text.orEmpty().trim()
                    if (candidateText.isNotBlank()) {
                        text = ThinkSanitizer.clean(candidateText).trim()
                        break
                    }
                } catch (e: Exception) {
                    if (idx == VisionClient.PROMPT_LADDER.size - 1) {
                        throw e
                    }
                }
            }
            if (text.isBlank()) {
                error("Gemini Nano (${DevicePlatform.npuShortName}) returned empty description for image ${index + 1}")
            }
            VisionClient.Shot(text, attempts)
        }
        VisionClient.Description(shots, System.currentTimeMillis() - started)
    }

    /**
     * Ultra-fast zero-network triage summary using on-device Gemini Nano (especially crisp on
     * Pixel Tensor TPU). Returns `null` if AICore is unavailable so callers can gracefully skip.
     */
    suspend fun quickSummarize(title: String, rawText: String): String? = withContext(Dispatchers.IO) {
        val model = getModel()
        val status = runCatching { model.checkStatus() }.getOrDefault(FeatureStatus.UNAVAILABLE)
        if (status != FeatureStatus.AVAILABLE) return@withContext null
        val bounded = rawText.trim().take(if (DevicePlatform.isPixel) 8_000 else 4_500)
        runCatching {
            val req = generateContentRequest(TextPart("Summarize key issues, offline hosts, errors, and next action in 3 concise bullets for '$title':\n\n$bounded")) {
                temperature = 0.2f
                maxOutputTokens = 256
            }
            val resp = model.generateContent(req)
            resp.candidates.firstOrNull()?.text?.trim()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
