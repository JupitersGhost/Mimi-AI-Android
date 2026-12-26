package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.data.FleetNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Autonomous Fleet Overseer 2.0:
 * - Live GPU (`nvidia-smi` / `rocm-smi`) & AI/Infra Service Health cards (`llama-server`,
 *   `ollama`, `headscale`, `pihole-FTL`, `caddy`, `searxng`, `tailscaled`)
 * - 1-tap Service Restart & Log Tailing (caller gates Restart behind [com.chirasu.mimiai.crypto.BiometricGate])
 * - Multi-Node Parallel Broadcast across selected Linux Constellation nodes
 */
object FleetOverseer2 {

    val MONITORED_SERVICES = listOf(
        "llama-server",
        "ollama",
        "headscale",
        "pihole-FTL",
        "caddy",
        "searxng",
        "tailscaled",
    )

    data class GpuVitals(
        val vendor: String, // "NVIDIA" or "AMD"
        val name: String,
        val utilPct: Int?,
        val vramUsedMb: Int?,
        val vramTotalMb: Int?,
        val tempC: Int?,
    ) {
        val summary: String
            get() = buildString {
                append(name.ifBlank { vendor })
                if (vramUsedMb != null && vramTotalMb != null && vramTotalMb > 0) {
                    append(" • ${vramUsedMb}/${vramTotalMb} MB")
                }
                if (utilPct != null) append(" • ${utilPct}%")
                if (tempC != null) append(" • ${tempC}°C")
            }
    }

    data class ServiceStatus(
        val name: String,
        val state: String, // "active", "inactive", "failed", "activating", "running", "down"
        val isHealthy: Boolean,
    )

    data class NodeDeepVitals(
        val node: FleetNode,
        val isOnline: Boolean,
        val gpus: List<GpuVitals> = emptyList(),
        val services: List<ServiceStatus> = emptyList(),
        val cpuTempC: Int? = null,
        val error: String? = null,
    )

    data class BroadcastNodeResult(
        val node: FleetNode,
        val isOnline: Boolean,
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val durationMs: Long,
        val error: String? = null,
    ) {
        val succeeded: Boolean get() = isOnline && exitCode == 0 && error.isNullOrBlank()
    }

    /**
     * Fetches GPU telemetry (if NVIDIA or AMD GPU tools exist) + active/failed status of key
     * AI & Constellation daemons in a single fast SSH exec call.
     */
    suspend fun fetchNodeVitalsAndServices(
        context: Context,
        node: FleetNode,
        username: String,
        password: String?,
        privateKey: String?,
        port: Int,
    ): NodeDeepVitals = withContext(Dispatchers.IO) {
        val svcList = MONITORED_SERVICES.joinToString(" ")
        val script = """
            echo "===GPU==="
            if command -v nvidia-smi >/dev/null 2>&1; then
              nvidia-smi --query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu --format=csv,noheader,nounits 2>/dev/null | sed 's/^/NV|/'
            fi
            for card in /sys/class/drm/card[0-9]*/device; do
              [ -d "${'$'}card" ] || continue
              vendor=${'$'}(cat "${'$'}card/vendor" 2>/dev/null || true)
              if [ "${'$'}vendor" = "0x1002" ]; then
                cname=${'$'}(basename "${'$'}(dirname "${'$'}card")")
                busy=${'$'}(cat "${'$'}card/gpu_busy_percent" 2>/dev/null || true)
                vused=${'$'}(cat "${'$'}card/mem_info_vram_used" 2>/dev/null || true)
                vtot=${'$'}(cat "${'$'}card/mem_info_vram_total" 2>/dev/null || true)
                vused_mb=""; vtot_mb=""
                [ -n "${'$'}vused" ] && vused_mb=${'$'}((vused / 1048576))
                [ -n "${'$'}vtot" ] && vtot_mb=${'$'}((vtot / 1048576))
                tfile=${'$'}(ls "${'$'}card"/hwmon/hwmon*/temp1_input 2>/dev/null | head -n 1)
                temp_c=""
                if [ -n "${'$'}tfile" ]; then
                  traw=${'$'}(cat "${'$'}tfile" 2>/dev/null || true)
                  [ -n "${'$'}traw" ] && temp_c=${'$'}((traw / 1000))
                fi
                echo "AMD_DRM|${'$'}cname|AMD Radeon (${'$'}cname)|${'$'}busy|${'$'}vused_mb|${'$'}vtot_mb|${'$'}temp_c"
              fi
            done
            if command -v rocm-smi >/dev/null 2>&1; then
              rocm-smi --showtemp --showuse --showmeminfo vram --csv 2>/dev/null | head -n 4 | sed 's/^/AMD|/'
            fi
            echo "===TEMP==="
            cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null || true
            echo "===SVC==="
            for s in $svcList; do
              if command -v systemctl >/dev/null 2>&1; then
                load=${'$'}(systemctl show -p LoadState --value "${'$'}s" 2>/dev/null || true)
                if [ "${'$'}load" = "loaded" ]; then
                  st=${'$'}(systemctl is-active "${'$'}s" 2>/dev/null || true)
                  echo "SVC|${'$'}s|${'$'}st"
                fi
              elif [ -d "/var/service/${'$'}s" ]; then
                st=${'$'}(sv status "${'$'}s" 2>/dev/null | awk -F: '{print ${'$'}1}' || true)
                echo "SVC|${'$'}s|${'$'}st"
              fi
            done
        """.trimIndent()

        val res = FleetControlPlane.executeCommand(
            context = context,
            node = node,
            command = script,
            username = username,
            password = password,
            privateKey = privateKey,
            port = port,
        )
        if (!res.isOnline || !res.error.isNullOrBlank()) {
            return@withContext NodeDeepVitals(
                node = node,
                isOnline = res.isOnline,
                error = res.error ?: res.stderr.ifBlank { "Unable to query vitals" },
            )
        }
        parseDeepVitals(node, res.stdout)
    }

    /** Pure-Kotlin parser for [fetchNodeVitalsAndServices] stdout (unit-testable). */
    fun parseDeepVitals(node: FleetNode, stdout: String): NodeDeepVitals {
        val gpus = mutableListOf<GpuVitals>()
        val services = mutableListOf<ServiceStatus>()
        var cpuTempC: Int? = null
        var section = ""

        stdout.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when (line) {
                "===GPU===" -> { section = "GPU"; return@forEach }
                "===TEMP===" -> { section = "TEMP"; return@forEach }
                "===SVC===" -> { section = "SVC"; return@forEach }
            }
            if (line.isBlank()) return@forEach

            when (section) {
                "GPU" -> {
                    if (line.startsWith("NV|")) {
                        val parts = line.removePrefix("NV|").split(",").map { it.trim() }
                        if (parts.size >= 5) {
                            gpus.add(
                                GpuVitals(
                                    vendor = "NVIDIA",
                                    name = parts[0],
                                    utilPct = parts[1].toIntOrNull(),
                                    vramUsedMb = parts[2].toIntOrNull(),
                                    vramTotalMb = parts[3].toIntOrNull(),
                                    tempC = parts[4].toIntOrNull(),
                                )
                            )
                        }
                    } else if (line.startsWith("AMD_DRM|")) {
                        val parts = line.removePrefix("AMD_DRM|").split("|").map { it.trim() }
                        if (parts.size >= 6) {
                            gpus.add(
                                GpuVitals(
                                    vendor = "AMD",
                                    name = parts[1].ifBlank { "AMD Radeon (${parts[0]})" },
                                    utilPct = parts[2].toIntOrNull(),
                                    vramUsedMb = parts[3].toIntOrNull(),
                                    vramTotalMb = parts[4].toIntOrNull(),
                                    tempC = parts[5].toIntOrNull(),
                                )
                            )
                        }
                    } else if (line.startsWith("AMD|") && !line.contains("device", ignoreCase = true)) {
                        // Only add rocm-smi fallback if DRM sysfs didn't already capture structured AMD telemetry
                        if (gpus.none { it.vendor == "AMD" }) {
                            val payload = line.removePrefix("AMD|").trim()
                            if (payload.isNotBlank()) {
                                val cols = payload.split(",").map { it.trim() }
                                val numbers = cols.mapNotNull { it.removeSuffix("%").removeSuffix("C").toDoubleOrNull() }
                                val tempGuess = numbers.firstOrNull { it in 20.0..115.0 }?.toInt()
                                val utilGuess = cols.drop(1).mapNotNull { it.removeSuffix("%").toIntOrNull() }
                                    .firstOrNull { it in 0..100 && it != tempGuess }
                                gpus.add(
                                    GpuVitals(
                                        vendor = "AMD",
                                        name = "AMD Radeon GPU (${cols.firstOrNull().orEmpty().ifBlank { "card0" }})",
                                        utilPct = utilGuess,
                                        vramUsedMb = null,
                                        vramTotalMb = null,
                                        tempC = tempGuess,
                                    )
                                )
                            }
                        }
                    }
                }
                "TEMP" -> {
                    val rawTemp = line.toIntOrNull()
                    if (rawTemp != null && rawTemp > 0) {
                        cpuTempC = if (rawTemp > 1000) rawTemp / 1000 else rawTemp
                    }
                }
                "SVC" -> {
                    if (line.startsWith("SVC|")) {
                        val parts = line.split("|")
                        if (parts.size >= 3) {
                            val svcName = parts[1].trim()
                            val state = parts[2].trim().ifBlank { "unknown" }
                            val healthy = state.equals("active", ignoreCase = true) ||
                                state.startsWith("run", ignoreCase = true)
                            services.add(ServiceStatus(svcName, state, healthy))
                        }
                    }
                }
            }
        }
        return NodeDeepVitals(
            node = node,
            isOnline = true,
            gpus = gpus,
            services = services,
            cpuTempC = cpuTempC,
        )
    }

    /** Restarts a systemd or runit service on [node]. Caller MUST gate behind BiometricGate! */
    suspend fun restartService(
        context: Context,
        node: FleetNode,
        serviceName: String,
        username: String,
        password: String?,
        privateKey: String?,
        port: Int,
    ): FleetCommandResult {
        val safeSvc = serviceName.replace(Regex("[^a-zA-Z0-9._@-]"), "")
        val cmd = "if command -v systemctl >/dev/null 2>&1; then sudo systemctl restart $safeSvc && systemctl is-active $safeSvc; else sudo sv restart $safeSvc; fi"
        return FleetControlPlane.executeCommand(
            context = context,
            node = node,
            command = cmd,
            username = username,
            password = password,
            privateKey = privateKey,
            port = port,
        )
    }

    /** Tails the last [lines] of logs for [serviceName] on [node]. */
    suspend fun tailServiceLogs(
        context: Context,
        node: FleetNode,
        serviceName: String,
        lines: Int = 40,
        username: String,
        password: String?,
        privateKey: String?,
        port: Int,
    ): FleetCommandResult {
        val safeSvc = serviceName.replace(Regex("[^a-zA-Z0-9._@-]"), "")
        val safeLines = lines.coerceIn(10, 120)
        val cmd = "if command -v journalctl >/dev/null 2>&1; then journalctl -u $safeSvc -n $safeLines --no-pager 2>&1; else tail -n $safeLines /var/log/$safeSvc/* 2>&1 || true; fi"
        return FleetControlPlane.executeCommand(
            context = context,
            node = node,
            command = cmd,
            username = username,
            password = password,
            privateKey = privateKey,
            port = port,
        )
    }

    /**
     * Multi-Node Parallel Broadcast: runs [command] across [nodes] concurrently with bounded
     * concurrency and returns unified per-node pass/fail results.
     */
    suspend fun broadcastCommand(
        context: Context,
        nodes: List<FleetNode>,
        command: String,
        nodeAccounts: Map<String, String>,
        fallbackPassword: String?,
        privateKey: String?,
        port: Int,
        maxConcurrency: Int = 6,
    ): List<BroadcastNodeResult> = withContext(Dispatchers.IO) {
        val blocked = FleetCommandGuard.checkBlocked(command)
        if (blocked != null) {
            return@withContext nodes.map { node ->
                BroadcastNodeResult(
                    node = node,
                    isOnline = false,
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    durationMs = 0L,
                    error = blocked,
                )
            }
        }
        val sem = Semaphore(maxConcurrency.coerceIn(1, 10))
        coroutineScope {
            nodes.map { node ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val acct = nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, fallbackPassword)
                        val res = FleetControlPlane.executeCommand(
                            context = context,
                            node = node,
                            command = command,
                            username = acct,
                            password = pass,
                            privateKey = privateKey,
                            port = port,
                        )
                        BroadcastNodeResult(
                            node = node,
                            isOnline = res.isOnline,
                            exitCode = res.exitCode,
                            stdout = res.stdout,
                            stderr = res.stderr,
                            durationMs = res.durationMs,
                            error = res.error ?: res.blockedReason,
                        )
                    }
                }
            }.awaitAll()
        }
    }
}
