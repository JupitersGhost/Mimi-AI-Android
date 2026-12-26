package com.chirasu.mimiai.network

import android.content.ComponentCallbacks2
import android.content.Context
import android.net.Uri
import android.os.Environment
import com.chirasu.mimiai.util.DevicePlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Manages downloadable on-device `.gguf` models and the embedded Android `arm64-v8a`
 * `llama.cpp` server (`libllama_server.so`) across Samsung Galaxy S25 Ultra (Snapdragon 8 Elite)
 * and Google Pixel 11 Pro XL (Google Tensor).
 */
class LocalGgufManager(
    private val context: Context,
    private val http: OkHttpClient,
) {
    data class CatalogModel(
        val id: String,
        val fileName: String,
        val title: String,
        val badge: String,
        val description: String,
        val approxSizeGb: String,
        val downloadUrl: String,
        val recommendedContext: Int = 4096,
    )

    data class DownloadProgress(
        val fileName: String,
        val bytesRead: Long,
        val totalBytes: Long,
        val statusText: String,
        val isDownloading: Boolean,
        val error: String? = null,
    ) {
        val fraction: Float
            get() = if (totalBytes > 0L) (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }

    enum class EngineState {
        STOPPED,
        STARTING,
        RUNNING,
        ERROR,
    }

    data class EngineStatus(
        val state: EngineState = EngineState.STOPPED,
        val activeModel: String? = null,
        val port: Int = LOCAL_PORT,
        val contextSize: Int = DevicePlatform.defaultLocalContextTokens,
        val detail: String = "Idle — starts automatically on message",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serverMutex = Mutex()
    private var serverProcess: Process? = null
    private var activeModelPath: String? = null
    private var activeContextSize: Int = DevicePlatform.defaultLocalContextTokens
    private var downloadJob: Job? = null
    private var idleJob: Job? = null
    private val activeRequests = java.util.concurrent.atomic.AtomicInteger(0)
    private val pendingStopAfterRequest = java.util.concurrent.atomic.AtomicBoolean(false)
    private val IDLE_TIMEOUT_MS = 5 * 60 * 1000L // 5 minutes auto-idle RAM cleanup

    /**
     * Computes the optimal context window (in tokens) for [modelFile] given [requestedCtx]
     * (null = Auto RAM-Aware) by inspecting Android's live [ActivityManager.MemoryInfo].
     *
     * Respects Android host OS overhead while leveraging UFS 4.0 `mmap` weight streaming
     * on both 12 GB (Galaxy S25 Ultra) and 16 GB (Pixel 11 Pro XL) devices.
     */
    fun resolveEffectiveContextWindow(requestedCtx: Int?, modelFile: File? = null): Int {
        val mem = DevicePlatform.inspectHostMemory(context)
        val modelSizeMb = (modelFile?.length() ?: (2500L * 1024L * 1024L)) / (1024L * 1024L)
        val isLargeModel = modelSizeMb >= 3800L // 7B-9B or E4B class weights

        if (requestedCtx != null && requestedCtx > 0) {
            val clamped = requestedCtx.coerceIn(2048, 32768)
            // Protect Android host OS if memory is under severe pressure
            return when {
                mem.lowMemory || mem.availHostMb < mem.osThresholdMb + 450L -> minOf(clamped, 4096)
                mem.availHostMb < 1900L && isLargeModel -> minOf(clamped, 4096)
                mem.availHostMb < 2200L -> minOf(clamped, 8192)
                else -> clamped
            }
        }

        // Auto (RAM-Aware) sizing:
        return if (mem.totalPhysicalGb >= 16) {
            // 16 GB LPDDR5X (Pixel 11 Pro XL)
            when {
                mem.lowMemory || mem.availHostMb < 1800L -> 4096
                isLargeModel && mem.availHostMb >= 3600L -> 12288
                isLargeModel -> 8192
                mem.availHostMb >= 3000L -> 16384
                mem.availHostMb >= 2200L -> 12288
                else -> 8192
            }
        } else {
            // 12 GB LPDDR5X (Galaxy S25 Ultra)
            when {
                mem.lowMemory || mem.availHostMb < 1800L -> 4096
                isLargeModel && mem.availHostMb >= 2600L -> 8192
                isLargeModel -> 4096
                mem.availHostMb >= 3600L -> 12288
                mem.availHostMb >= 2100L -> 8192
                else -> 4096
            }
        }
    }

    /** Human-readable summary of physical RAM, Android host usage, and UFS-backed context window. */
    fun memoryTelemetrySummary(requestedCtx: Int?, modelFile: File? = null): String {
        val mem = DevicePlatform.inspectHostMemory(context)
        val effective = resolveEffectiveContextWindow(requestedCtx, modelFile)
        val availGb = "%.1f".format(mem.availHostMb / 1024.0)
        val hostUsedGb = "%.1f".format((mem.kernelVisibleMb - mem.availHostMb).coerceAtLeast(1024L) / 1024.0)
        val modeTag = if (requestedCtx == null) "Auto" else "Manual"
        return "${mem.totalPhysicalGb}GB RAM (${hostUsedGb}GB Android host • ${availGb}GB free) + UFS 4.0 mmap → ${effective / 1024}K ctx ($modeTag)"
    }

    /** Fast UFS 4.0 directory for persistent KV slot prefix caching across turns, with automatic size pruning. */
    private fun ufsSlotCacheDir(): File {
        val dir = context.getExternalFilesDir("ufs_kv_slots")
            ?: File(context.filesDir, "ufs_kv_slots")
        if (!dir.exists()) dir.mkdirs()
        runCatching {
            val files = dir.listFiles()?.sortedBy { it.lastModified() }.orEmpty()
            var total = files.sumOf { it.length() }
            val maxBytes = 1536L * 1024L * 1024L // Cap UFS KV slot cache at 1.5 GB
            for (f in files) {
                if (total <= maxBytes) break
                val len = f.length()
                if (f.delete()) total -= len
            }
        }
        return dir
    }

    /** Marks an active local generation so the idle timer can never kill llama-server mid-stream. */
    fun beginRequest() {
        activeRequests.incrementAndGet()
        idleJob?.cancel()
        idleJob = null
    }

    /** Marks a local generation finished and restarts the idle RAM-reclaim timer once idle. */
    fun endRequest() {
        val remaining = activeRequests.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            if (pendingStopAfterRequest.compareAndSet(true, false)) {
                scope.launch {
                    serverMutex.withLock {
                        if (activeRequests.get() == 0 && isProcessAlive()) {
                            stopServerLocked()
                        }
                    }
                }
            } else {
                notifyActivity()
            }
        }
    }

    /**
     * Memory-trim handler wired from [com.chirasu.mimiai.MimiAiApp.onTrimMemory].
     * Avoids killing `llama-server` mid-generation on non-critical trim signals: defers cleanup
     * until [endRequest] finishes so active replies don't abruptly abort when switching apps.
     */
    fun handleMemoryTrim(level: Int) {
        if (!isProcessAlive()) return
        if (activeRequests.get() > 0 && level < ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            pendingStopAfterRequest.set(true)
            return
        }
        scope.launch {
            serverMutex.withLock {
                if (activeRequests.get() == 0 || level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
                    pendingStopAfterRequest.set(false)
                    stopServerLocked()
                } else {
                    pendingStopAfterRequest.set(true)
                }
            }
        }
    }

    fun notifyActivity() {
        idleJob?.cancel()
        if (activeRequests.get() > 0) return
        idleJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            serverMutex.withLock {
                if (activeRequests.get() == 0 && isProcessAlive()) {
                    stopServerLocked()
                }
            }
        }
    }

    private val _installedModels = MutableStateFlow<List<File>>(emptyList())
    val installedModels: StateFlow<List<File>> = _installedModels.asStateFlow()

    private val _downloadProgress = MutableStateFlow<DownloadProgress?>(null)
    val downloadProgress: StateFlow<DownloadProgress?> = _downloadProgress.asStateFlow()

    private val _engineStatus = MutableStateFlow(EngineStatus())
    val engineStatus: StateFlow<EngineStatus> = _engineStatus.asStateFlow()

    init {
        refreshInstalledModels()
    }

    /** Primary directory for downloaded/pushed GGUF models (survives updates, no extra permissions needed). */
    fun primaryModelsDir(): File {
        val ext = context.getExternalFilesDir("models")
        if (ext != null && (ext.exists() || ext.mkdirs())) {
            return ext
        }
        return File(context.filesDir, "models").apply { mkdirs() }
    }

    /** All directories scanned for `.gguf` files on the phone. */
    fun candidateDirectories(): List<File> = buildList {
        context.getExternalFilesDir("models")?.let { add(it) }
        add(File(context.filesDir, "models"))
        runCatching {
            val pubDl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            add(File(pubDl, "MimiAI-Models"))
            add(pubDl)
        }
    }.distinctBy { it.absolutePath }

    fun refreshInstalledModels(): List<File> {
        val found = candidateDirectories()
            .flatMap { dir ->
                dir.listFiles { f ->
                    f.isFile && f.name.endsWith(".gguf", ignoreCase = true) && !f.name.endsWith(".part") && f.length() > 10_000_000L
                }?.toList().orEmpty()
            }
            .distinctBy { it.name }
            .sortedByDescending {
                // Put the default Qwen3-4B-Instruct-2507 first if present
                if (it.name.equals(DEFAULT_GGUF_FILENAME, ignoreCase = true)) Long.MAX_VALUE else it.lastModified()
            }
        _installedModels.value = found
        return found
    }

    fun resolveModelFile(preferredName: String?): File? {
        val models = refreshInstalledModels()
        if (models.isEmpty()) return null
        if (!preferredName.isNullOrBlank()) {
            models.firstOrNull { it.name.equals(preferredName.trim(), ignoreCase = true) }?.let { return it }
            models.firstOrNull { it.name.contains(preferredName.trim(), ignoreCase = true) }?.let { return it }
        }
        return models.firstOrNull { it.name.equals(DEFAULT_GGUF_FILENAME, ignoreCase = true) }
            ?: models.first()
    }

    fun deleteModel(fileName: String) {
        scope.launch {
            val target = _installedModels.value.firstOrNull { it.name == fileName }
            if (target != null) {
                if (activeModelPath == target.absolutePath) {
                    stopServer()
                }
                runCatching { target.delete() }
                refreshInstalledModels()
            }
        }
    }

    fun importFromUri(uri: Uri, onComplete: (Result<File>) -> Unit) {
        scope.launch {
            val res = runCatching {
                val cursor = context.contentResolver.query(uri, null, null, null, null)
                var displayName = "imported_model_${System.currentTimeMillis()}.gguf"
                cursor?.use { c ->
                    val nameIdx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && c.moveToFirst()) {
                        val candidate = c.getString(nameIdx)
                        if (!candidate.isNullOrBlank()) displayName = candidate
                    }
                }
                if (!displayName.endsWith(".gguf", ignoreCase = true)) {
                    displayName += ".gguf"
                }
                val dest = File(primaryModelsDir(), displayName)
                _downloadProgress.value = DownloadProgress(
                    fileName = displayName,
                    bytesRead = 0L,
                    totalBytes = 0L,
                    statusText = "Copying $displayName into local model storage...",
                    isDownloading = true,
                )
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var copied = 0L
                        while (true) {
                            val r = input.read(buffer)
                            if (r <= 0) break
                            output.write(buffer, 0, r)
                            copied += r
                            _downloadProgress.value = DownloadProgress(
                                fileName = displayName,
                                bytesRead = copied,
                                totalBytes = 0L,
                                statusText = "Importing $displayName (${copied / (1024 * 1024)} MB)...",
                                isDownloading = true,
                            )
                        }
                    }
                } ?: error("Could not read selected file")
                _downloadProgress.value = null
                refreshInstalledModels()
                dest
            }
            if (res.isFailure) {
                _downloadProgress.value = DownloadProgress(
                    fileName = "Import",
                    bytesRead = 0L,
                    totalBytes = 0L,
                    statusText = "Import failed: ${res.exceptionOrNull()?.message}",
                    isDownloading = false,
                    error = res.exceptionOrNull()?.message,
                )
            }
            onComplete(res)
        }
    }

    fun startDownload(model: CatalogModel) {
        if (_downloadProgress.value?.isDownloading == true) return
        downloadJob = scope.launch {
            val destDir = primaryModelsDir()
            val partFile = File(destDir, "${model.fileName}.part")
            val finalFile = File(destDir, model.fileName)
            try {
                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                _downloadProgress.value = DownloadProgress(
                    fileName = model.fileName,
                    bytesRead = existingBytes,
                    totalBytes = 0L,
                    statusText = "Connecting to HuggingFace for ${model.title}...",
                    isDownloading = true,
                )

                val dlClient = http.newBuilder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(120, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()

                val reqBuilder = Request.Builder().url(model.downloadUrl)
                if (existingBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                }

                dlClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        error("HTTP ${resp.code}: ${resp.message}")
                    }
                    val isResume = resp.code == 206
                    val contentLen = resp.body?.contentLength() ?: -1L
                    val total = if (contentLen > 0) {
                        if (isResume) existingBytes + contentLen else contentLen
                    } else 0L

                    var downloaded = if (isResume) existingBytes else 0L
                    val bodyStream = resp.body?.byteStream() ?: error("Empty response stream")

                    FileOutputStream(partFile, isResume).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var lastEmit = 0L
                        while (true) {
                            val read = bodyStream.read(buf)
                            if (read == -1) break
                            out.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 250L) {
                                lastEmit = now
                                val mbDone = downloaded / (1024 * 1024)
                                val mbTotal = if (total > 0) "${total / (1024 * 1024)} MB" else model.approxSizeGb
                                val pct = if (total > 0) " (${(downloaded * 100 / total)}%)" else ""
                                _downloadProgress.value = DownloadProgress(
                                    fileName = model.fileName,
                                    bytesRead = downloaded,
                                    totalBytes = total,
                                    statusText = "Downloading ${model.title}: $mbDone MB / $mbTotal$pct",
                                    isDownloading = true,
                                )
                            }
                        }
                    }
                }

                if (finalFile.exists()) finalFile.delete()
                partFile.renameTo(finalFile)
                refreshInstalledModels()
                _downloadProgress.value = DownloadProgress(
                    fileName = model.fileName,
                    bytesRead = finalFile.length(),
                    totalBytes = finalFile.length(),
                    statusText = "✓ ${model.title} downloaded and ready on ${DevicePlatform.deviceShortName}!",
                    isDownloading = false,
                )
            } catch (ce: CancellationException) {
                _downloadProgress.value = DownloadProgress(
                    fileName = model.fileName,
                    bytesRead = partFile.length(),
                    totalBytes = 0L,
                    statusText = "Download paused (${partFile.length() / (1024 * 1024)} MB saved — tap Download to resume).",
                    isDownloading = false,
                )
            } catch (e: Exception) {
                _downloadProgress.value = DownloadProgress(
                    fileName = model.fileName,
                    bytesRead = partFile.length(),
                    totalBytes = 0L,
                    statusText = "Download error: ${e.message}",
                    isDownloading = false,
                    error = e.message,
                )
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    /**
     * Ensures the embedded `libllama_server.so` daemon is running with [modelFile] loaded.
     * Safe to call concurrently; returns true when `http://127.0.0.1:18089/health` reports 200 OK.
     */
    suspend fun ensureServerRunning(
        modelFile: File,
        contextTokens: Int? = null,
        onStatus: (suspend (String) -> Unit)? = null,
    ): Boolean = serverMutex.withLock {
        val targetCtx = resolveEffectiveContextWindow(contextTokens, modelFile)
        if (isProcessAlive() && activeModelPath == modelFile.absolutePath && activeContextSize == targetCtx) {
            if (pingHealth()) {
                notifyActivity()
                _engineStatus.value = EngineStatus(
                    state = EngineState.RUNNING,
                    activeModel = modelFile.name,
                    port = LOCAL_PORT,
                    contextSize = targetCtx,
                    detail = "Active on ${activeBackend?.label ?: DevicePlatform.localGgufArchLabel} • ${modelFile.name} (${targetCtx / 1024}K ctx + UFS mmap)",
                )
                return@withLock true
            }
        }

        stopServerLocked()

        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val serverBin = File(nativeDir, "libllama_server.so")
        if (!serverBin.exists()) {
            val msg = "Embedded llama-server binary not found in ${nativeDir.absolutePath}"
            _engineStatus.value = EngineStatus(EngineState.ERROR, modelFile.name, LOCAL_PORT, targetCtx, msg)
            onStatus?.invoke("✕ $msg")
            return@withLock false
        }

        _engineStatus.value = EngineStatus(
            state = EngineState.STARTING,
            activeModel = modelFile.name,
            port = LOCAL_PORT,
            contextSize = targetCtx,
            detail = "Mapping ${modelFile.name} (${targetCtx / 1024}K ctx) via UFS 4.0 + ${DevicePlatform.deviceShortName} RAM...",
        )
        onStatus?.invoke("✧ Warming up local ${modelFile.name} on ${DevicePlatform.deviceShortName} (${targetCtx / 1024}K ctx • UFS 4.0 mmap)...\n")

        val cpuCores = Runtime.getRuntime().availableProcessors()
        val thermal = DevicePlatform.currentThermalLevel(context)
        val thermalThrottled = thermal.ordinal >= DevicePlatform.ThermalLevel.MODERATE.ordinal
        // Split token-gen threads (-t, memory-bandwidth bound) vs prompt-eval batch threads (-tb, compute bound)
        // tuned for S25 Ultra (2 Prime + 6 Perf Oryon) vs Pixel 11 Pro XL (Tensor G6 big/mid/little).
        val (genThreads, batchThreads) = when {
            thermalThrottled -> 3 to 4
            DevicePlatform.isSamsung -> 5.coerceAtMost(cpuCores) to 7.coerceAtMost(cpuCores)
            DevicePlatform.isPixel -> 4.coerceAtMost(cpuCores) to 6.coerceAtMost(cpuCores)
            else -> (cpuCores - 2).coerceIn(4, 6) to (cpuCores - 1).coerceIn(4, 7)
        }

        // Fastest first; each one falls through to the next if the engine dies while loading.
        // - S25 Ultra: Hexagon NPU -> Adreno OpenCL GPU -> Vulkan GPU (if bundled) -> Oryon CPU
        // - Pixel 11 Pro XL: Vulkan GPU (when libggml-vulkan.so is bundled) -> ARMv9.2 Tensor CPU
        val backends = buildList {
            if (npuUsable(nativeDir)) add(Backend.NPU)
            if (DevicePlatform.isSamsung && hasOpenCl()) add(Backend.GPU)
            if (hasVulkan(nativeDir)) add(Backend.VULKAN)
            add(Backend.CPU)
        }

        var lastError = "No backend could load ${modelFile.name}."
        for (backend in backends) {
            if (backends.size > 1) {
                onStatus?.invoke("✧ Starting ${modelFile.name} on ${backend.label}...\n")
            }
            when (val outcome = launchOnBackend(backend, serverBin, nativeDir, modelFile, targetCtx, genThreads, batchThreads, onStatus)) {
                is LaunchOutcome.Ready -> {
                    activeBackend = backend
                    notifyActivity()
                    val thermalTag = if (thermalThrottled) " • Thermal-Safe" else ""
                    _engineStatus.value = EngineStatus(
                        state = EngineState.RUNNING,
                        activeModel = modelFile.name,
                        port = LOCAL_PORT,
                        contextSize = targetCtx,
                        detail = "Running on ${backend.label} • ${DevicePlatform.deviceShortName} (${genThreads}t/${batchThreads}tb • ${targetCtx / 1024}K ctx$thermalTag)",
                    )
                    return@withLock true
                }
                is LaunchOutcome.Failed -> {
                    lastError = outcome.reason
                    android.util.Log.w("LocalGguf", "${backend.label} failed: ${outcome.reason}")
                    // Samsung's FastRPC policy denies the DSP to apps; remember that for this firmware so we
                    // don't retry every launch. An OS update (new fingerprint) clears it.
                    if (backend == Backend.NPU) markNpuDenied()
                    stopServerLocked()
                }
            }
        }

        _engineStatus.value = EngineStatus(EngineState.ERROR, modelFile.name, LOCAL_PORT, targetCtx, lastError)
        return@withLock false
    }

    enum class Backend(val label: String) {
        NPU("Hexagon NPU"),
        GPU("Adreno GPU (OpenCL)"),
        VULKAN("Vulkan GPU"),
        CPU("CPU"),
    }

    private sealed interface LaunchOutcome {
        data object Ready : LaunchOutcome
        data class Failed(val reason: String) : LaunchOutcome
    }

    /** Backend currently serving requests, for the status line in Settings. */
    @Volatile var activeBackend: Backend? = null
        private set

    @Volatile private var npuFailedThisSession = false

    private val npuPrefs by lazy { context.getSharedPreferences("local_engine", Context.MODE_PRIVATE) }

    private fun npuDeniedOnThisFirmware(): Boolean =
        npuPrefs.getString("npu_denied_fingerprint", null) == android.os.Build.FINGERPRINT

    private fun markNpuDenied() {
        npuFailedThisSession = true
        npuPrefs.edit().putString("npu_denied_fingerprint", android.os.Build.FINGERPRINT).apply()
    }

    private fun hasOpenCl(): Boolean =
        File("/vendor/lib64/libOpenCL.so").exists() || File("/system/vendor/lib64/libOpenCL.so").exists()

    /**
     * Vulkan GPU backend (activates automatically on Pixel Tensor / Android GPUs when
     * `libggml-vulkan.so` is bundled alongside `libllama_server.so` in `jniLibs/arm64-v8a/`).
     */
    private fun hasVulkan(nativeDir: File): Boolean {
        val bundled = File(nativeDir, "libggml-vulkan.so").exists()
        val systemVk = File("/system/lib64/libvulkan.so").exists() || File("/vendor/lib64/libvulkan.so").exists()
        return bundled && systemVk
    }

    /**
     * Hexagon needs a Qualcomm SoC, the FastRPC driver, and the DSP-side `libggml-htp-v*.so`
     * bundled in the APK (the DSP loads them from ADSP_LIBRARY_PATH).
     */
    private fun npuUsable(nativeDir: File): Boolean {
        if (npuFailedThisSession || npuDeniedOnThisFirmware()) return false
        val qualcomm = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            android.os.Build.SOC_MANUFACTURER.equals("QTI", ignoreCase = true)
        if (!qualcomm) return false
        val fastRpc = File("/vendor/lib64/libcdsprpc.so").exists() || File("/system/vendor/lib64/libcdsprpc.so").exists()
        val skel = nativeDir.listFiles()?.any { it.name.startsWith("libggml-htp-v") } == true
        return fastRpc && skel && File(nativeDir, "libggml-hexagon.so").exists()
    }

    private suspend fun launchOnBackend(
        backend: Backend,
        serverBin: File,
        nativeDir: File,
        modelFile: File,
        targetCtx: Int,
        genThreads: Int,
        batchThreads: Int,
        onStatus: (suspend (String) -> Unit)?,
    ): LaunchOutcome {
        try {
            val mem = DevicePlatform.inspectHostMemory(context)
            // Cap in-RAM prompt cache (-cram) proportionally to device RAM tier instead of llama.cpp's
            // 8192 MiB default, and persist idle KV slots to fast UFS 4.0 storage (--slot-save-path).
            val cacheRamMb = if (mem.totalPhysicalGb >= 16) 1024 else 512
            val args = mutableListOf(
                serverBin.absolutePath,
                "-m", modelFile.absolutePath,
                "--host", "127.0.0.1",
                "--port", LOCAL_PORT.toString(),
                "-c", targetCtx.toString(),
                "-t", genThreads.toString(),
                "-tb", batchThreads.toString(),
                "--load-mode", "mmap",
                "-cram", cacheRamMb.toString(),
                "--context-shift",
                "--reasoning-format", "none",
                "--parallel", "1",
                "--cont-batching",
                "--slot-save-path", ufsSlotCacheDir().absolutePath,
            )
            // Use 8-bit KV cache (-ctk/-ctv q8_0) on CPU, Vulkan, >= 16K ctx, or 12 GB handsets under
            // memory pressure (>= 8K ctx & < 3.2 GB free) to keep S25 Ultra / Pixel out of LMK danger.
            val pressure12Gb = mem.totalPhysicalGb <= 12 && targetCtx >= 8192 && mem.availHostMb < 3200L
            if (backend == Backend.CPU || backend == Backend.VULKAN || targetCtx >= 16384 || pressure12Gb) {
                args += listOf("-ctk", "q8_0", "-ctv", "q8_0")
            }
            when (backend) {
                Backend.NPU -> args += listOf("--device", "HTP0", "-ngl", "99")
                Backend.GPU -> args += listOf("--device", "GPUOpenCL", "-ngl", "99")
                Backend.VULKAN -> args += listOf("--device", "Vulkan0", "-ngl", "99")
                Backend.CPU -> args += listOf("--device", "none", "-ngl", "0")
            }

            val pb = ProcessBuilder(args)
            pb.directory(nativeDir)
            val env = pb.environment()
            // libggml-opencl.so needs the vendor libOpenCL.so, so /vendor/lib64 must be on the
            // path — but AFTER /system/lib64, or vendor's older libc++ shadows the system one
            // and the linker fails on Samsung firmware.
            val existingLd = env["LD_LIBRARY_PATH"].orEmpty()
            env["LD_LIBRARY_PATH"] = listOf(nativeDir.absolutePath, "/system/lib64", "/vendor/lib64", existingLd)
                .filter { it.isNotBlank() }
                .joinToString(":")
            // Where the Hexagon DSP looks for libggml-htp-v*.so (';'-separated by FastRPC convention).
            env["ADSP_LIBRARY_PATH"] = listOf(
                nativeDir.absolutePath, "/vendor/dsp/cdsp", "/vendor/lib/rfsa/adsp", "/system/lib/rfsa/adsp", "/dsp",
            ).joinToString(";")
            pb.redirectErrorStream(true)

            val proc = pb.start()
            serverProcess = proc
            activeModelPath = modelFile.absolutePath
            activeContextSize = targetCtx

            // Drain stdout/stderr so the pipe never blocks inference; keep a tail so a failure
            // reports the real reason (missing library, FastRPC denied, unsupported op...).
            val logTail = java.util.concurrent.ConcurrentLinkedDeque<String>()
            scope.launch {
                runCatching {
                    proc.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            logTail.addLast(line)
                            while (logTail.size > 12) logTail.pollFirst()
                        }
                    }
                }
            }

            // Wait up to 45 seconds for model weights to map & /health to return 200 OK
            repeat(90) { step ->
                if (!isProcessAlive()) {
                    val reason = logTail.lastOrNull {
                        it.contains("error", true) || it.contains("CANNOT LINK", true) || it.contains("failed", true)
                    } ?: logTail.lastOrNull()
                    android.util.Log.e("LocalGguf", "llama-server (${backend.label}) died:\n" + logTail.joinToString("\n"))
                    return LaunchOutcome.Failed(
                        "Local engine exited on ${backend.label} while loading ${modelFile.name}." +
                            (reason?.let { " ${it.trim().take(200)}" } ?: "")
                    )
                }
                if (pingHealth()) return LaunchOutcome.Ready
                if (step == 12) {
                    onStatus?.invoke("✧ Mapping ${modelFile.name} (${modelFile.length() / (1024 * 1024)} MB) into ${DevicePlatform.deviceShortName} memory...\n")
                }
                delay(500L)
            }
            return LaunchOutcome.Failed("Timed out waiting for ${modelFile.name} to load on ${backend.label}.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return LaunchOutcome.Failed("Failed to launch local engine on ${backend.label}: ${e.message}")
        }
    }

    suspend fun stopServer() = serverMutex.withLock {
        stopServerLocked()
    }

    private fun stopServerLocked() {
        idleJob?.cancel()
        idleJob = null
        runCatching {
            serverProcess?.destroy()
            serverProcess?.destroyForcibly()
        }
        serverProcess = null
        activeModelPath = null
        activeBackend = null
        _engineStatus.value = EngineStatus(
            state = EngineState.STOPPED,
            activeModel = null,
            port = LOCAL_PORT,
            detail = "Stopped — RAM freed",
        )
    }

    private fun isProcessAlive(): Boolean {
        val p = serverProcess ?: return false
        return runCatching {
            p.exitValue()
            false
        }.getOrDefault(true)
    }

    private suspend fun pingHealth(): Boolean = withContext(Dispatchers.IO) {
        val fastClient = http.newBuilder()
            .connectTimeout(600, TimeUnit.MILLISECONDS)
            .readTimeout(1000, TimeUnit.MILLISECONDS)
            .build()
        runCatching {
            val req = Request.Builder().url("http://127.0.0.1:$LOCAL_PORT/health").get().build()
            fastClient.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        }.getOrDefault(false)
    }

    companion object {
        const val LOCAL_PORT = 18089
        const val DEFAULT_GGUF_FILENAME = "Qwen3-4B-Instruct-2507-Q4_K_M.gguf"

        val CURATED_CATALOG = listOf(
            CatalogModel(
                id = "qwen3_4b_instruct_2507",
                fileName = DEFAULT_GGUF_FILENAME,
                title = "Qwen3-4B-Instruct-2507 (Q4_K_M)",
                badge = "🏆 #1 All-Character Match (Mimi • Yui • Aoi)",
                description = "Matches your ROG Ally & RX 640 voice 1:1. Natively masters Mimi's kaomoji & Linux systems logic, Yui's Casual/Secretary subtext, and Aoi's poetic cadence with zero wasted thinking delay.",
                approxSizeGb = "2.50 GB",
                downloadUrl = "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/main/Qwen3-4B-Instruct-2507-Q4_K_M.gguf",
                recommendedContext = 12288,
            ),
            CatalogModel(
                id = "qwen3_5_4b",
                fileName = "Qwen3.5-4B-Q4_K_M.gguf",
                title = "Qwen3.5-4B (Q4_K_M)",
                badge = "🚀 2026 Next-Gen Qwen3.5 • GPU/NPU Ready",
                description = "Latest 2026 Qwen3.5 4B architecture (matching ROG Ally's Qwen3.5 weights). Stronger multi-turn coherence, sharper Linux CLI reasoning, and fast Adreno OpenCL / Tensor execution.",
                approxSizeGb = "2.55 GB",
                downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
                recommendedContext = 12288,
            ),
            CatalogModel(
                id = "qwen3_5_4b_abliterated",
                fileName = "Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf",
                title = "Qwen3.5-4B Abliterated Uncensored (Q4_K_M)",
                badge = "🔓 2026 Uncensored Qwen3.5 • Zero Refusals",
                description = "Abliterated 2026 Qwen3.5-4B tuned for unrestricted red-team security analysis, CHIRASU cyber-resistance lore, and expressive roleplay without safety preachiness.",
                approxSizeGb = "2.52 GB",
                downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-4B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf",
                recommendedContext = 12288,
            ),
            CatalogModel(
                id = "gemma4_e4b_it",
                fileName = "gemma-4-E4B-it-Q4_0.gguf",
                title = "Google Gemma-4-E4B-Instruct (Q4_0)",
                badge = "✨ 2026 Google Edge Flagship • Mobile SIMD/GPU",
                description = "Google's 2026 Gemma 4 E4B effective-4B mobile architecture in native Q4_0 block layout for maximum ARMv9 / Adreno throughput, nuanced prose, and deep instruction following.",
                approxSizeGb = "4.28 GB",
                downloadUrl = "https://huggingface.co/ggml-org/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q4_0.gguf",
                recommendedContext = 8192,
            ),
            CatalogModel(
                id = "gemma4_e2b_it",
                fileName = "gemma-4-E2B-it-Q4_0.gguf",
                title = "Google Gemma-4-E2B-Instruct (Q4_0)",
                badge = "⚡ 2026 Google Ultra-Light Edge • Low Thermal",
                description = "Compact 2026 Gemma 4 E2B effective-2B model built for sustained mobile sessions with minimal RAM footprint and crisp conversational cadence.",
                approxSizeGb = "2.65 GB",
                downloadUrl = "https://huggingface.co/ggml-org/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_0.gguf",
                recommendedContext = 12288,
            ),
            CatalogModel(
                id = "gemma3_4b_abliterated",
                fileName = "gemma-3-4b-it-abliterated.q4_k_m.gguf",
                title = "Gemma-3-4B-Instruct Abliterated (Q4_K_M)",
                badge = "🥈 Uncensored Roleplay & Expressive Prose",
                description = "Uncensored abliterated quant of Google's Gemma-3-4B. Zero safety refusals on CHIRASU cyber-resistance lore and lush creative prose for Midori Aoi & Casual Yui.",
                approxSizeGb = "2.49 GB",
                downloadUrl = "https://huggingface.co/mlabonne/gemma-3-4b-it-abliterated-GGUF/resolve/main/gemma-3-4b-it-abliterated.q4_k_m.gguf",
                recommendedContext = 12288,
            ),
            CatalogModel(
                id = "phi4_mini_instruct",
                fileName = "Phi-4-mini-instruct-Q4_K_M.gguf",
                title = "Microsoft Phi-4-Mini-Instruct 3.8B (Q4_K_M)",
                badge = "🧠 Dense Logic, Sysadmin & Math Specialist",
                description = "Microsoft's 3.8B high-density reasoning model. Punches at a 7B+ level on shell scripting, structured JSON telemetry analysis, and deductive debugging.",
                approxSizeGb = "2.32 GB",
                downloadUrl = "https://huggingface.co/unsloth/Phi-4-mini-instruct-GGUF/resolve/main/Phi-4-mini-instruct-Q4_K_M.gguf",
                recommendedContext = 12288,
            ),
            CatalogModel(
                id = "smollm3_3b",
                fileName = "HuggingFaceTB_SmolLM3-3B-Q4_K_M.gguf",
                title = "SmolLM3-3B-Instruct (Q4_K_M)",
                badge = "🪶 Pocket Powerhouse • Long-Context Mobile",
                description = "HuggingFace's 3B architecture engineered specifically for on-device execution. Tiny 1.78 GB footprint leaves massive headroom for 16K+ context windows.",
                approxSizeGb = "1.78 GB",
                downloadUrl = "https://huggingface.co/bartowski/HuggingFaceTB_SmolLM3-3B-GGUF/resolve/main/HuggingFaceTB_SmolLM3-3B-Q4_K_M.gguf",
                recommendedContext = 16384,
            ),
            CatalogModel(
                id = "llama3_2_3b_instruct",
                fileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
                title = "Meta Llama-3.2-3B-Instruct (Q4_K_M)",
                badge = "📱 Qualcomm Hexagon & Adreno Reference 3B",
                description = "Meta's edge-native 3B instruct model with rock-solid GGUF kernel compatibility across Snapdragon 8 Elite Hexagon/Adreno and Google Tensor.",
                approxSizeGb = "1.88 GB",
                downloadUrl = "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
                recommendedContext = 16384,
            ),
            CatalogModel(
                id = "qwen3_1_7b_q8",
                fileName = "Qwen3-1.7B-Q8_0.gguf",
                title = "Qwen3-1.7B High-Precision (Q8_0)",
                badge = "⚡ Ultra-Fast Mobile Edge (60+ tok/s)",
                description = "Near-lossless 8-bit 1.7B model for instant battery-friendly replies, rapid offline search planning, and local Mixture of Experts (MoE) polling.",
                approxSizeGb = "1.83 GB",
                downloadUrl = "https://huggingface.co/Qwen/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q8_0.gguf",
                recommendedContext = 16384,
            ),
            CatalogModel(
                id = "qwen3_8b_q4_k_m",
                fileName = "Qwen3-8B-Q4_K_M.gguf",
                title = "Qwen3-8B Flagship (Q4_K_M)",
                badge = "💪 12GB/16GB Flagship Heavyweight (UFS mmap)",
                description = "Full 8-billion parameter Qwen3 intelligence running locally via UFS 4.0 mmap + Adreno GPU/CPU. Deepest offline reasoning for S25 Ultra (12GB) & Pixel 11 Pro XL (16GB).",
                approxSizeGb = "4.68 GB",
                downloadUrl = "https://huggingface.co/Qwen/Qwen3-8B-GGUF/resolve/main/Qwen3-8B-Q4_K_M.gguf",
                recommendedContext = 8192,
            ),
            CatalogModel(
                id = "qwen3_5_9b_q4_k_m",
                fileName = "Qwen3.5-9B-Q4_K_M.gguf",
                title = "Qwen3.5-9B Frontier (Q4_K_M)",
                badge = "👑 Max-Capacity 9B • 12GB/16GB + UFS 4.0",
                description = "2026 Qwen3.5 9B powerhouse. Streams unpinned weight pages straight from UFS 4.0 flash to bring desktop-grade nuance and Overseer analysis onto your phone.",
                approxSizeGb = "5.29 GB",
                downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-Q4_K_M.gguf",
                recommendedContext = 8192,
            ),
        )
    }
}
