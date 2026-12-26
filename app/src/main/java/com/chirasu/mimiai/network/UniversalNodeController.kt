package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Base64
import java.util.Locale
import java.util.Vector
import java.util.concurrent.TimeUnit

/**
 * Pillar 4 (100% Fallback-Ready): Universal Workstation, Interactive PTY, SFTP & Container Controller.
 *
 * Every subsystem degrades gracefully across 2–4 fallback tiers so missing daemons, disabled SSH
 * subsystems, `PermitTTY no` bastions, or closed Windows OpenSSH ports NEVER break fleet operations:
 *
 * 1. **Workstation & Dual-GPU Control (`demo-gpu-win` `100.64.99.24` & `demo-gpu-02` `100.64.99.26`)**:
 *    `OpenSSH :22 (Linux/Windows auto-detect)` -> `WSL2 / Alt SSH :2222` -> `HTTP Inference API (/health, /props, /v1/models)`.
 * 2. **Interactive PQC Terminal**:
 *    `JSch ChannelShell (xterm-256color PTY)` -> `Stateful ChannelExec Pseudo-Shell (tracks cwd)`.
 * 3. **Remote File & Config Manager**:
 *    `JSch ChannelSftp` -> `Chunked Base64 POSIX sh over ChannelExec` (works without sftp-server!).
 * 4. **Container & Compose Orchestrator**:
 *    `docker` / `docker compose` -> `podman` -> `nerdctl` -> `systemd / runit services summary`.
 */
object UniversalNodeController {

    enum class TransportTier(val badge: String) {
        SSH_PRIMARY("SSH Primary (:22)"),
        SSH_WSL_ALT("SSH Alt/WSL (:2222)"),
        HTTP_INFERENCE_FALLBACK("HTTP API Fallback"),
        OFFLINE("Offline"),
    }

    enum class TerminalMode(val badge: String) {
        PTY_SHELL("Live PTY (ChannelShell)"),
        STATEFUL_EXEC_FALLBACK("Stateful Exec Fallback"),
    }

    enum class FileTransportMode(val badge: String) {
        NATIVE_SFTP("Native SFTP"),
        BASE64_EXEC_FALLBACK("POSIX Base64 Fallback"),
    }

    data class WorkstationStatus(
        val hostname: String,
        val ip: String,
        val online: Boolean,
        val tier: TransportTier,
        val osDetected: String = "",
        val gpuSummary: String = "",
        val activeModel: String = "",
        val contextTokens: Int? = null,
        val uptimeAndMem: String = "",
        val detail: String = "",
    )

    data class RemoteFileEntry(
        val name: String,
        val fullPath: String,
        val isDirectory: Boolean,
        val sizeBytes: Long = 0L,
        val permissions: String = "",
    )

    data class RemoteDirListing(
        val ok: Boolean,
        val path: String,
        val mode: FileTransportMode,
        val entries: List<RemoteFileEntry> = emptyList(),
        val error: String? = null,
    )

    data class ContainerSummary(
        val runtime: String, // "docker", "podman", "nerdctl", or "systemd-fallback"
        val items: List<ContainerItem>,
        val note: String = "",
    )

    data class ContainerItem(
        val id: String,
        val name: String,
        val image: String,
        val status: String,
        val healthy: Boolean,
    )

    private val ANSI_ESCAPE_REGEX = Regex("\u001B\\[[;?0-9]*[a-zA-Z]|\u001B\\][^\\u0007]*\\u0007|\r")

    /** Pure-Kotlin ANSI escape stripper so PTY streams render cleanly in mobile Compose views. */
    fun stripAnsi(raw: String): String =
        raw.replace(ANSI_ESCAPE_REGEX, "")

    /** Resolves any Linux FleetNode OR GPU Workstation (`demo-gpu-win`, `demo-gpu-02`) by hostname or IP. */
    fun resolveAnyNode(hostOrIp: String, accounts: Map<String, String> = emptyMap()): FleetNode {
        FleetRegistry.byHostname(hostOrIp)?.let { return it }
        FleetRegistry.ALL_NODES.firstOrNull { it.ip == hostOrIp }?.let { return it }
        return when (hostOrIp.trim().lowercase(Locale.US)) {
            "demo-gpu-win", "100.64.99.24" -> FleetNode(
                hostname = "demo-gpu-win",
                ip = "100.64.99.24",
                os = "Windows",
                residentPersonas = listOf("Yui"),
                defaultUser = accounts["demo-gpu-win"] ?: "operator",
                description = "GTX 1080 Ti Workstation (:8081)",
                tags = setOf("ai", "gpu", "workstation"),
            )
            "demo-gpu-02", "100.64.99.26" -> FleetNode(
                hostname = "demo-gpu-02",
                ip = "100.64.99.26",
                os = "Workstation",
                residentPersonas = listOf("Tessa"),
                defaultUser = accounts["demo-gpu-02"] ?: "tessa",
                description = "W5500 + RX 470 16GB Dual-GPU (:8080)",
                tags = setOf("ai", "gpu", "workstation"),
            )
            else -> FleetNode(
                hostname = hostOrIp,
                ip = hostOrIp,
                os = "Linux",
                residentPersonas = emptyList(),
                defaultUser = accounts[hostOrIp] ?: "meshadmin",
            )
        }
    }

    // ─── 1. 3-Tier Fallback-Ready Workstation Probe (demo-gpu-win & demo-gpu-02) ───

    suspend fun inspectWorkstationWithFallback(
        context: Context,
        hostname: String,
    ): WorkstationStatus = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val primarySshPort = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val node = resolveAnyNode(hostname, accounts)
        val aiPort = when (node.ip) {
            "100.64.99.24" -> 8081
            "100.64.99.26" -> 8080
            "100.64.99.17" -> 8081
            "100.64.99.7" -> 8211
            else -> 8080
        }
        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim()
            .ifBlank { FleetKeyManager.readExistingPrivateKey(context) }
            .takeIf { it.isNotBlank() }

        // Tier 1 & Tier 2: Try Primary SSH (:22 / configured) -> WSL2/Alt SSH (:2222)
        val sshPortsToTry = listOf(primarySshPort to TransportTier.SSH_PRIMARY, 2222 to TransportTier.SSH_WSL_ALT).distinctBy { it.first }
        for ((candPort, tier) in sshPortsToTry) {
            if (!FleetSsh.tcpReachable(node.ip, candPort, timeoutMs = 1800)) continue
            // Universal polyglot probe: works on Linux sh/bash AND Windows cmd/PowerShell OpenSSH!
            val polyCmd = if (node.hostname == "demo-gpu-win") {
                "powershell -NoProfile -Command \"\$os=Get-CimInstance Win32_OperatingSystem; \$up=(Get-Date)-\$os.LastBootUpTime; Write-Output ('OS=Windows ' + \$os.Caption); Write-Output ('UP='+\$up.Days+'d'+\$up.Hours+'h RAM='+[int]((\$os.TotalVisibleMemorySize-\$os.FreePhysicalMemory)/1024)+'/'+[int](\$os.TotalVisibleMemorySize/1024)+'MB'); nvidia-smi --query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu --format=csv,noheader 2>\$null; Get-CimInstance Win32_VideoController | Select-Object -ExpandProperty Name\""
            } else {
                "uname -sr 2>/dev/null && (uptime -p 2>/dev/null || uptime) && free -m 2>/dev/null | awk 'NR==2{print \"RAM=\"\$3\"/\"\$2\"MB\"}' && (nvidia-smi --query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu --format=csv,noheader 2>/dev/null || lspci 2>/dev/null | grep -iE 'VGA|Display|3D' || true)"
            }
            val res = runCatching {
                FleetControlPlane.executeCommand(context, node, polyCmd, user, pass, key, candPort)
            }.getOrNull()
            if (res != null && res.isOnline && res.exitCode == 0 && res.stdout.isNotBlank()) {
                val httpMeta = probeHttpInferenceFallback(node.ip, aiPort)
                val lines = res.stdout.lines().map { it.trim() }.filter { it.isNotBlank() }
                return@withContext WorkstationStatus(
                    hostname = node.hostname,
                    ip = node.ip,
                    online = true,
                    tier = tier,
                    osDetected = lines.firstOrNull().orEmpty(),
                    uptimeAndMem = lines.drop(1).take(2).joinToString(" • "),
                    gpuSummary = lines.drop(2).joinToString(" | ").take(220),
                    activeModel = httpMeta.first,
                    contextTokens = httpMeta.second,
                    detail = "${tier.badge} active" + (if (httpMeta.first.isNotBlank()) " • serving ${httpMeta.first}" else ""),
                )
            }
        }

        // Tier 3: Graceful HTTP Inference API Fallback (:8081 / :8080 /v1/models + /props + /health)
        if (FleetSsh.tcpReachable(node.ip, aiPort, timeoutMs = 1800)) {
            val (servedModel, ctxTokens, httpNote) = probeHttpInferenceFallback(node.ip, aiPort)
            return@withContext WorkstationStatus(
                hostname = node.hostname,
                ip = node.ip,
                online = true,
                tier = TransportTier.HTTP_INFERENCE_FALLBACK,
                osDetected = node.os,
                gpuSummary = if (node.ip == "100.64.99.26") "W5500 (8GB) + RX 470 (8GB) = 16GB Dual-GPU" else "GTX 1080 Ti (11GB)",
                activeModel = servedModel,
                contextTokens = ctxTokens,
                detail = "HTTP :$aiPort ONLINE ($httpNote) — SSH closed; degraded cleanly to HTTP telemetry",
            )
        }

        WorkstationStatus(
            hostname = node.hostname,
            ip = node.ip,
            online = false,
            tier = TransportTier.OFFLINE,
            detail = "Offline on SSH (:$primarySshPort/:2222) & HTTP (:$aiPort) — use Wake-on-LAN to power on",
        )
    }

    private fun probeHttpInferenceFallback(ip: String, port: Int): Triple<String, Int?, String> {
        val fast = AppGraph.http.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
        var model = ""
        var ctx: Int? = null
        var status = "healthy"
        runCatching {
            fast.newCall(Request.Builder().url("http://$ip:$port/v1/models").get().build()).execute().use { r ->
                if (r.isSuccessful) {
                    val data = JSONObject(r.body?.string().orEmpty()).optJSONArray("data")
                    if (data != null && data.length() > 0) {
                        model = data.getJSONObject(0).optString("id")
                    }
                }
            }
        }
        runCatching {
            fast.newCall(Request.Builder().url("http://$ip:$port/props").get().build()).execute().use { r ->
                if (r.isSuccessful) {
                    val obj = JSONObject(r.body?.string().orEmpty())
                    ctx = obj.optJSONObject("default_generation_settings")?.optInt("n_ctx", 0)?.takeIf { it > 0 }
                        ?: obj.optInt("n_ctx", 0).takeIf { it > 0 }
                }
            }
        }
        if (model.isBlank()) {
            runCatching {
                fast.newCall(Request.Builder().url("http://$ip:$port/health").get().build()).execute().use { r ->
                    status = "HTTP ${r.code}"
                }
            }
        }
        return Triple(model, ctx, if (ctx != null) "${ctx} ctx" else status)
    }

    // ─── 2. Interactive PQC Terminal Session (PTY ChannelShell -> Stateful ChannelExec Fallback) ───

    class InteractiveTerminalSession(
        private val context: Context,
        val node: FleetNode,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var session: Session? = null
        private var shellChannel: ChannelShell? = null
        private var shellStdin: OutputStream? = null
        private var readerJob: Job? = null

        private var sshUser: String = node.defaultUser
        private var sshPass: String? = null
        private var sshKey: String? = null
        private var sshPort: Int = 22
        private var statefulCwd: String = "~"

        private val _mode = MutableStateFlow(TerminalMode.PTY_SHELL)
        val mode: StateFlow<TerminalMode> = _mode.asStateFlow()

        private val _transcript = MutableStateFlow("")
        val transcript: StateFlow<String> = _transcript.asStateFlow()

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()

        suspend fun connect(): Result<TerminalMode> = withContext(Dispatchers.IO) {
            disconnect()
            val prefs = AppGraph.preferences
            sshPort = prefs.fleetSshPort.first()
            val accounts = prefs.fleetNodeAccounts.first()
            sshUser = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
            sshPass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
            sshKey = prefs.fleetSshKey.first().trim()
                .ifBlank { FleetKeyManager.readExistingPrivateKey(context) }
                .takeIf { it.isNotBlank() }

            val s = try {
                FleetSsh.openSession(node, sshUser, sshPort, password = if (sshKey == null) sshPass else null, privateKey = sshKey, timeoutMs = 8_000)
            } catch (e: Exception) {
                if (sshKey != null && !sshPass.isNullOrBlank() && FleetSsh.isAuthFailure(e)) {
                    runCatching { FleetSsh.openSession(node, sshUser, sshPort, password = sshPass, privateKey = null, timeoutMs = 8_000) }
                        .getOrElse { return@withContext Result.failure(it) }
                } else {
                    return@withContext Result.failure(e)
                }
            }
            session = s
            val crypto = FleetSsh.lastCryptoFor(node.hostname)

            // Tier 1: Attempt real PTY ChannelShell
            val ptyOpened = runCatching {
                val ch = s.openChannel("shell") as ChannelShell
                ch.setPty(true)
                ch.setPtyType("xterm-256color", 100, 32, 800, 600)
                val input = ch.inputStream
                shellStdin = ch.outputStream
                ch.connect(5_000)
                shellChannel = ch
                _mode.value = TerminalMode.PTY_SHELL
                _connected.value = true
                appendOutput(" Connected to ${sshUser}@${node.hostname} [${crypto?.shortBadge ?: "SSH"} • Live PTY]\n")
                readerJob = scope.launch {
                    val buf = ByteArray(4096)
                    runCatching {
                        while (isActive && ch.isConnected) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            appendOutput(stripAnsi(String(buf, 0, n, Charsets.UTF_8)))
                        }
                    }
                    _connected.value = false
                }
                true
            }.getOrDefault(false)

            if (ptyOpened) return@withContext Result.success(TerminalMode.PTY_SHELL)

            // Tier 2 Fallback: Host denied PTY/shell (`PermitTTY no` or container) -> Stateful ChannelExec!
            _mode.value = TerminalMode.STATEFUL_EXEC_FALLBACK
            _connected.value = true
            val (_, initOut) = runCatching { FleetSsh.exec(s, "pwd", timeoutMs = 4_000) }.getOrDefault("" to "")
            if (initOut.isBlank()) {
                val pwd = runCatching { FleetSsh.exec(s, "pwd", timeoutMs = 4_000).first }.getOrDefault("~")
                if (pwd.isNotBlank()) statefulCwd = pwd.lines().last().trim()
            }
            appendOutput("⚡ Connected to ${sshUser}@${node.hostname} [PTY denied by host -> Stateful Exec Fallback active in $statefulCwd]\n")
            Result.success(TerminalMode.STATEFUL_EXEC_FALLBACK)
        }

        suspend fun sendCommand(rawCommand: String) = withContext(Dispatchers.IO) {
            val blocked = FleetCommandGuard.checkBlocked(rawCommand)
            if (blocked != null) {
                appendOutput("\n[BLOCKED] $blocked\n")
                return@withContext
            }
            if (_mode.value == TerminalMode.PTY_SHELL && shellChannel?.isConnected == true && shellStdin != null) {
                runCatching {
                    shellStdin?.write((rawCommand + "\n").toByteArray(Charsets.UTF_8))
                    shellStdin?.flush()
                }.onFailure {
                    // Seamless mid-session degradation if PTY stream drops!
                    _mode.value = TerminalMode.STATEFUL_EXEC_FALLBACK
                    execStatefulFallback(rawCommand)
                }
            } else {
                execStatefulFallback(rawCommand)
            }
        }

        suspend fun sendCtrlC() = withContext(Dispatchers.IO) {
            if (_mode.value == TerminalMode.PTY_SHELL && shellChannel?.isConnected == true) {
                runCatching {
                    shellStdin?.write(byteArrayOf(3)) // ETX (Ctrl+C)
                    shellStdin?.flush()
                }
            }
        }

        private suspend fun execStatefulFallback(cmd: String) {
            appendOutput("\n$statefulCwd $ $cmd\n")
            val safeCwd = statefulCwd.replace("'", "'\\''")
            val wrapped = if (statefulCwd == "~") {
                "$cmd; printf '\\n__MIMI_CWD__:%s\\n' \"\$(pwd 2>/dev/null || echo ~)\""
            } else {
                "cd '$safeCwd' 2>/dev/null; $cmd; printf '\\n__MIMI_CWD__:%s\\n' \"\$(pwd 2>/dev/null || echo '$safeCwd')\""
            }
            val res = FleetControlPlane.executeCommand(
                context = context,
                node = node,
                command = wrapped,
                username = sshUser,
                password = sshPass,
                privateKey = sshKey,
                port = sshPort,
            )
            val markerIdx = res.stdout.lastIndexOf("__MIMI_CWD__:")
            val cleanStdout = if (markerIdx >= 0) {
                val nextCwd = res.stdout.substring(markerIdx + "__MIMI_CWD__:".length).lineSequence().firstOrNull()?.trim().orEmpty()
                if (nextCwd.isNotBlank()) statefulCwd = nextCwd
                res.stdout.substring(0, markerIdx).trimEnd()
            } else {
                res.stdout
            }
            if (cleanStdout.isNotBlank()) appendOutput(stripAnsi(cleanStdout) + "\n")
            if (res.stderr.isNotBlank()) appendOutput("[stderr] " + stripAnsi(res.stderr) + "\n")
            if (!res.error.isNullOrBlank()) appendOutput("[error] ${res.error}\n")
        }

        private fun appendOutput(chunk: String) {
            val combined = (_transcript.value + chunk)
            _transcript.value = if (combined.length > 24_000) combined.takeLast(24_000) else combined
        }

        fun disconnect() {
            readerJob?.cancel()
            readerJob = null
            runCatching { shellChannel?.disconnect() }
            runCatching { session?.disconnect() }
            shellChannel = null
            shellStdin = null
            session = null
            _connected.value = false
        }
    }

    // ─── 3. SFTP File & Config Manager (ChannelSftp -> POSIX Base64 ChannelExec Fallback) ───

    suspend fun listRemoteDirectory(
        context: Context,
        node: FleetNode,
        remotePath: String = ".",
    ): RemoteDirListing = withContext(Dispatchers.IO) {
        val (s, user, pass, key, port) = openNodeSessionOrParams(context, node)
        if (s != null) {
            try {
                // Tier 1: Native ChannelSftp
                val sftpAttempt = runCatching {
                    val sftp = s.openChannel("sftp") as ChannelSftp
                    sftp.connect(5_000)
                    try {
                        val resolved = if (remotePath == "." || remotePath == "~") sftp.pwd() else remotePath
                        @Suppress("UNCHECKED_CAST")
                        val vec = sftp.ls(resolved) as Vector<ChannelSftp.LsEntry>
                        val items = vec.mapNotNull { entry ->
                            val fn = entry.filename
                            if (fn == "." || fn == "..") return@mapNotNull null
                            val full = if (resolved == "/") "/$fn" else "${resolved.trimEnd('/')}/$fn"
                            RemoteFileEntry(
                                name = fn,
                                fullPath = full,
                                isDirectory = entry.attrs.isDir,
                                sizeBytes = entry.attrs.size,
                                permissions = entry.attrs.permissionsString.orEmpty(),
                            )
                        }.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
                        RemoteDirListing(ok = true, path = resolved, mode = FileTransportMode.NATIVE_SFTP, entries = items)
                    } finally {
                        runCatching { sftp.disconnect() }
                    }
                }.getOrNull()
                if (sftpAttempt != null) return@withContext sftpAttempt
            } finally {
                runCatching { s.disconnect() }
            }
        }

        // Tier 2 Fallback: POSIX `ls -la` over ChannelExec when `Subsystem sftp` is missing!
        val targetArg = if (remotePath == "." || remotePath == "~") "\$HOME" else "'${remotePath.replace("'", "'\\''")}'"
        val script = "cd $targetArg 2>/dev/null && pwd && echo '===LS===' && ls -la 2>/dev/null"
        val res = FleetControlPlane.executeCommand(context, node, script, user, pass, key, port)
        if (!res.isOnline || !res.stdout.contains("===LS===")) {
            return@withContext RemoteDirListing(
                ok = false,
                path = remotePath,
                mode = FileTransportMode.BASE64_EXEC_FALLBACK,
                error = res.error ?: res.stderr.ifBlank { "Cannot access directory '$remotePath'" },
            )
        }
        parsePosixLsFallback(res.stdout, remotePath)
    }

    /** Pure-Kotlin parser for `ls -la` POSIX fallback output (unit-testable). */
    fun parsePosixLsFallback(stdout: String, fallbackPath: String): RemoteDirListing {
        val parts = stdout.split("===LS===", limit = 2)
        val resolved = parts.firstOrNull()?.trim()?.lines()?.lastOrNull()?.trim().orEmpty().ifBlank { fallbackPath }
        val body = parts.getOrNull(1).orEmpty()
        val entries = body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("total ") }
            .mapNotNull { line ->
                val tokens = line.split(Regex("\\s+"), limit = 9)
                if (tokens.size < 9) return@mapNotNull null
                val perms = tokens[0]
                val size = tokens[4].toLongOrNull() ?: 0L
                val rawName = tokens[8].substringBefore(" -> ")
                if (rawName == "." || rawName == "..") return@mapNotNull null
                val isDir = perms.startsWith("d")
                val full = if (resolved == "/") "/$rawName" else "${resolved.trimEnd('/')}/$rawName"
                RemoteFileEntry(rawName, full, isDir, size, perms)
            }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
            .toList()
        return RemoteDirListing(ok = true, path = resolved, mode = FileTransportMode.BASE64_EXEC_FALLBACK, entries = entries)
    }

    suspend fun readRemoteTextFile(
        context: Context,
        node: FleetNode,
        remotePath: String,
        maxBytes: Int = 65_536,
    ): Result<Pair<String, FileTransportMode>> = withContext(Dispatchers.IO) {
        val (s, user, pass, key, port) = openNodeSessionOrParams(context, node)
        if (s != null) {
            try {
                val sftpRead = runCatching {
                    val sftp = s.openChannel("sftp") as ChannelSftp
                    sftp.connect(5_000)
                    try {
                        val out = ByteArrayOutputStream()
                        sftp.get(remotePath).use { input ->
                            val buf = ByteArray(4096)
                            var total = 0
                            while (total < maxBytes) {
                                val r = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                total += r
                            }
                        }
                        out.toString("UTF-8") to FileTransportMode.NATIVE_SFTP
                    } finally {
                        runCatching { sftp.disconnect() }
                    }
                }.getOrNull()
                if (sftpRead != null) return@withContext Result.success(sftpRead)
            } finally {
                runCatching { s.disconnect() }
            }
        }

        // Tier 2 Fallback: Base64 read via ChannelExec (works with sudo and without sftp-server!)
        val safePath = remotePath.replace("'", "'\\''")
        val cmd = "head -c $maxBytes '$safePath' 2>/dev/null | base64 | tr -d '\\n'"
        val res = FleetControlPlane.executeCommand(context, node, cmd, user, pass, key, port)
        if (!res.isOnline || res.exitCode != 0) {
            return@withContext Result.failure(Exception(res.error ?: res.stderr.ifBlank { "Unable to read $remotePath" }))
        }
        val decoded = runCatching { String(Base64.getDecoder().decode(res.stdout.trim()), Charsets.UTF_8) }
            .getOrElse { return@withContext Result.failure(it) }
        Result.success(decoded to FileTransportMode.BASE64_EXEC_FALLBACK)
    }

    /** Writes [content] atomically to [remotePath] (SFTP -> Base64 POSIX fallback). Caller MUST gate via BiometricGate! */
    suspend fun writeRemoteTextFile(
        context: Context,
        node: FleetNode,
        remotePath: String,
        content: String,
    ): Result<FileTransportMode> = withContext(Dispatchers.IO) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val (s, user, pass, key, port) = openNodeSessionOrParams(context, node)
        if (s != null) {
            try {
                val sftpWrite = runCatching {
                    val sftp = s.openChannel("sftp") as ChannelSftp
                    sftp.connect(5_000)
                    try {
                        val tmpPath = "$remotePath.mimi_tmp"
                        sftp.put(ByteArrayInputStream(bytes), tmpPath, ChannelSftp.OVERWRITE)
                        runCatching { sftp.rm(remotePath) }
                        sftp.rename(tmpPath, remotePath)
                        FileTransportMode.NATIVE_SFTP
                    } finally {
                        runCatching { sftp.disconnect() }
                    }
                }.getOrNull()
                if (sftpWrite != null) {
                    FleetControlPlane.recordAudit(node.hostname, "sftp_write", remotePath, 0, "Saved ${bytes.size}B via SFTP")
                    return@withContext Result.success(sftpWrite)
                }
            } finally {
                runCatching { s.disconnect() }
            }
        }

        // Tier 2 Fallback: Atomic Base64 write over ChannelExec
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val safePath = remotePath.replace("'", "'\\''")
        val cmd = "printf '%s' '$b64' | base64 -d > '$safePath.mimi_tmp' && mv -f '$safePath.mimi_tmp' '$safePath' && echo WRITE_OK"
        val res = FleetControlPlane.executeCommand(context, node, cmd, user, pass, key, port)
        val ok = res.isOnline && res.stdout.contains("WRITE_OK")
        FleetControlPlane.recordAudit(node.hostname, "file_write_fallback", remotePath, if (ok) 0 else 1, if (ok) "Saved ${bytes.size}B via Base64 fallback" else res.stderr.take(120))
        if (ok) Result.success(FileTransportMode.BASE64_EXEC_FALLBACK)
        else Result.failure(Exception(res.error ?: res.stderr.ifBlank { "Failed to write $remotePath" }))
    }

    // ─── 4. Container Stack Orchestrator (Docker -> Podman -> nerdctl -> systemd/runit Fallback) ───

    suspend fun inspectContainersWithFallback(
        context: Context,
        node: FleetNode,
    ): ContainerSummary = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val user = prefs.fleetAccountFor(node).first().ifBlank { node.defaultUser }
        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

        val script = """
            if command -v docker >/dev/null 2>&1 && (docker info >/dev/null 2>&1 || sudo -n docker info >/dev/null 2>&1); then
              echo "RUNTIME=docker"
              (docker ps -a --format '{{.ID}}|{{.Names}}|{{.Image}}|{{.Status}}' 2>/dev/null || sudo -n docker ps -a --format '{{.ID}}|{{.Names}}|{{.Image}}|{{.Status}}' 2>/dev/null)
            elif command -v podman >/dev/null 2>&1; then
              echo "RUNTIME=podman"
              podman ps -a --format '{{.ID}}|{{.Names}}|{{.Image}}|{{.Status}}' 2>/dev/null
            elif command -v nerdctl >/dev/null 2>&1; then
              echo "RUNTIME=nerdctl"
              nerdctl ps -a --format '{{.ID}}|{{.Names}}|{{.Image}}|{{.Status}}' 2>/dev/null
            else
              echo "RUNTIME=systemd-fallback"
              if command -v systemctl >/dev/null 2>&1; then
                systemctl list-units --type=service --state=running --no-legend --no-pager 2>/dev/null | head -n 12 | awk '{print "svc|"$1"|systemd|"$3" "$4}'
              elif [ -d /var/service ]; then
                for s in /var/service/*; do [ -e "${'$'}s" ] && echo "runit|$(basename "${'$'}s")|runit|$(sv status "${'$'}s" 2>/dev/null | cut -d';' -f1)"; done
              fi
            fi
        """.trimIndent()

        val res = FleetControlPlane.executeCommand(context, node, script, user, pass, key, port)
        if (!res.isOnline) {
            return@withContext ContainerSummary("offline", emptyList(), res.error ?: "Host unreachable")
        }
        parseContainerProbeOutput(res.stdout)
    }

    /** Pure-Kotlin parser for container & systemd/runit fallback output (unit-testable). */
    fun parseContainerProbeOutput(stdout: String): ContainerSummary {
        var runtime = "systemd-fallback"
        val items = mutableListOf<ContainerItem>()
        stdout.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.forEach { line ->
            if (line.startsWith("RUNTIME=")) {
                runtime = line.removePrefix("RUNTIME=").trim()
                return@forEach
            }
            val cols = line.split("|")
            if (cols.size >= 4) {
                val status = cols[3].trim()
                val healthy = status.startsWith("Up", ignoreCase = true) ||
                    status.contains("active", ignoreCase = true) ||
                    status.startsWith("run:", ignoreCase = true)
                items += ContainerItem(
                    id = cols[0].trim(),
                    name = cols[1].trim(),
                    image = cols[2].trim(),
                    status = status,
                    healthy = healthy,
                )
            }
        }
        val note = if (runtime == "systemd-fallback") {
            "No Docker/Podman runtime on host — showing active systemd/runit services instead."
        } else {
            "${items.size} container(s) via $runtime"
        }
        return ContainerSummary(runtime, items, note)
    }

    suspend fun restartContainerOrService(
        context: Context,
        node: FleetNode,
        runtime: String,
        targetName: String,
    ): FleetCommandResult {
        val safeName = targetName.replace(Regex("[^a-zA-Z0-9._@-]"), "")
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val user = prefs.fleetAccountFor(node).first().ifBlank { node.defaultUser }
        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

        val cmd = when (runtime) {
            "docker" -> "(docker restart $safeName || sudo docker restart $safeName)"
            "podman" -> "podman restart $safeName"
            "nerdctl" -> "sudo nerdctl restart $safeName"
            else -> "if command -v systemctl >/dev/null 2>&1; then sudo systemctl restart $safeName; else sudo sv restart $safeName; fi"
        }
        val res = FleetControlPlane.executeCommand(context, node, cmd, user, pass, key, port)
        FleetControlPlane.recordAudit(node.hostname, "container_restart", "$runtime restart $safeName", res.exitCode, res.stdout.take(80))
        return res
    }

    private data class SessionTuple(
        val session: Session?,
        val user: String,
        val pass: String?,
        val key: String?,
        val port: Int,
    )

    private suspend fun openNodeSessionOrParams(context: Context, node: FleetNode): SessionTuple {
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }
        val s = runCatching {
            FleetSsh.openSession(node, user, port, password = if (key == null) pass else null, privateKey = key, timeoutMs = 6_000)
        }.getOrNull()
        return SessionTuple(s, user, pass, key, port)
    }
}
