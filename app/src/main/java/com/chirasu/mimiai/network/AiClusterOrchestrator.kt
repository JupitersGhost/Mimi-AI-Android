package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.RouteEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Pillar 5: Fleet-Wide AI Compute Cluster Orchestrator.
 *
 * 1. **Remote GGUF Scanner & 1-Tap Hot-Swapper**: Discovers `.gguf` weights across Linux & Windows
 *    GPU hosts (`demo-gpu-02`, `demo-gpu-win`, `demo-handheld`, `demo-lab`) and hot-swaps models,
 *    context windows (`4K`–`32K`), KV cache quantization (`f16` / `q8_0` / `q4_0`), and dual-GPU
 *    tensor-split ratios.
 * 2. **Distributed `ggml-rpc` Tensor Cluster**: Probes and orchestrates `rpc-server` workers across
 *    Constellation GPU/APU nodes (plus checks on-device `libggml-rpc.so` presence) to shard massive
 *    32B–70B Qwen weights across combined Tailnet VRAM.
 */
object AiClusterOrchestrator {

    data class RemoteGgufEntry(
        val fileName: String,
        val fullPath: String,
        val sizeMb: Long,
    )

    data class RpcWorkerStatus(
        val hostname: String,
        val ip: String,
        val rpcPort: Int,
        val online: Boolean,
        val label: String,
    )

    val DEFAULT_CLUSTER_CANDIDATES = listOf(
        Triple("demo-gpu-02", "100.64.99.26", "W5500 + RX 470 (16GB VRAM)"),
        Triple("demo-gpu-win", "100.64.99.24", "GTX 1080 Ti (11GB VRAM)"),
        Triple("demo-handheld", "100.64.99.17", "ROG Ally Z1E (16GB Unified)"),
        Triple("demo-lab", "100.64.99.7", "RX 640 + OptiPlex Lab"),
    )

    /** Checks whether `libggml-rpc.so` is bundled in this Android APK's `arm64-v8a` native libs. */
    fun hasBundledGgmlRpc(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, "libggml-rpc.so").exists()

    /**
     * Scans `.gguf` files on a remote Tailnet inference host via SSH, falling back cleanly to
     * `/v1/models` HTTP discovery if SSH is closed on that machine.
     */
    suspend fun scanRemoteGgufModels(
        context: Context,
        route: RouteEntity,
    ): List<RemoteGgufEntry> = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val sshPort = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val node = UniversalNodeController.resolveAnyNode(route.host, accounts)
        val hw = runCatching { AppGraph.db.fleetDao().getHardware(node.hostname) }.getOrNull()
        val customDir = hw?.ggufModelsDir?.trim().orEmpty()

        if (FleetSsh.tcpReachable(node.ip, sshPort, timeoutMs = 1800)) {
            val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
            val pass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
            val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

            val cmd = if (node.hostname == "demo-gpu-win") {
                "powershell -NoProfile -Command \"@('$customDir','C:\\Models','D:\\Models','D:\\','\$env:USERPROFILE\\Models','\$env:USERPROFILE\\Downloads') | Where-Object { \$_ -and (Test-Path \$_) } | ForEach-Object { Get-ChildItem -Path \$_ -Filter *.gguf -File -ErrorAction SilentlyContinue } | Select-Object -Unique FullName,Length | ForEach-Object { Write-Output (\$_.FullName + '|' + [int](\$_.Length/1MB)) }\""
            } else {
                val extra = if (customDir.isNotBlank()) "'${customDir.replace("'", "'\\''")}'" else ""
                "for d in $extra \"\$HOME/models\" \"\$HOME/Models\" /models /opt/models /var/lib/llama /srv/models; do " +
                    "[ -d \"\$d\" ] || continue; " +
                    "find \"\$d\" -maxdepth 2 -type f -name '*.gguf' -printf '%p|%s\\n' 2>/dev/null; " +
                    "done | head -n 40"
            }
            val res = FleetControlPlane.executeCommand(context, node, cmd, user, pass, key, sshPort)
            if (res.isOnline && res.stdout.isNotBlank()) {
                val parsed = parseGgufScanStdout(res.stdout, isBytes = node.hostname != "demo-gpu-win")
                if (parsed.isNotEmpty()) return@withContext parsed
            }
        }

        // HTTP /v1/models fallback when SSH isn't reachable on the inference host
        val fast = AppGraph.http.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).build()
        val httpModels = mutableListOf<RemoteGgufEntry>()
        runCatching {
            val (h, p) = TailnetGuard.normalizeHostAndPort(route.host, route.port)
            fast.newCall(Request.Builder().url("http://${TailnetGuard.formatUrlHost(h)}:$p/v1/models").get().build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val id = arr.getJSONObject(i).optString("id").trim()
                            if (id.isNotBlank()) {
                                httpModels += RemoteGgufEntry(
                                    fileName = id.substringAfterLast('/').substringAfterLast('\\'),
                                    fullPath = id,
                                    sizeMb = 0L,
                                )
                            }
                        }
                    }
                }
            }
        }
        httpModels.distinctBy { it.fullPath }
    }

    /** Pure-Kotlin parser for remote `.gguf` scan output (unit-testable). */
    fun parseGgufScanStdout(stdout: String, isBytes: Boolean = true): List<RemoteGgufEntry> =
        stdout.lineSequence()
            .map { it.trim() }
            .filter { it.contains("|") && it.lowercase(Locale.US).contains(".gguf") }
            .mapNotNull { ln ->
                val idx = ln.lastIndexOf('|')
                if (idx <= 0) return@mapNotNull null
                val path = ln.substring(0, idx).trim()
                val rawNum = ln.substring(idx + 1).trim().toLongOrNull() ?: 0L
                val mb = if (isBytes && rawNum > 1_048_576L) rawNum / (1024L * 1024L) else rawNum
                val name = path.substringAfterLast('/').substringAfterLast('\\')
                RemoteGgufEntry(name, path, mb)
            }
            .distinctBy { it.fullPath }
            .sortedBy { it.fileName.lowercase(Locale.US) }
            .toList()

    /**
     * Builds the cross-platform `llama-server` command line with KV cache quantization, context size,
     * dual-GPU tensor split (automatically `0.5,0.5` on `100.64.99.26` `W5500 + RX 470`!), and optional
     * distributed `ggml-rpc` worker endpoints (`--rpc host1:50052,host2:50052`).
     */
    fun buildLlamaServerCommand(
        binary: String = "llama-server",
        modelPath: String,
        bindHost: String,
        port: Int,
        contextTokens: Int = 8192,
        kvCacheQuant: String = "q8_0", // "f16", "q8_0", "q4_0"
        dualGpuEvenSplit: Boolean = false,
        rpcEndpoints: List<String> = emptyList(),
    ): String = buildString {
        append(binary)
        append(" -m \"").append(modelPath.replace("\"", "")).append("\"")
        append(" --host ").append(bindHost)
        append(" --port ").append(port)
        append(" -ngl 99")
        append(" -c ").append(contextTokens.coerceIn(2048, 65536))
        if (kvCacheQuant != "f16" && kvCacheQuant.isNotBlank()) {
            append(" --cache-type-k ").append(kvCacheQuant)
            append(" --cache-type-v ").append(kvCacheQuant)
        }
        append(" -fa")
        if (dualGpuEvenSplit) {
            append(" --split-mode layer --tensor-split 0.5,0.5")
        }
        if (rpcEndpoints.isNotEmpty()) {
            append(" --rpc ").append(rpcEndpoints.joinToString(","))
        }
    }

    /**
     * Hot-swaps the loaded GGUF model, context window, KV cache quantization, and optional `ggml-rpc`
     * workers on a remote `LLAMA_CPP` route over SSH (caller gates behind BiometricGate!).
     */
    suspend fun hotSwapRemoteModel(
        context: Context,
        route: RouteEntity,
        modelPath: String,
        contextTokens: Int = 8192,
        kvCacheQuant: String = "q8_0",
        rpcWorkers: List<String> = emptyList(),
    ): Result<String> = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val sshPort = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val node = UniversalNodeController.resolveAnyNode(route.host, accounts)

        if (!FleetSsh.tcpReachable(node.ip, sshPort, timeoutMs = 2000)) {
            // Router-only fallback (llama-swap / vLLM multi-model): update route model tag directly!
            val fileName = modelPath.substringAfterLast('/').substringAfterLast('\\')
            AppGraph.db.routeDao().upsert(route.copy(model = fileName, contextWindow = contextTokens))
            AppGraph.routeMonitor.checkOne(route.id)
            return@withContext Result.success("Updated route model tag to '$fileName' (${contextTokens} ctx; OpenSSH closed on ${node.ip}, using `/v1` router model field).")
        }

        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }
        val isDualGpu = node.ip == "100.64.99.26" || route.id == com.chirasu.mimiai.data.BuiltIns.ROUTE_W5500_RX470

        val launchCmd = buildLlamaServerCommand(
            binary = if (node.hostname == "demo-gpu-win") "llama-server.exe" else "llama-server",
            modelPath = modelPath,
            bindHost = route.host,
            port = route.port,
            contextTokens = contextTokens,
            kvCacheQuant = kvCacheQuant,
            dualGpuEvenSplit = isDualGpu,
            rpcEndpoints = rpcWorkers,
        )

        val remoteScript = if (node.hostname == "demo-gpu-win") {
            "powershell -NoProfile -Command \"Stop-Process -Name llama-server -Force -ErrorAction SilentlyContinue; Start-Sleep -Seconds 1; Start-Process -FilePath cmd.exe -ArgumentList '/c start /b $launchCmd > C:\\llama_hotswap.log 2>&1' -WindowStyle Hidden; Write-Output 'HOTSWAP_STARTED'\""
        } else {
            "BIN=\$(command -v llama-server 2>/dev/null || find /usr/local/bin /opt \$HOME -maxdepth 3 -name llama-server 2>/dev/null | head -n 1); " +
                "if [ -z \"\$BIN\" ]; then echo 'NO_LLAMA_SERVER_BIN'; exit 2; fi; " +
                "sudo systemctl stop llama-server 2>/dev/null || pkill -f 'llama-server.*--port ${route.port}' 2>/dev/null || true; sleep 1; " +
                "nohup ${launchCmd.replaceFirst("llama-server", "\"\$BIN\"")} >/tmp/mimi_llama_${route.port}.log 2>&1 & echo HOTSWAP_STARTED"
        }

        val res = FleetControlPlane.executeCommand(context, node, remoteScript, user, pass, key, sshPort)
        if (!res.isOnline || !res.stdout.contains("HOTSWAP_STARTED")) {
            return@withContext Result.failure(Exception(res.error ?: res.stdout.ifBlank { res.stderr }.take(180)))
        }

        val shortName = modelPath.substringAfterLast('/').substringAfterLast('\\')
        AppGraph.db.routeDao().upsert(route.copy(model = shortName, contextWindow = contextTokens))

        // Poll /health or /v1/models up to 16s while new GGUF weights map into VRAM
        var healthy = false
        repeat(8) {
            delay(2_000L)
            val h = AppGraph.inferenceRouter.health(route.copy(model = shortName, contextWindow = contextTokens))
            if (h.reachable) {
                healthy = true
                return@repeat
            }
        }
        AppGraph.routeMonitor.checkOne(route.id)
        val rpcNote = if (rpcWorkers.isNotEmpty()) " + ggml-rpc(${rpcWorkers.joinToString()})" else ""
        FleetControlPlane.recordAudit(node.hostname, "gguf_hotswap", launchCmd, if (healthy) 0 else 1, "$shortName @ ${contextTokens} ctx ($kvCacheQuant)$rpcNote")
        Result.success(
            if (healthy) "✓ Hot-swapped ${route.displayName} to $shortName (${contextTokens / 1024}K ctx • KV $kvCacheQuant$rpcNote)"
            else "⚡ Dispatched $shortName on ${node.hostname}; weights still loading into VRAM (503/warming)."
        )
    }

    /** Probes `rpc-server` TCP ports across all candidate Constellation GPU hosts concurrently. */
    suspend fun probeRpcCluster(context: Context): List<RpcWorkerStatus> = withContext(Dispatchers.IO) {
        val hwMap = runCatching { AppGraph.db.fleetDao().getAllHardware().associateBy { it.hostname } }.getOrDefault(emptyMap())
        coroutineScope {
            DEFAULT_CLUSTER_CANDIDATES.map { (host, ip, label) ->
                async {
                    val rpcPort = hwMap[host]?.rpcPort ?: 50052
                    val up = FleetSsh.tcpReachable(ip, rpcPort, timeoutMs = 1200)
                    RpcWorkerStatus(host, ip, rpcPort, up, label)
                }
            }.awaitAll()
        }
    }

    /** Starts or stops `rpc-server` on a remote Linux GPU host over SSH so its VRAM joins the tensor pool. */
    suspend fun toggleRemoteRpcWorker(
        context: Context,
        hostname: String,
        ip: String,
        enable: Boolean,
        rpcPort: Int = 50052,
    ): String = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val sshPort = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val node = UniversalNodeController.resolveAnyNode(hostname, accounts)
        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

        val cmd = if (!enable) {
            "pkill -f 'rpc-server.*-p $rpcPort' 2>/dev/null || true; echo RPC_STOPPED"
        } else {
            "BIN=\$(command -v rpc-server 2>/dev/null || find /usr/local/bin /opt \$HOME -maxdepth 3 -name rpc-server 2>/dev/null | head -n 1); " +
                "if [ -z \"\$BIN\" ]; then echo 'NO_RPC_BIN'; exit 2; fi; " +
                "nohup \"\$BIN\" -H $ip -p $rpcPort >/tmp/mimi_rpc_$rpcPort.log 2>&1 & sleep 1; echo RPC_STARTED"
        }
        val res = FleetControlPlane.executeCommand(context, node, cmd, user, pass, key, sshPort)
        FleetControlPlane.recordAudit(node.hostname, if (enable) "rpc_worker_start" else "rpc_worker_stop", cmd, res.exitCode, res.stdout.take(80))
        when {
            !res.isOnline -> "⚠️ ${node.hostname} unreachable: ${res.error}"
            res.stdout.contains("NO_RPC_BIN") -> "⚠️ `rpc-server` binary not found on ${node.hostname} (compile llama.cpp with `-DGGML_RPC=ON`)."
            enable && res.stdout.contains("RPC_STARTED") -> "✓ `rpc-server` worker active on ${node.hostname} ($ip:$rpcPort)"
            !enable -> "⏹ Stopped `rpc-server` worker on ${node.hostname}"
            else -> res.stdout.ifBlank { res.stderr }.take(160)
        }
    }
}
