package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.data.FleetNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Result of probing a fleet node over Tailnet.
 */
data class FleetTelemetry(
    val node: FleetNode,
    val isOnline: Boolean,
    val latencyMs: Long,
    val uptime: String = "",
    val loadAvg: String = "",
    val load1: Double = 0.0,
    val memUsedMb: Long = 0L,
    val memTotalMb: Long = 0L,
    val memPct: Int = 0,
    val diskUsed: String = "",
    val diskTotal: String = "",
    val diskPct: Int = 0,
    val error: String? = null,
    val authRequired: Boolean = false,
    val hostKeyChanged: Boolean = false,
    val osInfo: String = "",
    val kex: String = "",
    val pqcTier: String = "",
    val serverVersion: String = "",
    val port: Int = 22,
    val sshUser: String = "",
    val rawOutput: String = ""
)

/**
 * Embedded SSH client for querying Headscale / Tailscale nodes safely (read-only diagnostics).
 */
object FleetSshClient {

    private const val SOCKET_TIMEOUT_MS = 3000
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun probe(
        node: FleetNode,
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        context: Context? = null,
        sshTimeoutMs: Int = FleetSsh.CONNECT_TIMEOUT_MS,
    ): FleetTelemetry = withContext(Dispatchers.IO) {
        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext FleetTelemetry(
                node = node,
                isOnline = false,
                latencyMs = 0L,
                error = "Security Policy Violation: ${node.ip} is outside Tailnet address space"
            )
        }

        // 1. Fast TCP pre-flight
        val started = System.currentTimeMillis()
        val tcpOk = FleetSsh.tcpReachable(node.ip, port, SOCKET_TIMEOUT_MS)
        val latencyMs = System.currentTimeMillis() - started
        if (!tcpOk) {
            return@withContext FleetTelemetry(
                node = node,
                isOnline = false,
                latencyMs = latencyMs,
                error = "Host unreachable on Tailnet (port $port timed out after ${latencyMs}ms)"
            )
        }

        // 2. Resolve Mimi's private key: explicit -> on-device file
        val effectiveKey = privateKey?.trim().orEmpty().ifBlank {
            FleetKeyManager.readExistingPrivateKey(context)
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val authMode = when {
            effectiveKey.isNotBlank() -> "key"
            !password.isNullOrBlank() -> "pass"
            else -> "none"
        }
        try {
            // Portable cross-distro diagnostic query: works across Void Linux (runit), Fedora/Bazzite (ostree), Armbian, Debian, Arch
            val cmd = "(uptime -p 2>/dev/null || uptime 2>/dev/null); echo '___DIV___'; " +
                "cat /proc/loadavg 2>/dev/null; echo '___DIV___'; " +
                "(free -m 2>/dev/null || cat /proc/meminfo 2>/dev/null); echo '___DIV___'; " +
                "(df -Ph /var / 2>/dev/null || df -Pk /var / 2>/dev/null || df -h / 2>/dev/null); echo '___DIV___'; " +
                "cat /etc/os-release 2>/dev/null | grep -E '^(PRETTY_NAME|NAME|ID)=' | head -n 3"

            val (raw, crypto) = FleetSshPool.withSession(
                node = node,
                user = user,
                port = port,
                authMode = authMode,
                connector = {
                    if (effectiveKey.isNotBlank()) {
                        runCatching {
                            FleetSsh.openSession(node, user, port, password = null, privateKey = effectiveKey, timeoutMs = sshTimeoutMs).also {
                                bgScope.launch {
                                    runCatching { com.chirasu.mimiai.AppGraph.preferences.setFleetNodeKeyed(node.hostname, true) }
                                }
                            }
                        }.getOrElse { e ->
                            if (!password.isNullOrBlank() && FleetSsh.isAuthFailure(e)) {
                                FleetSsh.openSession(node, user, port, password = password, privateKey = null, timeoutMs = sshTimeoutMs)
                            } else {
                                throw e
                            }
                        }
                    } else {
                        FleetSsh.openSession(node, user, port, password = password, privateKey = null, timeoutMs = sshTimeoutMs)
                    }
                },
            ) { session, cryptoInfo ->
                val (stdout, _) = FleetSsh.exec(session, cmd, timeoutMs = sshTimeoutMs)
                stdout to cryptoInfo
            }
            parseTelemetry(node, latencyMs, raw, crypto, port, user)
        } catch (e: Exception) {
            val hkChanged = FleetSsh.isHostKeyMismatch(e)
            val auth = FleetSsh.isAuthFailure(e)
            FleetTelemetry(
                node = node,
                isOnline = true,
                latencyMs = latencyMs,
                authRequired = auth,
                hostKeyChanged = hkChanged,
                port = port,
                sshUser = user,
                error = if (auth) "Port $port listening. ${FleetSsh.describe(e, user)}"
                        else if (hkChanged) FleetSsh.describe(e, user)
                        else "SSH probe error: ${FleetSsh.describe(e, user)}",
                uptime = "Host Online (${latencyMs}ms)"
            )
        }
    }


    private fun parseTelemetry(
        node: FleetNode,
        latencyMs: Long,
        raw: String,
        crypto: SshCryptoInfo = SshCryptoInfo(),
        port: Int = 22,
        sshUser: String = node.defaultUser,
    ): FleetTelemetry {
        val sections = raw.split("___DIV___").map { it.trim() }

        val upRaw = sections.getOrNull(0)?.lines()?.firstOrNull()?.trim().orEmpty()
        var uptime = when {
            upRaw.startsWith("up ", ignoreCase = true) -> upRaw
            upRaw.contains(" up ") -> {
                // POSIX standard uptime line: " 23:01:17 up 14 days,  3:12,  2 users..."
                val afterUp = upRaw.substringAfter(" up ")
                val clean = afterUp.substringBefore(",  ").substringBefore(", ").trim()
                "up $clean"
            }
            else -> upRaw.ifBlank { "Active" }
        }

        var loadAvg = ""
        var load1 = 0.0
        val loadRaw = sections.getOrNull(1).orEmpty()
        val loadParts = loadRaw.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (loadParts.size >= 3) {
            load1 = loadParts[0].toDoubleOrNull() ?: 0.0
            val load5 = loadParts[1]
            val load15 = loadParts[2]
            loadAvg = "${loadParts[0]}, $load5, $load15"
        }

        var memTotal = 0L
        var memUsed = 0L
        var memPct = 0
        val memRaw = sections.getOrNull(2).orEmpty()
        for (line in memRaw.lines()) {
            if (line.trim().startsWith("Mem:")) {
                val tokens = line.split(Regex("\\s+")).filter { it.isNotBlank() }
                if (tokens.size >= 3) {
                    memTotal = tokens[1].toLongOrNull() ?: 0L
                    memUsed = tokens[2].toLongOrNull() ?: 0L
                    if (memTotal > 0L) {
                        memPct = ((memUsed * 100) / memTotal).toInt()
                    }
                }
                break
            }
        }
        // Fallback for minimal busybox/musl (e.g. Void Linux) where free -m is missing or non-standard: read /proc/meminfo
        if (memTotal == 0L) {
            var kbTotal = 0L
            var kbAvail = 0L
            for (line in memRaw.lines()) {
                val t = line.trim()
                if (t.startsWith("MemTotal:")) {
                    kbTotal = t.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: 0L
                } else if (t.startsWith("MemAvailable:")) {
                    kbAvail = t.split(Regex("\\s+")).getOrNull(1)?.toLongOrNull() ?: 0L
                }
            }
            if (kbTotal > 0L) {
                memTotal = kbTotal / 1024L
                val availMb = kbAvail / 1024L
                memUsed = (memTotal - availMb).coerceAtLeast(0L)
                memPct = ((memUsed * 100) / memTotal).toInt()
            }
        }

        var diskTotal = ""
        var diskUsed = ""
        var diskPct = 0
        val diskRaw = sections.getOrNull(3).orEmpty()
        val diskLines = diskRaw.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("Filesystem", ignoreCase = true) }
        if (diskLines.isNotEmpty()) {
            // Prefer real writable disk lines over Bazzite/ostree composefs or read-only overlay mounts
            val chosenLine = diskLines.firstOrNull { line ->
                val fs = line.substringBefore(' ').lowercase()
                fs != "composefs" && fs != "overlay" && fs != "tmpfs" && fs != "devtmpfs" && fs != "efivarfs"
            } ?: diskLines.first()
            val tokens = chosenLine.split(Regex("\\s+")).filter { it.isNotBlank() }
            val pctIdx = tokens.indexOfFirst { it.endsWith("%") }
            if (pctIdx >= 3) {
                diskTotal = tokens[pctIdx - 3]
                diskUsed = tokens[pctIdx - 2]
                diskPct = tokens[pctIdx].removeSuffix("%").toIntOrNull() ?: 0
            } else if (tokens.size >= 5) {
                diskTotal = tokens[1]
                diskUsed = tokens[2]
                diskPct = tokens[4].removeSuffix("%").toIntOrNull() ?: 0
            }
        }

        val osRaw = sections.getOrNull(4).orEmpty()
        val osInfo = parseOsRelease(osRaw)
        com.chirasu.mimiai.data.FleetRegistry.recordDetectedOs(node.hostname, osInfo)

        return FleetTelemetry(
            node = node,
            isOnline = true,
            latencyMs = latencyMs,
            uptime = uptime,
            loadAvg = loadAvg,
            load1 = load1,
            memUsedMb = memUsed,
            memTotalMb = memTotal,
            memPct = memPct,
            diskUsed = diskUsed,
            diskTotal = diskTotal,
            diskPct = diskPct,
            osInfo = osInfo,
            kex = crypto.kex,
            pqcTier = crypto.pqcTier,
            serverVersion = crypto.serverVersion,
            port = port,
            sshUser = sshUser,
            rawOutput = raw
        )
    }

    /** Extracts clean human-readable distribution name (e.g. "Void Linux", "Bazzite", "Fedora 41", "Armbian"). */
    fun parseOsRelease(raw: String): String {
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("PRETTY_NAME=")) {
                val clean = trimmed.removePrefix("PRETTY_NAME=")
                    .trim('"', '\'')
                    .replace(Regex("\\(.*?\\)"), "") // remove parenthetical like (Workstation Edition)
                    .trim()
                if (clean.isNotBlank()) return clean
            }
        }
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("NAME=")) {
                val clean = trimmed.removePrefix("NAME=").trim('"', '\'')
                if (clean.isNotBlank()) return clean
            }
            if (trimmed.startsWith("ID=")) {
                val clean = trimmed.removePrefix("ID=").trim('"', '\'').replaceFirstChar { it.uppercase() }
                if (clean.isNotBlank()) return clean
            }
        }
        return "Linux"
    }
}
