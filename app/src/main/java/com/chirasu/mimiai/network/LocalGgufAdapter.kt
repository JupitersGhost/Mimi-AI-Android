package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.RouteEntity
import com.chirasu.mimiai.util.DevicePlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Inference adapter for on-device downloaded `.gguf` models running outside the NPU
 * via the embedded `arm64-v8a` `llama.cpp` engine (`libllama_server.so`) on
 * Samsung Galaxy S25 Ultra (Snapdragon 8 Elite Oryon) and Google Pixel 11 Pro XL (Tensor).
 */
class LocalGgufAdapter(
    private val manager: LocalGgufManager,
    private val llamaAdapter: LlamaCppAdapter,
) : InferenceAdapter {

    override suspend fun stream(
        request: GenerationRequest,
        onDelta: suspend (String) -> Unit,
    ): GenerationResult = withContext(Dispatchers.IO) {
        val preferred = request.model.ifBlank { request.route.model }
        val modelFile = manager.resolveModelFile(preferred)
        if (modelFile == null) {
            val msg = "No local .gguf model found on ${DevicePlatform.deviceShortName}. Open Settings → Local GGUF Models to download Qwen3-4B-Instruct-2507 with one tap."
            onDelta(msg)
            return@withContext GenerationResult(text = msg, model = "Local GGUF (No Model)")
        }

        val ctxSize = manager.resolveEffectiveContextWindow(
            requestedCtx = request.contextWindow ?: request.route.contextWindow,
            modelFile = modelFile,
        )
        manager.beginRequest()
        try {
            val ready = manager.ensureServerRunning(modelFile, ctxSize) { statusMsg ->
                onDelta(statusMsg)
            }
            if (!ready) {
                val err = manager.engineStatus.value.detail
                onDelta(err)
                return@withContext GenerationResult(text = err, model = modelFile.name)
            }

            val loopbackRoute = request.route.copy(
                host = "127.0.0.1",
                port = LocalGgufManager.LOCAL_PORT,
                backendType = "LLAMA_CPP",
                model = modelFile.name,
            )
            val loopbackReq = request.copy(
                route = loopbackRoute,
                model = modelFile.name,
            )
            val res = llamaAdapter.stream(loopbackReq, onDelta)
            GenerationResult(
                text = res.text,
                model = "${modelFile.nameWithoutExtension} (${DevicePlatform.deviceShortName})",
                promptTokens = res.promptTokens,
                completionTokens = res.completionTokens,
            )
        } finally {
            manager.endRequest()
        }
    }

    override suspend fun complete(request: GenerationRequest): GenerationResult = withContext(Dispatchers.IO) {
        val preferred = request.model.ifBlank { request.route.model }
        val modelFile = manager.resolveModelFile(preferred)
            ?: return@withContext GenerationResult(
                text = "No local .gguf model installed on ${DevicePlatform.deviceShortName}.",
                model = "Local GGUF",
            )

        val ctxSize = manager.resolveEffectiveContextWindow(
            requestedCtx = request.contextWindow ?: request.route.contextWindow,
            modelFile = modelFile,
        )
        manager.beginRequest()
        try {
            val ready = manager.ensureServerRunning(modelFile, ctxSize)
            if (!ready) {
                return@withContext GenerationResult(
                    text = manager.engineStatus.value.detail,
                    model = modelFile.name,
                )
            }

            val loopbackRoute = request.route.copy(
                host = "127.0.0.1",
                port = LocalGgufManager.LOCAL_PORT,
                backendType = "LLAMA_CPP",
                model = modelFile.name,
            )
            val loopbackReq = request.copy(
                route = loopbackRoute,
                model = modelFile.name,
            )
            val res = llamaAdapter.complete(loopbackReq)
            GenerationResult(
                text = res.text,
                model = "${modelFile.nameWithoutExtension} (${DevicePlatform.deviceShortName})",
                promptTokens = res.promptTokens,
                completionTokens = res.completionTokens,
            )
        } finally {
            manager.endRequest()
        }
    }

    override suspend fun health(route: RouteEntity): HealthResult = withContext(Dispatchers.IO) {
        val installed = manager.refreshInstalledModels()
        val chosen = manager.resolveModelFile(route.model)
        if (chosen == null) {
            return@withContext HealthResult(
                reachable = false,
                detail = "No .gguf weights downloaded yet on ${DevicePlatform.deviceShortName} — open Settings to download Qwen3-4B-Instruct-2507",
                models = emptyList(),
            )
        }

        val engine = manager.engineStatus.value
        val lowerName = chosen.name.lowercase()
        val isInstructNoThink = lowerName.contains("instruct") ||
            lowerName.contains("gemma") ||
            lowerName.contains("phi-4") ||
            lowerName.contains("llama-3")
        val sizeMb = chosen.length() / (1024 * 1024)
        val effectiveCtx = manager.resolveEffectiveContextWindow(route.contextWindow, chosen)
        val memBadge = manager.memoryTelemetrySummary(route.contextWindow, chosen)
        val stateLabel = if (engine.state == LocalGgufManager.EngineState.RUNNING && engine.activeModel == chosen.name) {
            "Loaded in RAM • Active on 127.0.0.1:${LocalGgufManager.LOCAL_PORT} • $memBadge"
        } else {
            "Installed on ${DevicePlatform.deviceShortName} ($sizeMb MB) • $memBadge"
        }

        HealthResult(
            reachable = true,
            latencyMs = 2L,
            detail = "${DevicePlatform.localGgufArchLabel} • $stateLabel",
            models = installed.map { it.name },
            supportsThinking = !isInstructNoThink,
            contextTokens = effectiveCtx,
        )
    }
}
