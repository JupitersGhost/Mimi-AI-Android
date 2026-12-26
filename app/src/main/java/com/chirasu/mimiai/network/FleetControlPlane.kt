package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.ResidentRegistry
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * High-level Control Plane action requested for one or more Constellation nodes.
 */
sealed class FleetControlIntent {
    abstract val targets: List<FleetNode>
    abstract val actionType: String

    data class ExecCommand(
        override val targets: List<FleetNode>,
        val command: String,
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_EXEC
    }

    data class RebootNode(
        override val targets: List<FleetNode>,
        val force: Boolean = false,
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_REBOOT
    }

    data class ShutdownNode(
        override val targets: List<FleetNode>,
        val force: Boolean = false,
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_SHUTDOWN
    }

    data class CheckUpdates(
        override val targets: List<FleetNode>,
        val allFleet: Boolean = false,
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_UPDATE_CHECK
    }

    data class ApplyUpdates(
        override val targets: List<FleetNode>,
        val force: Boolean = false,
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_UPDATE_APPLY
    }

    data class InstallPackage(
        override val targets: List<FleetNode>,
        val packages: String,
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_INSTALL_PKG
    }

    data class PqcAudit(
        override val targets: List<FleetNode>,
        val allFleet: Boolean = false,
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_PQC_AUDIT
    }

    data class InspectNode(
        override val targets: List<FleetNode>,
        val category: InspectCategory,
        val targetArg: String = "",
    ) : FleetControlIntent() {
        override val actionType: String = category.actionType
    }

    data class InvestigateNode(
        override val targets: List<FleetNode>,
        val query: String,
        val serviceHint: String = "",
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_INVESTIGATE
    }

    data class ResidentDispatch(
        override val targets: List<FleetNode>,
        /** hostname -> ResidentProfile.id (honors explicit resident on multi-resident hosts, else primary). */
        val residentByHost: Map<String, String>,
        val query: String,
        val serviceHint: String = "",
        /** Optional per-host service hints when multiple services are paired with multiple operatives. */
        val serviceByHost: Map<String, String> = emptyMap(),
        val directMode: Boolean = false,
    ) : FleetControlIntent() {
        override val actionType: String = ACTION_RESIDENT_RELAY
    }

    companion object {
        const val ACTION_PROBE = "probe"
        const val ACTION_EXEC = "exec"
        const val ACTION_REBOOT = "reboot"
        const val ACTION_SHUTDOWN = "shutdown"
        const val ACTION_UPDATE_CHECK = "update_check"
        const val ACTION_UPDATE_APPLY = "update_apply"
        const val ACTION_INSTALL_PKG = "install_pkg"
        const val ACTION_PQC_AUDIT = "pqc_audit"
        const val ACTION_INVESTIGATE = "investigate"
        const val ACTION_RESIDENT_RELAY = "resident_relay"
    }
}

/**
 * Result of running a custom command, update operation, or reboot on a fleet node.
 */
data class FleetCommandResult(
    val node: FleetNode,
    val action: String,
    val command: String,
    val isOnline: Boolean,
    val exitCode: Int = -1,
    val stdout: String = "",
    val stderr: String = "",
    val durationMs: Long = 0L,
    val summary: String = "",
    val distro: String = "",
    val error: String? = null,
    val authRequired: Boolean = false,
    val sudoRequired: Boolean = false,
    val hostKeyChanged: Boolean = false,
    val blockedReason: String? = null,
    val rebootState: String = "", // "DISPATCHED", "GOING_DOWN", "REBOOTING", "RECOVERED", "TIMEOUT", "FAILED"
    val bootIdBefore: String = "",
    val bootIdAfter: String = "",
    val recoverySeconds: Int = 0,
    val kex: String = "",
    val pqcTier: String = "",
    val serverVersion: String = "",
    val port: Int = 22,
    val sshUser: String = "",
    val inspectArg: String = "",
    val residentName: String = "",
    val residentDesignation: String = "",
    val residentReport: String = "",
    val directResident: Boolean = false,
    val suggestedFixLabel: String = "",
    val suggestedFixCmd: String = "",
    val awaitingConfirm: Boolean = false,
    val cancelled: Boolean = false,
)

/**
 * Safety guardrails for SSH command execution across the 27-node Constellation.
 */
object FleetCommandGuard {

    private val CATASTROPHIC_PATTERNS = listOf(
        Regex("(?i)\\brm\\s+(-[a-zA-Z]*r[a-zA-Z]*f|-[a-zA-Z]*f[a-zA-Z]*r|--no-preserve-root)\\s+(/|/\\*|~|\\${'$'}HOME)(?=\\s|$|[;|&])"),
        Regex("(?i)\\bmkfs(\\.[a-z0-9]+)?\\s+/dev/"),
        Regex("(?i)\\bdd\\s+[^;|\\n]*\\bof=/dev/(sd[a-z]|nvme[0-9]n[0-9]|mmcblk[0-9]|vd[a-z])"),
        Regex(":\\(\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:"), // fork bomb
        Regex("(?i)>\\s*/dev/(sd[a-z]|nvme[0-9]n[0-9]|mmcblk[0-9])"),
        Regex("(?i)\\bchmod\\s+-R\\s+000\\s+/"),
        Regex("(?i)\\b(>\\s*|rm\\s+[^;|\\n]*)authorized_keys\\b"),
        Regex("(?i)\\b( wipefs | sgdisk\\s+--zap-all | parted\\s+.*\\bmklabel\\b)"),
    )

    /**
     * Returns a non-null human-readable refusal reason if [command] matches the catastrophic blocklist.
     */
    fun checkBlocked(command: String): String? {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return "Empty command."
        for (pattern in CATASTROPHIC_PATTERNS) {
            if (pattern.containsMatchIn(trimmed)) {
                return "Blocked by CHIRASU Control Plane safety guard: destructive filesystem/key operation is prohibited."
            }
        }
        return null
    }

    private val SUDO_ERROR_PATTERNS = listOf(
        Regex("(?i)sudo:\\s*(a password is required|a terminal is required|no tty present|1 incorrect password|2 incorrect password|3 incorrect password|no password was provided)"),
        Regex("(?i)sorry,\\s*try again"),
        Regex("(?i)doas:\\s*(authentication failed|authorization failed|operation not permitted)"),
        Regex("(?i)not in the sudoers file"),
        Regex("(?i)you must be root|must be run as root|are you root"),
    )

    private val PRIV_DENIED_REGEX = Regex(
        "(?i)(permission denied|operation not permitted|cannot open.*supervise|connect:\\s*permission denied|dmesg:\\s*read kernel buffer failed|not seeing messages from other users)"
    )

    /**
     * Detects whether a command or control action failed (or returned incomplete results) because
     * `sudo`/`doas` needs a password from the user.
     */
    fun detectSudoRequired(
        exitCode: Int,
        stdout: String,
        stderr: String,
        action: String = FleetControlIntent.ACTION_EXEC,
        command: String = "",
    ): Boolean {
        if (stdout.contains(FleetInspector.SUDO_SENTINEL)) return true
        val combined = "$stderr\n$stdout"
        if (SUDO_ERROR_PATTERNS.any { it.containsMatchIn(combined) }) return true
        val isPrivilegedAction = action == FleetControlIntent.ACTION_REBOOT ||
            action == FleetControlIntent.ACTION_SHUTDOWN ||
            action == FleetControlIntent.ACTION_UPDATE_APPLY ||
            action == FleetControlIntent.ACTION_INSTALL_PKG ||
            action == FleetControlIntent.ACTION_INVESTIGATE ||
            action == FleetControlIntent.ACTION_RESIDENT_RELAY ||
            InspectCategory.isInspectAction(action) ||
            Regex("(?i)(^|[;|&\\s])sudo\\s+|\\b(docker|smartctl|dmesg|journalctl|sv\\s+status|systemctl\\s+(restart|stop|start|reload)|xbps-install|apt-get|dnf|pacman|rpm-ostree)\\b")
                .containsMatchIn(command)
        return exitCode != 0 && isPrivilegedAction && PRIV_DENIED_REGEX.containsMatchIn(combined)
    }

    /**
     * Rewrites bare `sudo <cmd>` invocations into `sudo -S -p '' <cmd>` when a fleet password is available
     * (or `sudo -n <cmd>` when no password is set), so headless JSch exec channels never hang waiting for a TTY.
     */
    fun prepareSudoCommand(command: String, hasPassword: Boolean): Pair<String, Boolean> {
        val sudoRegex = Regex("(^|[;|&\\s])sudo\\s+(?!-S|-n)")
        val needsSudo = Regex("(^|[;|&\\s])sudo\\s+").containsMatchIn(command)
        if (!needsSudo) return command to false
        val matchCount = sudoRegex.findAll(command).count()
        if (hasPassword && matchCount >= 2) {
            // Multiple sudo invocations in one command chain: read password once from stdin so
            // subsequent sudo calls don't fail on empty stdin under headless tty_tickets.
            val rewritten = command.replace(sudoRegex) { match ->
                val prefix = match.groupValues[1]
                "${prefix}printf '%s\\n' \"\$_MPW\" | sudo -S -p '' "
            }
            return "IFS= read -r _MPW || true; $rewritten; _rc=\$?; unset _MPW 2>/dev/null || true; exit \$_rc" to true
        }
        val rewritten = command.replace(sudoRegex) { match ->
            val prefix = match.groupValues[1]
            if (hasPassword) "${prefix}sudo -S -p '' " else "${prefix}sudo -n "
        }
        return rewritten to hasPassword
    }
}

/**
 * Embedded SSH Control Plane for custom command execution, cross-distro package updates
 * (Void Linux, Bazzite/ostree, Fedora, Armbian/Debian/Ubuntu, Arch), and graceful reboots
 * with live post-reboot Tailnet reconnect verification.
 */
object FleetControlPlane {

    private const val MAX_OUTPUT_CHARS = 8_000
    private const val DEFAULT_EXEC_TIMEOUT_MS = 35_000
    private const val UPDATE_EXEC_TIMEOUT_MS = 240_000
    private const val TCP_PREFLIGHT_TIMEOUT_MS = 6_000
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val overseerBootstrappedHosts: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Ensures `/etc/sudoers.d/90-mimi-overseer`, `/etc/doas.conf`, system/hardware/container groups,
     * and Polkit rules are provisioned on [node] once per app session whenever [password] is available.
     */
    private fun ensureOverseerOnSession(
        session: Session,
        node: FleetNode,
        user: String,
        password: String?,
    ) {
        if (password.isNullOrBlank()) return
        val cacheKey = "${user}@${node.hostname}"
        if (!overseerBootstrappedHosts.add(cacheKey)) return
        val fullRoot = runCatching { kotlinx.coroutines.runBlocking { AppGraph.preferences.fleetFullRootOverseer.first() } }.getOrDefault(false)
        val succeeded = runCatching {
            val (exitCode, _, _) = execWithStdin(
                session = session,
                command = FleetKeyManager.buildOverseerGrantScript(user, fullRoot = fullRoot),
                stdinPassword = password,
                timeoutMs = 12_000,
            )
            exitCode == 0
        }.getOrDefault(false)
        if (!succeeded) {
            overseerBootstrappedHosts.remove(cacheKey)
        }
    }

    /**
     * Converts a [FleetCommandResult] (plus optional post-reboot [FleetTelemetry]) into a JSON payload
     * stored in a `role = "fleet"` message row.
     */
    fun toJson(result: FleetCommandResult, telemetry: FleetTelemetry? = null): JSONObject {
        val json = JSONObject()
            .put("node", result.node.hostname)
            .put("ip", result.node.ip)
            .put("persona", result.node.personaLabel)
            .put("isExitNode", result.node.isExitNode)
            .put("action", result.action)
            .put("command", result.command)
            .put("pending", false)
            .put("awaitingConfirm", result.awaitingConfirm)
            .put("cancelled", result.cancelled)
            .put("vpnDisconnected", false)
            .put("online", result.isOnline)
            .put("authRequired", result.authRequired)
            .put("sudoRequired", result.sudoRequired)
            .put("hostKeyChanged", result.hostKeyChanged)
            .put("exitCode", result.exitCode)
            .put("stdout", result.stdout)
            .put("stderr", result.stderr)
            .put("durationMs", result.durationMs)
            .put("summary", result.summary)
            .put("osInfo", result.distro.ifBlank { telemetry?.osInfo.orEmpty() })
            .put("kex", result.kex.ifBlank { telemetry?.kex.orEmpty() })
            .put("pqcTier", result.pqcTier.ifBlank { telemetry?.pqcTier.orEmpty() })
            .put("serverVersion", result.serverVersion.ifBlank { telemetry?.serverVersion.orEmpty() })
            .put("port", result.port)
            .put("sshUser", result.sshUser.ifBlank { result.node.defaultUser })
            .put("inspectArg", result.inspectArg)
            .put("residentName", result.residentName)
            .put("residentDesignation", result.residentDesignation)
            .put("residentReport", result.residentReport)
            .put("directResident", result.directResident)
            .put("suggestedFixLabel", result.suggestedFixLabel)
            .put("suggestedFixCmd", result.suggestedFixCmd)
            .put("rebootState", result.rebootState)
            .put("recoverySeconds", result.recoverySeconds)
            .put("checkedAt", System.currentTimeMillis())
        result.error?.takeIf { it.isNotBlank() }?.let { json.put("error", it) }
        result.blockedReason?.takeIf { it.isNotBlank() }?.let { json.put("blockedReason", it) }
        val combinedRaw = buildString {
            if (result.command.isNotBlank()) append("$ ").append(result.command).append("\n")
            if (result.stdout.isNotBlank()) append(result.stdout)
            if (result.stderr.isNotBlank()) {
                if (isNotEmpty() && !endsWith("\n")) append("\n")
                append("[stderr]\n").append(result.stderr)
            }
        }
        if (combinedRaw.isNotBlank()) json.put("rawOutput", combinedRaw)
        if (telemetry != null) {
            json.put("latencyMs", telemetry.latencyMs)
            json.put("uptime", telemetry.uptime)
            json.put("loadAvg", telemetry.loadAvg)
            json.put("load1", telemetry.load1)
            json.put("memUsedMb", telemetry.memUsedMb)
            json.put("memTotalMb", telemetry.memTotalMb)
            json.put("memPct", telemetry.memPct)
            json.put("diskUsed", telemetry.diskUsed)
            json.put("diskTotal", telemetry.diskTotal)
            json.put("diskPct", telemetry.diskPct)
        }
        return json
    }

    /**
     * Launches an application-scoped background watcher that polls a rebooting node until it
     * returns online on the Tailnet, updating the chat message row [messageRowId] in real time.
     */
    fun launchRebootRecoveryWatcher(
        context: Context,
        messageRowId: Long,
        initial: FleetCommandResult,
        username: String?,
        password: String?,
        privateKey: String?,
        port: Int,
    ) {
        if (initial.rebootState != "DISPATCHED") return
        val appCtx = context.applicationContext
        recoveryScope.launch {
            awaitRebootRecovery(
                context = appCtx,
                initial = initial,
                username = username,
                password = password,
                privateKey = privateKey,
                port = port,
                maxWaitSeconds = 180,
                onStateUpdate = { updated, telemetry ->
                    runCatching {
                        AppGraph.db.messageDao().updateContent(
                            messageRowId,
                            toJson(updated, telemetry).toString()
                        )
                    }
                }
            )
        }
    }

    /**
     * Executes a user-confirmed Reboot or Apply Updates action from a chat card on [recoveryScope]
     * (application-scoped IO) so recomposing the card out of `awaitingConfirm` or navigating away
     * from Chat never cancels the operation mid-flight.
     */
    fun launchConfirmedChatAction(
        context: Context,
        messageRowId: Long,
        node: FleetNode,
        action: String,
        existingPayloadJson: String,
    ) {
        val appCtx = context.applicationContext
        recoveryScope.launch {
            val prefs = AppGraph.preferences
            val port = prefs.fleetSshPort.first()
            val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
            val pass = resolveSudoPassword(node.hostname, fallbackPass)
            val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
            val acct = prefs.fleetAccountFor(node).first().ifBlank { node.defaultUser }

            runCatching {
                AppGraph.db.messageDao().updateContent(
                    messageRowId,
                    JSONObject(existingPayloadJson)
                        .put("awaitingConfirm", false)
                        .put("pending", true)
                        .toString()
                )
            }

            when (action) {
                FleetControlIntent.ACTION_REBOOT -> {
                    val res = triggerReboot(
                        context = appCtx,
                        node = node,
                        username = acct,
                        password = pass,
                        privateKey = key,
                        port = port,
                    )
                    runCatching {
                        AppGraph.db.messageDao().updateContent(messageRowId, toJson(res).toString())
                    }
                    if (res.rebootState == "DISPATCHED") {
                        launchRebootRecoveryWatcher(
                            context = appCtx,
                            messageRowId = messageRowId,
                            initial = res,
                            username = acct,
                            password = pass,
                            privateKey = key,
                            port = port,
                        )
                    }
                }
                FleetControlIntent.ACTION_SHUTDOWN -> {
                    val res = triggerShutdown(
                        context = appCtx,
                        node = node,
                        username = acct,
                        password = pass,
                        privateKey = key,
                        port = port,
                    )
                    runCatching {
                        AppGraph.db.messageDao().updateContent(messageRowId, toJson(res).toString())
                    }
                }
                else -> {
                    val res = runNodeUpdate(
                        context = appCtx,
                        node = node,
                        apply = true,
                        username = acct,
                        password = pass,
                        privateKey = key,
                        port = port,
                    )
                    runCatching {
                        AppGraph.db.messageDao().updateContent(messageRowId, toJson(res).toString())
                    }
                }
            }
        }
    }

    /**
     * Resolves the best available sudo password for [hostname]:
     * 1) Dedicated per-node entry in [com.chirasu.mimiai.util.PqcSudoVault] (ML-KEM-768 + AES-256-GCM)
     * 2) Fleet-default entry in [com.chirasu.mimiai.util.PqcSudoVault]
     * 3) Legacy encrypted fleet SSH password [fallbackFleetPass]
     */
    fun resolveSudoPassword(hostname: String, fallbackFleetPass: String?): String? {
        val fromVault = runCatching {
            com.chirasu.mimiai.util.PqcSudoVault.sharedOrNull()?.getPasswordForNode(hostname)
        }.getOrNull()
        return fromVault?.takeIf { it.isNotBlank() } ?: fallbackFleetPass?.takeIf { it.isNotBlank() }
    }

    /** Clears cached Overseer bootstrap state for a host so the next sudo call re-provisions NOPASSWD. */
    fun clearOverseerCache(username: String, hostname: String) {
        overseerBootstrappedHosts.remove("${username}@${hostname}")
    }

    /**
     * Records a privileged Fleet Overseer operation in the Room v11 `fleet_audit_log` table.
     * Wrapped in [runCatching] so plain JVM unit tests without Android Room never fail.
     */
    fun recordAudit(
        hostname: String,
        action: String,
        command: String,
        exitCode: Int,
        summary: String,
    ) {
        recoveryScope.launch {
            runCatching {
                val dao = AppGraph.db.fleetDao()
                dao.insertAudit(
                    com.chirasu.mimiai.data.FleetAuditEntity(
                        hostname = hostname,
                        action = action,
                        command = command.take(500),
                        exitCode = exitCode,
                        summary = summary.take(300),
                        deviceName = com.chirasu.mimiai.util.DevicePlatform.deviceShortName,
                        timestamp = System.currentTimeMillis(),
                    )
                )
                dao.pruneAuditLog(keep = 300)
            }
        }
    }

    /**
     * Re-runs any fleet action that required `sudo` elevation using the user-supplied [sudoPassword]
     * on [recoveryScope] so Compose recomposition never cancels the retry mid-flight.
     *
     * Supports strict one-time elevation (`grantOverseerNopasswd = false`, leaves `/etc/sudoers.d`
     * untouched) or persistent Overseer provisioning (`grantOverseerNopasswd = true`).
     */
    fun launchSudoElevationRetry(
        context: Context,
        messageRowId: Long,
        node: FleetNode,
        action: String,
        command: String,
        inspectArg: String,
        existingPayloadJson: String,
        sudoPassword: String,
        grantOverseerNopasswd: Boolean,
        saveAsFleetPassword: Boolean,
        saveToNodePqcVault: Boolean = true,
    ) {
        val appCtx = context.applicationContext
        recoveryScope.launch {
            val prefs = AppGraph.preferences
            val port = prefs.fleetSshPort.first()
            val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
            val acct = prefs.fleetAccountFor(node).first().ifBlank { node.defaultUser }

            if (grantOverseerNopasswd) {
                overseerBootstrappedHosts.remove("${acct}@${node.hostname}")
            }

            runCatching {
                AppGraph.db.messageDao().updateContent(
                    messageRowId,
                    JSONObject(existingPayloadJson)
                        .put("sudoRequired", false)
                        .put("pending", true)
                        .toString()
                )
            }

            val inspectCat = InspectCategory.fromAction(action)
            val res: FleetCommandResult = when {
                inspectCat != null -> runInspect(
                    context = appCtx,
                    node = node,
                    category = inspectCat,
                    targetArg = inspectArg,
                    username = acct,
                    password = sudoPassword,
                    privateKey = key,
                    port = port,
                    grantOverseer = grantOverseerNopasswd,
                )
                action == FleetControlIntent.ACTION_UPDATE_CHECK -> runNodeUpdate(
                    context = appCtx,
                    node = node,
                    apply = false,
                    username = acct,
                    password = sudoPassword,
                    privateKey = key,
                    port = port,
                    grantOverseer = grantOverseerNopasswd,
                )
                action == FleetControlIntent.ACTION_UPDATE_APPLY -> runNodeUpdate(
                    context = appCtx,
                    node = node,
                    apply = true,
                    username = acct,
                    password = sudoPassword,
                    privateKey = key,
                    port = port,
                    grantOverseer = grantOverseerNopasswd,
                )
                action == FleetControlIntent.ACTION_INSTALL_PKG -> runNodeInstall(
                    context = appCtx,
                    node = node,
                    packages = command,
                    username = acct,
                    password = sudoPassword,
                    privateKey = key,
                    port = port,
                    grantOverseer = grantOverseerNopasswd,
                )
                action == FleetControlIntent.ACTION_INVESTIGATE ||
                    action == FleetControlIntent.ACTION_RESIDENT_RELAY -> {
                    val existing = runCatching { JSONObject(existingPayloadJson) }.getOrNull()
                    val resName = existing?.optString("residentName").orEmpty()
                    val resDesig = existing?.optString("residentDesignation").orEmpty()
                    val directRes = existing?.optBoolean("directResident", false) ?: false
                    val inv = FleetTroubleshooter.investigate(
                        context = appCtx,
                        node = node,
                        userQuestion = command,
                        serviceHint = inspectArg,
                        username = acct,
                        password = sudoPassword,
                        privateKey = key,
                        port = port,
                        grantOverseer = grantOverseerNopasswd,
                    )
                    investigationToCommandResult(
                        inv = inv,
                        action = action,
                        commandLabel = command,
                        residentName = resName,
                        residentDesignation = resDesig,
                        residentReport = "",
                        directResident = directRes,
                    )
                }
                action == FleetControlIntent.ACTION_REBOOT -> triggerReboot(
                    context = appCtx,
                    node = node,
                    username = acct,
                    password = sudoPassword,
                    privateKey = key,
                    port = port,
                    grantOverseer = grantOverseerNopasswd,
                )
                action == FleetControlIntent.ACTION_SHUTDOWN -> triggerShutdown(
                    context = appCtx,
                    node = node,
                    username = acct,
                    password = sudoPassword,
                    privateKey = key,
                    port = port,
                    grantOverseer = grantOverseerNopasswd,
                )
                else -> executeCommand(
                    context = appCtx,
                    node = node,
                    command = if (Regex("(?i)(^|[;|&\\s])sudo\\s+").containsMatchIn(command)) command else "sudo $command",
                    username = acct,
                    password = sudoPassword,
                    privateKey = key,
                    port = port,
                    grantOverseer = grantOverseerNopasswd,
                )
            }

            // Only seal into PQC Sudo Vault / fleet prefs AFTER elevation actually succeeded (never store typos!)
            if (sudoPassword.isNotBlank() && res.isOnline && !res.sudoRequired && !res.authRequired && !res.hostKeyChanged) {
                if (saveToNodePqcVault) {
                    runCatching { com.chirasu.mimiai.util.PqcSudoVault.init(appCtx).storePassword(node.hostname, sudoPassword) }
                }
                if (saveAsFleetPassword) {
                    runCatching { com.chirasu.mimiai.util.PqcSudoVault.init(appCtx).storeFleetDefault(sudoPassword) }
                    runCatching { prefs.setFleetSshPassword(sudoPassword) }
                }
            }

            runCatching {
                AppGraph.db.messageDao().updateContent(messageRowId, toJson(res).toString())
            }
            if (action == FleetControlIntent.ACTION_REBOOT && res.rebootState == "DISPATCHED") {
                launchRebootRecoveryWatcher(
                    context = appCtx,
                    messageRowId = messageRowId,
                    initial = res,
                    username = acct,
                    password = sudoPassword,
                    privateKey = key,
                    port = port,
                )
            }
        }
    }

    /**
     * Re-checks or upgrades one or more nodes inside an existing `updateSweep` chat card
     * (e.g. after entering a sudo password or clicking Upgrade on a row) on [recoveryScope],
     * updating the sweep JSON counts and per-node statuses in Room in place.
     */
    fun launchSweepUpdateAction(
        context: Context,
        messageRowId: Long,
        hostnames: List<String>,
        apply: Boolean,
        sudoPassword: String?,
        grantOverseerNopasswd: Boolean,
        saveAsFleetPassword: Boolean,
        existingPayloadJson: String,
    ) {
        if (hostnames.isEmpty()) return
        val appCtx = context.applicationContext
        recoveryScope.launch {
            val prefs = AppGraph.preferences
            val port = prefs.fleetSshPort.first()
            val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
            val savedPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
            val nodeAccounts = prefs.fleetNodeAccounts.first()

            val targets = hostnames.mapNotNull { h -> FleetRegistry.byHostname(h) }
            val resultsByHost = mutableMapOf<String, FleetCommandResult>()
            var anySudoSucceeded = false
            targets.forEach { node ->
                val acct = nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                val effectivePass = sudoPassword?.takeIf { it.isNotBlank() } ?: resolveSudoPassword(node.hostname, savedPass)
                if (grantOverseerNopasswd && !sudoPassword.isNullOrBlank()) {
                    clearOverseerCache(acct, node.hostname)
                }
                val res = runNodeUpdate(
                    context = appCtx,
                    node = node,
                    apply = apply,
                    username = acct,
                    password = effectivePass,
                    privateKey = key,
                    port = port,
                    grantOverseer = grantOverseerNopasswd,
                )
                resultsByHost[node.hostname] = res
                if (!sudoPassword.isNullOrBlank() && res.isOnline && !res.sudoRequired && !res.authRequired && !res.hostKeyChanged) {
                    anySudoSucceeded = true
                    if (!saveAsFleetPassword) {
                        runCatching { com.chirasu.mimiai.util.PqcSudoVault.init(appCtx).storePassword(node.hostname, sudoPassword) }
                    }
                }
            }
            if (!sudoPassword.isNullOrBlank() && saveAsFleetPassword && anySudoSucceeded) {
                runCatching { com.chirasu.mimiai.util.PqcSudoVault.init(appCtx).storeFleetDefault(sudoPassword) }
                runCatching { prefs.setFleetSshPassword(sudoPassword) }
            }

            runCatching {
                val latestContent = AppGraph.db.messageDao().getById(messageRowId)?.content ?: existingPayloadJson
                val root = JSONObject(latestContent)
                val nodesArr = root.optJSONArray("nodes") ?: return@runCatching
                var upToDate = 0
                var pendingUpd = 0
                var sudoNeeded = 0
                var offline = 0
                for (i in 0 until nodesArr.length()) {
                    val obj = nodesArr.getJSONObject(i)
                    val host = obj.optString("node")
                    val updated = resultsByHost[host]
                    if (updated != null) {
                        val isCurrent = updated.isOnline && updated.error == null && !updated.sudoRequired &&
                            (updated.summary.contains("up to date", true) ||
                                updated.summary.contains("0 pending", true) ||
                                (apply && updated.exitCode == 0))
                        val hasUpd = !apply && updated.isOnline && updated.error == null && !updated.sudoRequired && !isCurrent &&
                            (updated.summary.contains("available", true) || updated.summary.contains("pending", true))
                        obj.put("online", updated.isOnline)
                            .put("osInfo", updated.distro.ifBlank { obj.optString("osInfo") })
                            .put("upToDate", isCurrent)
                            .put("hasUpdates", hasUpd)
                            .put("sudoRequired", updated.sudoRequired)
                            .put("authRequired", updated.authRequired)
                            .put("summary", updated.summary)
                            .put("stderr", updated.stderr)
                            .put("error", updated.error.orEmpty())
                    }
                    when {
                        !obj.optBoolean("online", false) -> offline++
                        obj.optBoolean("sudoRequired", false) -> sudoNeeded++
                        obj.optBoolean("hasUpdates", false) -> pendingUpd++
                        obj.optBoolean("upToDate", false) -> upToDate++
                    }
                }
                root.put("upToDateCount", upToDate)
                    .put("pendingUpdateCount", pendingUpd)
                    .put("sudoNeededCount", sudoNeeded)
                    .put("offlineCount", offline)
                AppGraph.db.messageDao().updateContent(messageRowId, root.toString())
            }
        }
    }

    /**
     * Unlocks SSH key auth for a single node inside a `sitrep` or `updateSweep` chat card
     * on [recoveryScope], deploys Mimi's SSH key, re-probes/re-checks the node, and updates the
     * card row in Room in place.
     */
    fun launchSweepUnlockNode(
        context: Context,
        messageRowId: Long,
        hostname: String,
        username: String,
        sshPassword: String,
        isUpdateSweep: Boolean,
        existingPayloadJson: String,
    ) {
        val node = FleetRegistry.byHostname(hostname) ?: return
        val appCtx = context.applicationContext
        recoveryScope.launch {
            val prefs = AppGraph.preferences
            val port = prefs.fleetSshPort.first()
            val acct = username.trim().ifBlank { node.defaultUser }
            val keyInfo = FleetKeyManager.getOrGenerateKeyPair(appCtx)
            val deployRes = FleetKeyManager.deployPublicKey(appCtx, node, sshPassword, port, acct)
            if (deployRes.isSuccess) {
                prefs.setFleetNodeKeyed(node.hostname, true)
                prefs.setFleetNodeAccount(node.hostname, acct)
                runCatching { com.chirasu.mimiai.util.PqcSudoVault.init(appCtx).storePassword(node.hostname, sshPassword) }
            }

            if (isUpdateSweep) {
                launchSweepUpdateAction(
                    context = appCtx,
                    messageRowId = messageRowId,
                    hostnames = listOf(hostname),
                    apply = false,
                    sudoPassword = sshPassword,
                    grantOverseerNopasswd = true,
                    saveAsFleetPassword = false,
                    existingPayloadJson = existingPayloadJson,
                )
                return@launch
            }

            val telemetry = FleetSshClient.probe(
                node = node,
                username = acct,
                password = sshPassword,
                privateKey = keyInfo.privateKey,
                port = port,
                context = appCtx,
            )
            if (telemetry.isOnline && !telemetry.authRequired && !telemetry.hostKeyChanged) {
                prefs.setFleetNodeAccount(node.hostname, acct)
                runCatching { com.chirasu.mimiai.util.PqcSudoVault.init(appCtx).storePassword(node.hostname, sshPassword) }
            }
            runCatching {
                val latestContent = AppGraph.db.messageDao().getById(messageRowId)?.content ?: existingPayloadJson
                val root = JSONObject(latestContent)
                val nodesArr = root.optJSONArray("nodes") ?: return@runCatching
                for (i in 0 until nodesArr.length()) {
                    val obj = nodesArr.getJSONObject(i)
                    if (obj.optString("node") == hostname) {
                        obj.put("online", telemetry.isOnline)
                            .put("authRequired", telemetry.authRequired)
                            .put("hostKeyChanged", telemetry.hostKeyChanged)
                            .put("latencyMs", telemetry.latencyMs)
                            .put("uptime", telemetry.uptime)
                            .put("load1", telemetry.load1)
                            .put("memPct", telemetry.memPct)
                            .put("diskPct", telemetry.diskPct)
                            .put("osInfo", telemetry.osInfo)
                            .put("kex", telemetry.kex)
                            .put("pqcTier", telemetry.pqcTier)
                            .put("error", telemetry.error.orEmpty())
                        break
                    }
                }
                // Rebuild alerts list cleanly if this node is now green
                if (telemetry.isOnline && !telemetry.authRequired && telemetry.error == null) {
                    val oldAlerts = root.optJSONArray("alerts")
                    if (oldAlerts != null) {
                        val filtered = org.json.JSONArray()
                        for (i in 0 until oldAlerts.length()) {
                            val a = oldAlerts.getJSONObject(i)
                            if (a.optString("node") != hostname) filtered.put(a)
                        }
                        root.put("alerts", filtered)
                    }
                }
                AppGraph.db.messageDao().updateContent(messageRowId, root.toString())
            }
        }
    }

    /**
     * Converts an [InvestigationResult] into a [FleetCommandResult] suitable for persistence and HUD rendering.
     */
    fun investigationToCommandResult(
        inv: InvestigationResult,
        action: String,
        commandLabel: String,
        residentName: String = "",
        residentDesignation: String = "",
        residentReport: String = "",
        directResident: Boolean = false,
    ): FleetCommandResult = FleetCommandResult(
        node = inv.node,
        action = action,
        command = commandLabel,
        isOnline = inv.isOnline,
        exitCode = if (inv.error != null) 1 else (inv.steps.lastOrNull()?.exitCode ?: 0),
        stdout = inv.formattedTrace(),
        stderr = inv.steps.mapNotNull { it.stderr.takeIf(String::isNotBlank) }.joinToString("\n"),
        durationMs = inv.durationMs,
        summary = inv.buildSummary(),
        distro = inv.osName,
        error = inv.error,
        authRequired = inv.authRequired,
        sudoRequired = inv.sudoRequired,
        hostKeyChanged = inv.hostKeyChanged,
        kex = inv.kex,
        pqcTier = inv.pqcTier,
        serverVersion = inv.serverVersion,
        port = inv.port,
        sshUser = inv.sshUser,
        inspectArg = inv.serviceHint,
        residentName = residentName,
        residentDesignation = residentDesignation,
        residentReport = residentReport,
        directResident = directResident,
        suggestedFixLabel = inv.suggestedFix?.label.orEmpty(),
        suggestedFixCmd = inv.suggestedFix?.command.orEmpty(),
    )

    /**
     * Executes a user-confirmed one-tap [SuggestedFix] from an investigation / resident relay card
     * on [recoveryScope] so recomposition never cancels it, updating the message card with the result.
     */
    fun launchSuggestedFix(
        context: Context,
        messageRowId: Long,
        node: FleetNode,
        fixCommand: String,
        existingPayloadJson: String,
    ) {
        if (fixCommand.isBlank()) return
        val appCtx = context.applicationContext
        recoveryScope.launch {
            val prefs = AppGraph.preferences
            val port = prefs.fleetSshPort.first()
            val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
            val pass = resolveSudoPassword(node.hostname, fallbackPass)
            val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
            val acct = prefs.fleetAccountFor(node).first().ifBlank { node.defaultUser }

            runCatching {
                AppGraph.db.messageDao().updateContent(
                    messageRowId,
                    JSONObject(existingPayloadJson)
                        .put("pending", true)
                        .put("suggestedFixLabel", "")
                        .put("suggestedFixCmd", "")
                        .toString()
                )
            }
            val res = executeCommand(
                context = appCtx,
                node = node,
                command = fixCommand,
                username = acct,
                password = pass,
                privateKey = key,
                port = port,
            )
            runCatching {
                AppGraph.db.messageDao().updateContent(messageRowId, toJson(res).toString())
            }
        }
    }

    /**
     * Internal pooled SSH script execution helper shared with [FleetTroubleshooter] so multi-step
     * read-only investigations reuse [FleetSshPool], PQC crypto telemetry, and Overseer bootstrap.
     */
    internal fun runScriptOnPooledSession(
        context: Context?,
        node: FleetNode,
        username: String,
        password: String?,
        privateKey: String?,
        port: Int,
        script: String,
        stdinPassword: String?,
        grantOverseer: Boolean,
        timeoutMs: Int,
    ): Pair<Triple<Int, String, String>, SshCryptoInfo> = withPooledNodeSession(
        context = context,
        node = node,
        username = username,
        password = password,
        privateKey = privateKey,
        port = port,
        timeoutMs = FleetSsh.CONNECT_TIMEOUT_MS,
    ) { session, cryptoInfo ->
        if (grantOverseer && !password.isNullOrBlank()) {
            ensureOverseerOnSession(session, node, username, password)
        }
        execWithStdin(
            session = session,
            command = script,
            stdinPassword = stdinPassword,
            timeoutMs = timeoutMs,
        ) to cryptoInfo
    }

    private val SLASH_EXEC_REGEX = Regex("(?is)^/(?:exec|ssh|cmd|run)\\s+([a-zA-Z0-9._-]+)\\s+(.+)$")
    private val SLASH_ASK_REGEX = Regex("(?is)^/ask\\s+([a-zA-Z0-9._-]+)\\s+(.+)$")
    private val SLASH_INVESTIGATE_REGEX = Regex("(?is)^/(?:investigate|troubleshoot|probe-deep)\\s+([a-zA-Z0-9._-]+)(?:\\s+(.+))?$")
    private val AT_EXEC_REGEX = Regex("(?is)^@([a-zA-Z0-9._-]+)\\s+(?:\\$\\s*)?`?([^`]+)`?$")
    private val SLASH_REBOOT_REGEX = Regex("(?i)^/(?:reboot|rebot|rebooot|restart|restrat|restar)(!)?\\s+(.+)$")
    private val SLASH_SHUTDOWN_REGEX = Regex("(?i)^/(?:shutdown|poweroff|halt)(!)?\\s+(.+)$")
    private val SLASH_SVC_CTL_REGEX = Regex("(?i)^/(restart|stop|start|reload)-(?:svc|service)\\s+([a-zA-Z0-9._-]+)\\s+([a-zA-Z0-9_.@-]+)$")
    private val SLASH_CONTAINER_CTL_REGEX = Regex("(?i)^/(restart|stop|start)-(?:container|docker)\\s+([a-zA-Z0-9._-]+)\\s+([a-zA-Z0-9_.@-]+)$")
    private val SLASH_UPDATE_CHECK_REGEX = Regex("(?i)^/(?:update-check|check-updates|updates)(?:\\s+(.*))?$")
    private val SLASH_UPDATE_APPLY_REGEX = Regex("(?i)^/(?:update|upadte|udpate|upgrade|apply-updates)(!)?\\s+(.+)$")
    private val SLASH_INSTALL_REGEX = Regex("(?is)^/(?:install|instal|pkg)\\s+([a-zA-Z0-9._-]+)\\s+(.+)$")
    private val SLASH_PQC_AUDIT_REGEX = Regex("(?i)^/(?:pqc-audit|pqc|pqc-status)(?:\\s+(.*))?$")
    private val SLASH_INSPECT_REGEX = Regex("(?i)^/(services|sv|temps|thermals|gpu|hardware|hw|ps|top|procs|processes|containers|docker|podman|net|network|ports|logs|journal|storage|disks|triage|deep|diagnose)\\s+(.+)$")

    private val BACKTICK_CMD_REGEX = Regex("`([^`\\n]{2,240})`")

    private val PACKAGE_STOPWORDS = setOf(
        "on", "to", "for", "in", "at", "into", "onto", "node", "server", "machine", "host", "box",
        "and", "please", "now", "mimi", "package", "packages", "pkg", "the", "a", "an",
        "update", "updates", "upgrade", "upgrades", "patch", "patches", "system", "os", "key", "keys", "ssh"
    )

    /**
     * Parses a user chat message in Mimi's chat to determine if the user is commanding a
     * node reboot, cross-distro update check/apply, package installation, or custom SSH command execution.
     */
    fun parseIntent(query: String, activeCharacterId: String? = BuiltIns.CHARACTER_MIMI): FleetControlIntent? {
        if (activeCharacterId != null && activeCharacterId != BuiltIns.CHARACTER_MIMI) return null
        val trimmed = query.trim()
        if (trimmed.isBlank()) return null

        // Never intercept SSH key deployment commands ("deploy ssh keys...", "/deploy-keys...")
        if (com.chirasu.mimiai.data.FleetDeployCommand.parse(trimmed) != null) return null

        // 1. Explicit slash / @ commands
        SLASH_EXEC_REGEX.find(trimmed)?.let { m ->
            val targetToken = m.groupValues[1]
            val cmd = m.groupValues[2].trim().removeSurrounding("`")
            val targets = FleetRegistry.resolveTargets("node $targetToken", activeCharacterId)
                .ifEmpty { FleetRegistry.byHostname(targetToken)?.let { listOf(it) }.orEmpty() }
            if (targets.isNotEmpty() && cmd.isNotBlank()) {
                return FleetControlIntent.ExecCommand(targets, cmd)
            }
        }

        SLASH_ASK_REGEX.find(trimmed)?.let { m ->
            val targetToken = m.groupValues[1]
            val question = m.groupValues[2].trim()
            val explicitRes = ResidentRegistry.byNameOrAlias(targetToken)?.takeIf { it.id != "mimi" }
            val node = explicitRes?.let { FleetRegistry.byHostname(it.hostname) }
                ?: FleetRegistry.resolveTargets("node $targetToken", activeCharacterId).firstOrNull()
                ?: FleetRegistry.byHostname(targetToken)
            if (node != null && question.isNotBlank()) {
                val res = explicitRes ?: ResidentRegistry.primaryForNode(node)
                return FleetControlIntent.ResidentDispatch(
                    targets = listOf(node),
                    residentByHost = mapOf(node.hostname to res.id),
                    query = question,
                    serviceHint = FleetTroubleshooter.extractServiceHint(question),
                    directMode = false,
                )
            }
        }

        SLASH_INVESTIGATE_REGEX.find(trimmed)?.let { m ->
            val targetToken = m.groupValues[1]
            val rest = m.groupValues[2].trim()
            val targets = FleetRegistry.resolveTargets("node $targetToken", activeCharacterId)
                .ifEmpty { FleetRegistry.byHostname(targetToken)?.let { listOf(it) }.orEmpty() }
            if (targets.isNotEmpty()) {
                val svc = FleetTroubleshooter.extractServiceHint(rest).ifBlank {
                    FleetInspector.sanitizeTargetArg(rest.substringBefore(' '))
                }
                return FleetControlIntent.InvestigateNode(targets, trimmed, svc)
            }
        }

        AT_EXEC_REGEX.find(trimmed)?.let { m ->
            val targetToken = m.groupValues[1]
            val rawRest = m.groupValues[2].trim()
            val isBackticked = trimmed.contains('`')
            val resMatch = ResidentRegistry.byNameOrAlias(targetToken)?.takeIf { it.id != "mimi" }
            if (!isBackticked && resMatch != null &&
                Regex("(?i)^(check|how|is|are|what|inspect|investigate|troubleshoot|status|health|report|tell)\\b").containsMatchIn(rawRest)
            ) {
                val node = FleetRegistry.byHostname(resMatch.hostname)
                if (node != null) {
                    return FleetControlIntent.ResidentDispatch(
                        targets = listOf(node),
                        residentByHost = mapOf(node.hostname to resMatch.id),
                        query = rawRest,
                        serviceHint = FleetTroubleshooter.extractServiceHint(rawRest),
                        directMode = true,
                    )
                }
            }
            val targets = FleetRegistry.resolveTargets("node $targetToken", activeCharacterId)
                .ifEmpty { FleetRegistry.byHostname(targetToken)?.let { listOf(it) }.orEmpty() }
            if (targets.isNotEmpty() && rawRest.isNotBlank()) {
                return FleetControlIntent.ExecCommand(targets, rawRest)
            }
        }

        SLASH_INSTALL_REGEX.find(trimmed)?.let { m ->
            val targetToken = m.groupValues[1]
            val rawPkgs = m.groupValues[2].trim()
            val targets = FleetRegistry.resolveTargets("node $targetToken", activeCharacterId)
                .ifEmpty { FleetRegistry.byHostname(targetToken)?.let { listOf(it) }.orEmpty() }
            val cleanPkgs = extractSafePackages(rawPkgs, targets)
            if (targets.isNotEmpty() && cleanPkgs.isNotBlank()) {
                return FleetControlIntent.InstallPackage(targets, cleanPkgs)
            }
        }

        SLASH_REBOOT_REGEX.find(trimmed)?.let { m ->
            val bang = m.groupValues[1] == "!"
            val rawTarget = m.groupValues[2]
            val force = bang || Regex("(?i)(?:^|\\s)--force(?:\\s|$)").containsMatchIn(rawTarget)
            val cleanTarget = rawTarget.replace(Regex("(?i)(?:^|\\s)--force(?=\\s|$)"), " ").trim()
            val targets = FleetRegistry.resolveTargets("node $cleanTarget", activeCharacterId)
                .ifEmpty {
                    FleetRegistry.resolveGroupTargets(if (!cleanTarget.contains("node", true)) "$cleanTarget nodes" else cleanTarget)
                }
            if (targets.isNotEmpty()) return FleetControlIntent.RebootNode(targets, force = force)
        }

        SLASH_SHUTDOWN_REGEX.find(trimmed)?.let { m ->
            val bang = m.groupValues[1] == "!"
            val rawTarget = m.groupValues[2]
            val force = bang || Regex("(?i)(?:^|\\s)--force(?:\\s|$)").containsMatchIn(rawTarget)
            val cleanTarget = rawTarget.replace(Regex("(?i)(?:^|\\s)--force(?=\\s|$)"), " ").trim()
            val targets = FleetRegistry.resolveTargets("node $cleanTarget", activeCharacterId)
                .ifEmpty {
                    FleetRegistry.resolveGroupTargets(if (!cleanTarget.contains("node", true)) "$cleanTarget nodes" else cleanTarget)
                }
            if (targets.isNotEmpty()) return FleetControlIntent.ShutdownNode(targets, force = force)
        }

        SLASH_SVC_CTL_REGEX.find(trimmed)?.let { m ->
            val verb = m.groupValues[1].lowercase()
            val targetToken = m.groupValues[2]
            val svc = FleetInspector.sanitizeTargetArg(m.groupValues[3])
            val targets = FleetRegistry.resolveTargets("node $targetToken", activeCharacterId)
                .ifEmpty { FleetRegistry.byHostname(targetToken)?.let { listOf(it) }.orEmpty() }
            if (targets.isNotEmpty() && svc.isNotBlank()) {
                return FleetControlIntent.ExecCommand(
                    targets,
                    "sudo systemctl $verb $svc 2>/dev/null || sudo sv $verb $svc"
                )
            }
        }

        SLASH_CONTAINER_CTL_REGEX.find(trimmed)?.let { m ->
            val verb = m.groupValues[1].lowercase()
            val targetToken = m.groupValues[2]
            val cname = FleetInspector.sanitizeTargetArg(m.groupValues[3])
            val targets = FleetRegistry.resolveTargets("node $targetToken", activeCharacterId)
                .ifEmpty { FleetRegistry.byHostname(targetToken)?.let { listOf(it) }.orEmpty() }
            if (targets.isNotEmpty() && cname.isNotBlank()) {
                return FleetControlIntent.ExecCommand(
                    targets,
                    "docker $verb $cname 2>/dev/null || sudo docker $verb $cname 2>/dev/null || podman $verb $cname"
                )
            }
        }

        SLASH_UPDATE_CHECK_REGEX.find(trimmed)?.let { m ->
            val arg = m.groupValues[1].trim()
            if (arg.isBlank() || arg.equals("all", true) || arg.equals("fleet", true)) {
                return FleetControlIntent.CheckUpdates(FleetRegistry.ALL_NODES, allFleet = true)
            }
            val targets = FleetRegistry.resolveTargets("node $arg", activeCharacterId)
                .ifEmpty {
                    FleetRegistry.resolveGroupTargets(if (!arg.contains("node", true)) "$arg nodes" else arg)
                }
            if (targets.isNotEmpty()) return FleetControlIntent.CheckUpdates(targets)
        }

        SLASH_INSPECT_REGEX.find(trimmed)?.let { m ->
            val verb = m.groupValues[1].lowercase()
            val rest = m.groupValues[2].trim()
            val category = when (verb) {
                "services", "sv" -> InspectCategory.SERVICES
                "temps", "thermals", "gpu", "hardware", "hw" -> InspectCategory.HARDWARE
                "ps", "top", "procs", "processes" -> InspectCategory.PROCESSES
                "containers", "docker", "podman" -> InspectCategory.CONTAINERS
                "net", "network", "ports" -> InspectCategory.NETWORK
                "logs", "journal" -> InspectCategory.LOGS
                "storage", "disks" -> InspectCategory.STORAGE
                else -> InspectCategory.TRIAGE
            }
            if (category == InspectCategory.LOGS) {
                val tokens = rest.split(Regex("\\s+")).filter { it.isNotBlank() }
                val targetToken = tokens.firstOrNull().orEmpty()
                val extraArg = tokens.getOrNull(1).orEmpty()
                val targets = FleetRegistry.resolveTargets("node $targetToken", activeCharacterId)
                    .ifEmpty { FleetRegistry.byHostname(targetToken)?.let { listOf(it) }.orEmpty() }
                if (targets.isNotEmpty()) {
                    return FleetControlIntent.InspectNode(targets, category, FleetInspector.sanitizeTargetArg(extraArg))
                }
            } else {
                // Supports multi-node (`/temps lab aegis prism`) AND groups (`/services exit`, `/temps all void nodes`)
                val tokens = rest.split(Regex("[\\s,]+")).filter { it.isNotBlank() }
                val groupTargets = FleetRegistry.resolveGroupTargets(
                    if (tokens.size == 1 && !rest.contains("node", true)) "${tokens[0]} nodes" else rest
                )
                val multiTargets = tokens.flatMap { tok ->
                    FleetRegistry.resolveTargets("node $tok", activeCharacterId)
                        .ifEmpty { FleetRegistry.byHostname(tok)?.let { listOf(it) }.orEmpty() }
                }.distinctBy { it.hostname }.take(FleetRegistry.MAX_TARGETS_PER_MESSAGE)
                val targets = if (multiTargets.isNotEmpty()) multiTargets else groupTargets
                if (targets.isNotEmpty()) {
                    return FleetControlIntent.InspectNode(targets, category, "")
                }
            }
        }

        SLASH_UPDATE_APPLY_REGEX.find(trimmed)?.let { m ->
            val bang = m.groupValues[1] == "!"
            val rawTarget = m.groupValues[2]
            val force = bang || Regex("(?i)(?:^|\\s)--force(?:\\s|$)").containsMatchIn(rawTarget)
            val cleanTarget = rawTarget.replace(Regex("(?i)(?:^|\\s)--force(?=\\s|$)"), " ").trim()
            val targets = FleetRegistry.resolveTargets("node $cleanTarget", activeCharacterId)
                .ifEmpty {
                    FleetRegistry.resolveGroupTargets(if (!cleanTarget.contains("node", true)) "$cleanTarget nodes" else cleanTarget)
                }
            if (targets.isNotEmpty()) return FleetControlIntent.ApplyUpdates(targets, force = force)
        }

        SLASH_PQC_AUDIT_REGEX.find(trimmed)?.let { m ->
            val arg = m.groupValues[1].trim()
            if (arg.isBlank() || arg.equals("all", true) || arg.equals("fleet", true)) {
                return FleetControlIntent.PqcAudit(FleetRegistry.ALL_NODES, allFleet = true)
            }
            val targets = FleetRegistry.resolveTargets("node $arg", activeCharacterId)
            if (targets.isNotEmpty()) return FleetControlIntent.PqcAudit(targets, allFleet = false)
            return FleetControlIntent.PqcAudit(FleetRegistry.ALL_NODES, allFleet = true)
        }

        // Natural-language Fleet-wide PQC Audit ("pqc audit", "check pqc across the fleet", "which nodes have pqc")
        val lowerPre = trimmed.lowercase()
        val mentionsPqc = Regex("(?i)\\b(pqc|post[-\\s]?quantum|ml-?kem|sntrup|quantum[-\\s]?(safe|resistant|wrap|tunnel))\\b").containsMatchIn(lowerPre)
        val hasAuditVerb = Regex("(?i)\\b(audit|check|status|scan|sweep|verify|which|report|test)\\b").containsMatchIn(lowerPre)
        if (mentionsPqc && hasAuditVerb) {
            val specific = FleetRegistry.resolveTargets(trimmed, activeCharacterId)
            return if (specific.isNotEmpty()) {
                FleetControlIntent.PqcAudit(specific, allFleet = false)
            } else {
                FleetControlIntent.PqcAudit(FleetRegistry.ALL_NODES, allFleet = true)
            }
        }

        // Natural-language Fleet-wide Update Sweep ("check updates across the fleet", "which nodes need updates")
        val mentionsFleetUpdates = Regex("(?i)\\b(updates?|upgrades?|patches?)\\b").containsMatchIn(lowerPre) &&
            Regex("(?i)\\b(all|entire|whole|fleet|constellation|every|which\\s+nodes?)\\b").containsMatchIn(lowerPre) &&
            Regex("(?i)\\b(check|need|needs|pending|available|audit|status|list|have)\\b").containsMatchIn(lowerPre) &&
            !Regex("(?i)\\b(apply|install)\\b").containsMatchIn(lowerPre)
        if (mentionsFleetUpdates) {
            val groupTargets = FleetRegistry.resolveGroupTargets(trimmed)
            return if (groupTargets.isNotEmpty()) {
                FleetControlIntent.CheckUpdates(groupTargets, allFleet = false)
            } else {
                FleetControlIntent.CheckUpdates(FleetRegistry.ALL_NODES, allFleet = true)
            }
        }

        // Natural-language Direct Resident Dispatch ("Himari, check on the Keycloak instance and its health")
        Regex("(?is)^([a-zA-Z0-9_-]{3,20})\\s*[,:]\\s+(.+)$").find(trimmed)?.let { m ->
            val addressee = m.groupValues[1]
            val body = m.groupValues[2].trim()
            val res = ResidentRegistry.byNameOrAlias(addressee)?.takeIf { it.id != "mimi" }
            val hasAction = Regex("(?i)\\b(check|health|status|inspect|investigate|troubleshoot|how(?:'s| is| are)|what(?:'s| is)|verify|audit|report|running|up|alive|logs?|services?|temps?|gpu|ports?|docker|keycloak|headscale|ollama|strength)\\b").containsMatchIn(body)
            val isDestructive = Regex("(?i)\\b(reboot|rebot|restart|shutdown|shut\\s+down|poweroff|power\\s+off|turn\\s+off|upgrade|update|install)\\b").containsMatchIn(body)
            if (res != null && hasAction && !isDestructive && !body.contains('`')) {
                val node = FleetRegistry.byHostname(res.hostname)
                if (node != null) {
                    return FleetControlIntent.ResidentDispatch(
                        targets = listOf(node),
                        residentByHost = mapOf(node.hostname to res.id),
                        query = body,
                        serviceHint = FleetTroubleshooter.extractServiceHint(body),
                        directMode = true,
                    )
                }
            }
        }

        // Natural-language Overseer-Orchestrated Resident Relay ("Mimi, ask Himari to check on Keycloak")
        val isRelayRequest = Regex(
            "(?i)\\b(?:ask|have|tell|ping|contact|reach\\s+out\\s+to|check\\s+with|get)\\s+" +
                "(?!me\\b|us\\b|you\\b)(?:the\\s+)?[a-zA-Z0-9_-]+" +
                "(?:\\s+(?:and|&)\\s+(?:the\\s+)?[a-zA-Z0-9_-]+)*" +
                "(?:\\s*,?\\s*(?:to|about|if|whether|how|what(?:'s|s)?|is|are|for|on)\\b)"
        ).containsMatchIn(trimmed)
        if (isRelayRequest && !Regex("(?i)\\b(reboot|rebot|restart|shutdown|shut\\s+down|poweroff|power\\s+off|turn\\s+off|upgrade|update|install\\s+updates?)\\b").containsMatchIn(lowerPre) && !trimmed.contains('`')) {
            val explicitPairs = ResidentRegistry.findExplicitResidents(trimmed)
            if (explicitPairs.isNotEmpty()) {
                val nodes = explicitPairs.map { it.second }.distinctBy { it.hostname }
                val map = linkedMapOf<String, String>()
                explicitPairs.forEach { (prof, node) -> map.putIfAbsent(node.hostname, prof.id) }
                val allHints = FleetTroubleshooter.extractAllServiceHints(trimmed)
                val svcMap = if (allHints.size == nodes.size && nodes.size > 1) {
                    nodes.mapIndexed { i, n -> n.hostname to allHints[i] }.toMap()
                } else emptyMap()
                return FleetControlIntent.ResidentDispatch(
                    targets = nodes,
                    residentByHost = map,
                    query = trimmed,
                    serviceHint = allHints.firstOrNull() ?: FleetTroubleshooter.extractServiceHint(trimmed),
                    serviceByHost = svcMap,
                    directMode = false,
                )
            }
        }

        // Resolve any Constellation targets mentioned in natural language
        val targets = FleetRegistry.resolveTargets(trimmed, activeCharacterId)
        if (targets.isEmpty()) return null
        val lower = trimmed.lowercase()

        // 2. Backtick command in natural language (e.g., "run `lsblk -f` on demo-guardian" or "on shiori execute `df -h`")
        BACKTICK_CMD_REGEX.find(trimmed)?.let { m ->
            val cmd = m.groupValues[1].trim()
            val hasExecVerb = Regex("(?i)\\b(run|exec|execute|command|ssh|check|show|output|terminal|type)\\b").containsMatchIn(lower)
            if (hasExecVerb && cmd.isNotBlank()) {
                return FleetControlIntent.ExecCommand(targets, cmd)
            }
        }

        // 3. Explicit "run command <cmd> on <node>" or "run <known-cli> on <node>" without backticks
        val knownCliMatch = Regex(
            "(?i)\\b(?:run|execute|exec|check)\\s+((?:sudo\\s+)?" +
                "(?:lsblk|df|free|uname|uptime|lscpu|lsusb|lspci|ip\\s+a|ip\\s+addr|ip\\s+route|ss\\s+-tulpn|" +
                "systemctl\\s+[a-z0-9_.-]+(?:\\s+[a-z0-9_.@-]+)?|sv\\s+status\\s+[^\\n;]+|" +
                "journalctl\\s+[^\\n;]+|docker\\s+ps(?:\\s+-a)?|podman\\s+ps(?:\\s+-a)?|" +
                "sensors|dmesg(?:\\s+-T)?|top\\s+-bn1|ps\\s+aux|who|w|last\\s+-n\\s*\\d+|cat\\s+/etc/[a-z0-9_.-]+)" +
                "(?:\\s+-[a-zA-Z0-9-]+)*)"
        ).find(trimmed)
        if (knownCliMatch != null) {
            val extractedCmd = knownCliMatch.groupValues[1].trim()
            return FleetControlIntent.ExecCommand(targets, extractedCmd)
        }

        // 4. Natural-language diagnostic shortcuts ("check lsblk on...", "block devices on...")
        if (Regex("(?i)\\b(lsblk|block\\s+devices?|partitions?|mount\\s*points?)\\b").containsMatchIn(lower)) {
            return FleetControlIntent.ExecCommand(targets, "lsblk -o NAME,SIZE,FSTYPE,TYPE,MOUNTPOINTS")
        }

        // 4a. Natural-language Service & Container Lifecycle ("restart/stop/start service <svc> on <node>", "restart container <name> on <node>")
        // Checked before read-only inspection keywords so "restart container keycloak" doesn't fall into InspectCategory.CONTAINERS.
        Regex("(?i)\\b(restart|restrat|restar|stop|start|reload)\\s+(?:the\\s+)?service\\s+([a-zA-Z0-9_.@-]+)").find(trimmed)?.let { m ->
            val rawVerb = m.groupValues[1].lowercase()
            val verb = if (rawVerb.startsWith("rest")) "restart" else rawVerb
            val svc = FleetInspector.sanitizeTargetArg(m.groupValues[2])
            if (svc.isNotBlank()) {
                return FleetControlIntent.ExecCommand(
                    targets,
                    "sudo systemctl $verb $svc 2>/dev/null || sudo sv $verb $svc"
                )
            }
        }
        Regex("(?i)\\b(restart|restrat|restar|stop|start)\\s+(?:the\\s+)?(?:docker\\s+)?container\\s+([a-zA-Z0-9_.@-]+)").find(trimmed)?.let { m ->
            val rawVerb = m.groupValues[1].lowercase()
            val verb = if (rawVerb.startsWith("rest")) "restart" else rawVerb
            val cname = FleetInspector.sanitizeTargetArg(m.groupValues[2])
            if (cname.isNotBlank()) {
                return FleetControlIntent.ExecCommand(
                    targets,
                    "docker $verb $cname 2>/dev/null || sudo docker $verb $cname 2>/dev/null || podman $verb $cname"
                )
            }
        }
        // Bare known-service lifecycle ("restart keycloak on demo-nexus", "Himari, restart keycloak", "stop ollama on lab")
        // Prevents "restart <known-service>" from accidentally falling through to full-node RebootNode!
        Regex("(?i)\\b(restart|restrat|restar|stop|start|reload)\\s+(?:the\\s+)?([a-zA-Z0-9._-]+)").find(trimmed)?.let { m ->
            val rawVerb = m.groupValues[1].lowercase()
            val verb = if (rawVerb.startsWith("rest")) "restart" else rawVerb
            val svc = FleetInspector.sanitizeTargetArg(m.groupValues[2]).lowercase()
            if (FleetTroubleshooter.isKnownService(svc)) {
                return FleetControlIntent.ExecCommand(
                    targets,
                    "sudo systemctl $verb $svc 2>/dev/null || sudo sv $verb $svc 2>/dev/null || docker $verb $svc 2>/dev/null || sudo docker $verb $svc 2>/dev/null || podman $verb $svc"
                )
            }
        }

        // 4b. Autonomous Hybrid Service Investigation ("check keycloak on demo-nexus", "troubleshoot ward")
        val extractedSvc = FleetTroubleshooter.extractServiceHint(trimmed)
        val wantsLogsOnly = Regex("(?i)\\b(logs?|journal|dmesg)\\b").containsMatchIn(lower)
        val wantsContainersOnly = Regex("(?i)\\b(containers?|docker|podman)\\b").containsMatchIn(lower) && extractedSvc in setOf("docker", "podman", "")
        val isServiceRestart = Regex("(?i)\\b(?:restart|restrat|restar|stop|start|reload)\\s+(?:service|container|docker)\\b").containsMatchIn(lower)
        val isInstallOrUpdate = Regex("(?i)\\b(install|instal|upgrade|update|reboot|rebot|shutdown|shut\\s+down|poweroff|power\\s+off|turn\\s+off)\\b").containsMatchIn(lower)
        if (!wantsLogsOnly && !wantsContainersOnly && !isServiceRestart && !isInstallOrUpdate) {
            if (extractedSvc.isNotBlank() && Regex("(?i)\\b(check|health|status|strength|inspect|investigate|troubleshoot|verify|how(?:'s| is)|alive|running|working|up)\\b").containsMatchIn(lower)) {
                return FleetControlIntent.InvestigateNode(targets, trimmed, extractedSvc)
            }
            if (Regex("(?i)\\b(investigate|troubleshoot)\\b").containsMatchIn(lower)) {
                return FleetControlIntent.InvestigateNode(targets, trimmed, "")
            }
        }

        // 4c. Natural-language Richer Inspection Checks (Services, Hardware/GPU/Temps, Processes, Containers, Network, Logs, Storage, Deep Triage)
        Regex("(?i)\\b(?:logs?|journal)\\s+(?:for|of)\\s+([a-zA-Z0-9_.@-]+)").find(trimmed)?.let { m ->
            val svc = FleetInspector.sanitizeTargetArg(m.groupValues[1])
            if (svc.isNotBlank() && svc.lowercase() !in setOf("the", "my", "this", "that", "all", "node")) {
                return FleetControlIntent.InspectNode(targets, InspectCategory.LOGS, svc)
            }
        }
        Regex("(?i)\\b(?:show|check|get|tail|read)\\s+([a-zA-Z0-9_.@-]+)\\s+logs?\\b").find(trimmed)?.let { m ->
            val svc = FleetInspector.sanitizeTargetArg(m.groupValues[1])
            if (svc.isNotBlank() && svc.lowercase() !in setOf("the", "error", "system", "kernel", "recent", "latest", "service", "all")) {
                return FleetControlIntent.InspectNode(targets, InspectCategory.LOGS, svc)
            }
        }
        if (Regex("(?i)\\b(deep\\s+(?:check|health|scan|inspect|triage)|triage|diagnos(?:e|tics?)|why\\s+is\\b.*\\b(?:slow|lagging|sluggish|hot|high|stuck)|what(?:'s|s| is)\\s+wrong\\s+with)\\b").containsMatchIn(lower)) {
            return FleetControlIntent.InspectNode(targets, InspectCategory.TRIAGE)
        }
        if (Regex("(?i)\\b(failed\\s+(?:services?|units?)|check\\s+services?|service\\s+status|services\\s+(?:running|status|health|down)|daemons?|runit)\\b").containsMatchIn(lower)) {
            return FleetControlIntent.InspectNode(targets, InspectCategory.SERVICES)
        }
        if (Regex("(?i)\\b(temps?|temperatures?|thermals?|overheating|gpu|vram|nvidia-smi|rocm|sensors?|battery|throttl(?:ed|ing))\\b").containsMatchIn(lower)) {
            return FleetControlIntent.InspectNode(targets, InspectCategory.HARDWARE)
        }
        if (Regex("(?i)\\b(top\\s+process(?:es)?|processes|eating\\s+(?:cpu|ram|memory)|using\\s+(?:cpu|ram|memory)|high\\s+(?:cpu|load)|what(?:'s|s| is)\\s+running\\s+on|resource\\s+hogs?)\\b").containsMatchIn(lower)) {
            return FleetControlIntent.InspectNode(targets, InspectCategory.PROCESSES)
        }
        if (Regex("(?i)\\b(containers?|docker|podman)\\b").containsMatchIn(lower)) {
            return FleetControlIntent.InspectNode(targets, InspectCategory.CONTAINERS)
        }
        if (Regex("(?i)\\b(open\\s+ports?|listening\\s+ports?|check\\s+ports?|ports?\\s+(?:are\\s+)?(?:open|listening)|tailscale\\s+status|derp|relay(?:ed|ing)?|who(?:'s| is)\\s+logged\\s+in|active\\s+(?:sessions?|logins?)|network\\s+(?:ports?|sockets?|connections?))\\b").containsMatchIn(lower)) {
            return FleetControlIntent.InspectNode(targets, InspectCategory.NETWORK)
        }
        if (Regex("(?i)\\b(error\\s+logs?|system\\s+logs?|kernel\\s+(?:errors?|logs?)|recent\\s+errors?|journalctl|dmesg)\\b").containsMatchIn(lower)) {
            return FleetControlIntent.InspectNode(targets, InspectCategory.LOGS)
        }
        if (Regex("(?i)\\b(storage\\s+health|disk\\s+health|smart\\s+health|ostree|rpm-ostree\\s+status|check\\s+disks?|disk\\s+usage)\\b").containsMatchIn(lower)) {
            return FleetControlIntent.InspectNode(targets, InspectCategory.STORAGE)
        }

        // 5. Natural-language Node Shutdown / Power Off ("shut down demo-guardian", "power off shiori")
        val hasShutdownWord = Regex("(?i)\\b(shutdown|shut\\s+down|poweroff|power\\s*off|turn\\s+off|halt)\\b").containsMatchIn(lower)
        if (hasShutdownWord && !lower.contains("don't") && !lower.contains("do not")) {
            return FleetControlIntent.ShutdownNode(targets)
        }

        // 6. Natural-language Node Reboot / Restart (including typos like "restrat", "rebot", "rebooot")
        val hasRebootWord = Regex("(?i)\\b(reboot|rebooot|rebot|restart|restrat|restar|power\\s*cycle)\\b").containsMatchIn(lower)
        if (hasRebootWord && !lower.contains("don't") && !lower.contains("do not")) {
            return FleetControlIntent.RebootNode(targets)
        }

        // 7. Natural-language Package Installation ("install htop on demo-guardian", "on shiori install btop fastfetch")
        val hasInstallVerb = Regex("(?i)\\b(install|instal)\\b").containsMatchIn(lower)
        val isUpdatePhrase = Regex("(?i)\\b(?:install|instal)\\s+(?:the\\s+)?(?:system\\s+|os\\s+|pending\\s+)?(?:updates?|upadtes?|udpates?|upgrades?|patches?)\\b").containsMatchIn(lower)
        val isKeyPhrase = Regex("(?i)\\b(?:install|instal)\\s+(?:mimi'?s?\\s+|ssh\\s+)?keys?\\b").containsMatchIn(lower)
        if (hasInstallVerb && !isUpdatePhrase && !isKeyPhrase) {
            val afterInstall = Regex("(?i)\\b(?:install|instal)\\s+(?:packages?\\s+|pkg\\s+)?([a-zA-Z0-9._+\\s,-]+)")
                .find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
            val pkgs = extractSafePackages(afterInstall, targets)
            if (pkgs.isNotBlank()) {
                return FleetControlIntent.InstallPackage(targets, pkgs)
            }
        }

        // 8. Natural-language Package / System Updates ("update node xyz", "update demo-guardian", "check updates on shiori")
        val mentionsUpdates = Regex("(?i)\\b(updates?|upadtes?|udpates?|upgrades?|upgardes?|packages?|xbps|rpm-ostree|dnf|apt|pacman)\\b").containsMatchIn(lower)
        if (mentionsUpdates) {
            val isCheckOnly = Regex("(?i)\\b(check|any|pending|available|need|needs|status|list|dry[-\\s]?run)\\b").containsMatchIn(lower) &&
                !Regex("(?i)\\b(install|instal|apply|run\\s+update|perform|do\\s+the\\s+update)\\b").containsMatchIn(lower)
            val isApply = Regex("(?i)\\b(update|upadte|udpate|upgrade|upgarde|install\\s+updates?|apply\\s+updates?|patch)\\b").containsMatchIn(lower)
            if (isCheckOnly) {
                return FleetControlIntent.CheckUpdates(targets)
            } else if (isApply) {
                return FleetControlIntent.ApplyUpdates(targets)
            }
        }

        return null
    }

    /**
     * Extracts clean, shell-safe package identifiers from [raw], stripping target hostnames,
     * resident persona names, and conversational stopwords ("on", "node", "demo-guardian", etc.).
     */
    private fun extractSafePackages(raw: String, targets: List<FleetNode>): String {
        val targetTokens = buildSet {
            targets.forEach { n ->
                add(n.hostname.lowercase())
                if (n.hostname.startsWith("jupiter")) add(n.hostname.removePrefix("jupiter").lowercase())
                n.residentPersonas.forEach { p ->
                    p.lowercase().split(' ', '-').forEach { add(it) }
                }
            }
            add("jupiter")
            add("cobra")
            add("makura")
            add("rog")
            add("ally")
        }
        return raw
            .split(Regex("[\\s,]+"))
            .map { it.trim().removeSurrounding("`").removeSurrounding("'").removeSurrounding("\"") }
            .takeWhile { token -> token.lowercase() !in setOf("on", "to", "for", "in", "at", "into", "onto") }
            .filter { token ->
                val low = token.lowercase()
                token.isNotBlank() &&
                    low !in PACKAGE_STOPWORDS &&
                    low !in targetTokens &&
                    Regex("^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,62}$").matches(token)
            }
            .joinToString(" ")
    }

    /**
     * Opens an authenticated session to [node] using Mimi's key first, falling back to [password].
     */
    private fun openNodeSession(
        context: Context?,
        node: FleetNode,
        username: String?,
        password: String?,
        privateKey: String?,
        port: Int,
        timeoutMs: Int,
    ): Session {
        val effectiveKey = privateKey?.trim().orEmpty().ifBlank {
            FleetKeyManager.readExistingPrivateKey(context)
        }
        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        return if (effectiveKey.isNotBlank()) {
            runCatching {
                FleetSsh.openSession(node, user, port, password = null, privateKey = effectiveKey, timeoutMs = timeoutMs).also {
                    recoveryScope.launch {
                        runCatching { AppGraph.preferences.setFleetNodeKeyed(node.hostname, true) }
                    }
                }
            }.getOrElse { e ->
                if (!password.isNullOrBlank() && FleetSsh.isAuthFailure(e)) {
                    FleetSsh.openSession(node, user, port, password = password, privateKey = null, timeoutMs = timeoutMs)
                } else {
                    throw e
                }
            }
        } else {
            FleetSsh.openSession(node, user, port, password = password, privateKey = null, timeoutMs = timeoutMs)
        }
    }

    /**
     * Borrows a pooled SSH session to [node] via [FleetSshPool], falling back to a fresh session
     * automatically if the cached connection dropped.
     */
    private fun <T> withPooledNodeSession(
        context: Context?,
        node: FleetNode,
        username: String?,
        password: String?,
        privateKey: String?,
        port: Int,
        timeoutMs: Int,
        block: (Session, SshCryptoInfo) -> T,
    ): T {
        val effectiveKey = privateKey?.trim().orEmpty().ifBlank {
            FleetKeyManager.readExistingPrivateKey(context)
        }
        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val authMode = when {
            effectiveKey.isNotBlank() -> "key"
            !password.isNullOrBlank() -> "pass"
            else -> "none"
        }
        return FleetSshPool.withSession(
            node = node,
            user = user,
            port = port,
            authMode = authMode,
            connector = {
                openNodeSession(context, node, user, password, effectiveKey.ifBlank { null }, port, timeoutMs)
            },
            block = block,
        )
    }

    private fun isHostKeyMismatch(e: Throwable): Boolean = FleetSsh.isHostKeyMismatch(e)

    private fun isAuthFailure(e: Throwable): Boolean = FleetSsh.isAuthFailure(e)

    /**
     * Executes a shell command on an open [Session], optionally writing [stdinPassword] to stdin
     * (for `sudo -S -p ''`) and capturing exit status, stdout, and stderr.
     */
    fun execWithStdin(
        session: Session,
        command: String,
        stdinPassword: String? = null,
        timeoutMs: Int = DEFAULT_EXEC_TIMEOUT_MS,
    ): Triple<Int, String, String> {
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand(command)
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        channel.setOutputStream(out)
        channel.setErrStream(err)
        val stdinStream = if (!stdinPassword.isNullOrBlank()) channel.outputStream else null
        channel.connect(minOf(timeoutMs, FleetSsh.CONNECT_TIMEOUT_MS))

        if (stdinStream != null && !stdinPassword.isNullOrBlank()) {
            runCatching {
                stdinStream.write((stdinPassword + "\n").toByteArray(Charsets.UTF_8))
                stdinStream.flush()
                stdinStream.close()
            }
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (!channel.isClosed && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        val exitCode = if (channel.isClosed) channel.exitStatus else -1
        channel.disconnect()

        val stdoutStr = out.toString("UTF-8").trim().let {
            if (it.length > MAX_OUTPUT_CHARS) it.take(MAX_OUTPUT_CHARS) + "\n… [truncated at ${MAX_OUTPUT_CHARS} chars]" else it
        }
        val stderrStr = err.toString("UTF-8")
            .lineSequence()
            .filterNot { it.trim().startsWith("[sudo] password for") }
            .joinToString("\n")
            .trim()
            .let {
                if (it.length > MAX_OUTPUT_CHARS) it.take(MAX_OUTPUT_CHARS) + "\n… [truncated]" else it
            }

        return Triple(exitCode, stdoutStr, stderrStr)
    }

    /**
     * Executes a custom SSH command on [node] with safety guardrails and optional `sudo -S` password piping.
     */
    suspend fun executeCommand(
        context: Context?,
        node: FleetNode,
        command: String,
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        timeoutMs: Int = DEFAULT_EXEC_TIMEOUT_MS,
        grantOverseer: Boolean = true,
    ): FleetCommandResult = withContext(Dispatchers.IO) {
        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_EXEC,
                command = command,
                isOnline = false,
                error = "Security Policy Violation: ${node.ip} is outside Tailscale CGNAT (100.64.99.0/10)"
            )
        }

        FleetCommandGuard.checkBlocked(command)?.let { reason ->
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_EXEC,
                command = command,
                isOnline = true,
                exitCode = 126,
                blockedReason = reason,
                error = reason,
                summary = reason
            )
        }

        val started = System.currentTimeMillis()
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = TCP_PREFLIGHT_TIMEOUT_MS)) {
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_EXEC,
                command = command,
                isOnline = false,
                durationMs = System.currentTimeMillis() - started,
                error = "Host unreachable on Tailnet (port $port timed out)"
            )
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        try {
            val (preparedCmd, pipePass) = FleetCommandGuard.prepareSudoCommand(command, !password.isNullOrBlank())
            val cmdStart = System.currentTimeMillis()
            val (triple, crypto) = withPooledNodeSession(
                context = context,
                node = node,
                username = user,
                password = password,
                privateKey = privateKey,
                port = port,
                timeoutMs = FleetSsh.CONNECT_TIMEOUT_MS,
            ) { session, cryptoInfo ->
                if (pipePass && grantOverseer) {
                    ensureOverseerOnSession(session, node, user, password)
                }
                execWithStdin(
                    session = session,
                    command = preparedCmd,
                    stdinPassword = if (pipePass) password else null,
                    timeoutMs = timeoutMs,
                ) to cryptoInfo
            }
            val (exitCode, stdout, stderr) = triple
            val duration = System.currentTimeMillis() - cmdStart
            val sudoNeeded = FleetCommandGuard.detectSudoRequired(exitCode, stdout, stderr, FleetControlIntent.ACTION_EXEC, command)
            val combinedSummary = when {
                sudoNeeded -> "Sudo password required on ${node.hostname} (Exit $exitCode)"
                exitCode == 0 && stdout.isNotBlank() -> "Exit 0 (${duration}ms) • ${stdout.lines().size} line(s) output"
                exitCode == 0 -> "Exit 0 (${duration}ms) • Command completed with no stdout"
                else -> "Exit $exitCode (${duration}ms)" + (if (stderr.isNotBlank()) " • ${stderr.lines().first().take(90)}" else "")
            }
            FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_EXEC,
                command = command,
                isOnline = true,
                sudoRequired = sudoNeeded,
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr,
                durationMs = duration,
                summary = combinedSummary,
                kex = crypto.kex,
                pqcTier = crypto.pqcTier,
                serverVersion = crypto.serverVersion,
                port = port,
                sshUser = user,
            )
        } catch (e: Exception) {
            FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_EXEC,
                command = command,
                isOnline = true,
                authRequired = isAuthFailure(e),
                hostKeyChanged = isHostKeyMismatch(e),
                durationMs = System.currentTimeMillis() - started,
                port = port,
                sshUser = user,
                error = FleetSsh.describe(e, user),
                summary = "SSH execution failed: ${FleetSsh.describe(e, user)}"
            )
        }
    }

    /**
     * Checks or applies OS/package updates across Void Linux (`xbps`), Bazzite/Fedora Atomic (`rpm-ostree`),
     * Fedora (`dnf`), Armbian/Debian/Ubuntu (`apt-get`), and Arch (`pacman`).
     */
    suspend fun runNodeUpdate(
        context: Context?,
        node: FleetNode,
        apply: Boolean,
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        grantOverseer: Boolean = true,
    ): FleetCommandResult = withContext(Dispatchers.IO) {
        val actionType = if (apply) FleetControlIntent.ACTION_UPDATE_APPLY else FleetControlIntent.ACTION_UPDATE_CHECK
        val labelCmd = if (apply) "control-plane: update --apply" else "control-plane: update --check"

        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext FleetCommandResult(
                node = node,
                action = actionType,
                command = labelCmd,
                isOnline = false,
                error = "Security Policy Violation: ${node.ip} is outside Tailscale CGNAT"
            )
        }

        val started = System.currentTimeMillis()
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = TCP_PREFLIGHT_TIMEOUT_MS)) {
            return@withContext FleetCommandResult(
                node = node,
                action = actionType,
                command = labelCmd,
                isOnline = false,
                durationMs = System.currentTimeMillis() - started,
                error = "Host unreachable on Tailnet (port $port timed out)"
            )
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val hasPass = !password.isNullOrBlank()
        // Portable root / sudo -n / sudo -S (reusable via _MPW) / doas elevation helper
        val elevateFn = portableElevateFn(hasPass)

        // Cross-distro shell script that identifies the OS & package manager and performs a dry-run check or unattended upgrade.
        val script = if (!apply) {
            """
            $elevateFn
            cat /etc/os-release 2>/dev/null | grep -E '^(PRETTY_NAME|NAME|ID)=' | head -n 3;
            echo '___UPD_DIV___';
            if command -v xbps-install >/dev/null 2>&1; then
                echo "PKG_MGR=xbps";
                (elevate xbps-install -Sun 2>/dev/null || xbps-install -Sun 2>&1 || xbps-install -un 2>&1) | tail -n 60;
            elif command -v rpm-ostree >/dev/null 2>&1; then
                echo "PKG_MGR=rpm-ostree";
                rpm-ostree upgrade --check 2>&1 | tail -n 45;
            elif command -v dnf >/dev/null 2>&1; then
                echo "PKG_MGR=dnf";
                dnf check-update -q 2>&1 | tail -n 60;
                rc=${'$'}?;
                echo "DNF_RC=${'$'}rc";
            elif command -v apt-get >/dev/null 2>&1; then
                echo "PKG_MGR=apt";
                elevate apt-get update -qq 2>/dev/null;
                apt list --upgradable 2>/dev/null | grep -v '^Listing' | tail -n 60;
            elif command -v pacman >/dev/null 2>&1; then
                echo "PKG_MGR=pacman";
                (checkupdates 2>/dev/null || pacman -Qu 2>/dev/null) | tail -n 60;
            else
                echo "PKG_MGR=unknown";
            fi
            """.trimIndent()
        } else {
            """
            $elevateFn
            cat /etc/os-release 2>/dev/null | grep -E '^(PRETTY_NAME|NAME|ID)=' | head -n 3;
            echo '___UPD_DIV___';
            if command -v xbps-install >/dev/null 2>&1; then
                echo "PKG_MGR=xbps";
                elevate sh -c 'xbps-install -Suy xbps 2>&1; xbps-install -uy 2>&1' | tail -n 80;
            elif command -v rpm-ostree >/dev/null 2>&1; then
                echo "PKG_MGR=rpm-ostree";
                (rpm-ostree upgrade 2>&1 || elevate rpm-ostree upgrade 2>&1) | tail -n 60;
            elif command -v dnf >/dev/null 2>&1; then
                echo "PKG_MGR=dnf";
                elevate dnf upgrade -y --refresh 2>&1 | tail -n 80;
            elif command -v apt-get >/dev/null 2>&1; then
                echo "PKG_MGR=apt";
                elevate sh -c 'apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get -y -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" dist-upgrade' 2>&1 | tail -n 80;
            elif command -v pacman >/dev/null 2>&1; then
                echo "PKG_MGR=pacman";
                elevate pacman -Syu --noconfirm 2>&1 | tail -n 80;
            else
                echo "PKG_MGR=unknown";
                exit 1;
            fi
            """.trimIndent()
        }

        try {
            val timeout = if (apply) UPDATE_EXEC_TIMEOUT_MS else DEFAULT_EXEC_TIMEOUT_MS
            val (triple, crypto) = withPooledNodeSession(
                context = context,
                node = node,
                username = user,
                password = password,
                privateKey = privateKey,
                port = port,
                timeoutMs = FleetSsh.CONNECT_TIMEOUT_MS,
            ) { session, cryptoInfo ->
                if (grantOverseer) ensureOverseerOnSession(session, node, user, password)
                execWithStdin(
                    session = session,
                    command = script,
                    stdinPassword = if (hasPass) password else null,
                    timeoutMs = timeout,
                ) to cryptoInfo
            }
            val (exitCode, stdout, stderr) = triple
            val duration = System.currentTimeMillis() - started
            val parts = stdout.split("___UPD_DIV___")
            val osName = FleetSshClient.parseOsRelease(parts.getOrNull(0).orEmpty())
            FleetRegistry.recordDetectedOs(node.hostname, osName)
            val body = parts.getOrNull(1)?.trim().orEmpty()
            val lines = body.lines().map { it.trim() }.filter { it.isNotBlank() }
            val pkgMgr = lines.firstOrNull { it.startsWith("PKG_MGR=") }?.removePrefix("PKG_MGR=") ?: "linux"
            val payloadLines = lines.filterNot { it.startsWith("PKG_MGR=") || it.startsWith("DNF_RC=") || it == FleetInspector.SUDO_SENTINEL }
            val cleanOutput = payloadLines.joinToString("\n")
            val effectiveExit = if (!apply && body.contains("DNF_RC=100")) 0 else exitCode
            val sudoNeeded = FleetCommandGuard.detectSudoRequired(effectiveExit, stdout, stderr, actionType, labelCmd)

            val summary = if (sudoNeeded) {
                "$osName ($pkgMgr): Sudo password required to ${if (apply) "apply updates" else "refresh package index"}."
            } else {
                summarizeUpdateOutput(osName, pkgMgr, apply, exitCode, payloadLines, body)
            }
            FleetCommandResult(
                node = node,
                action = actionType,
                command = "$labelCmd ($osName / $pkgMgr)",
                isOnline = true,
                sudoRequired = sudoNeeded,
                exitCode = effectiveExit,
                stdout = cleanOutput.ifBlank { "No pending package output ($pkgMgr)." },
                stderr = stderr,
                durationMs = duration,
                distro = osName,
                summary = summary,
                kex = crypto.kex,
                pqcTier = crypto.pqcTier,
                serverVersion = crypto.serverVersion,
                port = port,
                sshUser = user,
            )
        } catch (e: Exception) {
            FleetCommandResult(
                node = node,
                action = actionType,
                command = labelCmd,
                isOnline = true,
                authRequired = isAuthFailure(e),
                hostKeyChanged = isHostKeyMismatch(e),
                durationMs = System.currentTimeMillis() - started,
                port = port,
                sshUser = user,
                error = FleetSsh.describe(e, user),
                summary = "Update operation failed: ${FleetSsh.describe(e, user)}"
            )
        }
    }

    private fun summarizeUpdateOutput(
        osName: String,
        pkgMgr: String,
        apply: Boolean,
        exitCode: Int,
        payloadLines: List<String>,
        rawBody: String,
    ): String {
        if (!apply) {
            return when (pkgMgr) {
                "xbps" -> {
                    val count = payloadLines.count { it.contains(" update ") || it.contains(" install ") }
                    if (count == 0) "$osName (xbps): System is up to date (0 pending packages)."
                    else "$osName (xbps): $count package(s) available for update."
                }
                "rpm-ostree" -> {
                    if (rawBody.contains("No updates available", true)) "$osName (rpm-ostree): Image is up to date."
                    else "$osName (rpm-ostree): New ostree image layer/commits available."
                }
                "dnf" -> {
                    if (rawBody.contains("DNF_RC=0") || payloadLines.isEmpty()) "$osName (dnf): System is up to date."
                    else "$osName (dnf): ${payloadLines.size} package update(s) available."
                }
                "apt" -> {
                    val count = payloadLines.count { it.contains("[upgradable", true) || it.contains("/") }
                    if (count == 0) "$osName (apt): All packages are up to date."
                    else "$osName (apt): $count upgradable package(s) pending."
                }
                "pacman" -> {
                    if (payloadLines.isEmpty()) "$osName (pacman): System is up to date."
                    else "$osName (pacman): ${payloadLines.size} package update(s) available."
                }
                else -> "$osName: Update check finished (${payloadLines.size} lines)."
            }
        } else {
            return if (exitCode == 0) {
                when (pkgMgr) {
                    "rpm-ostree" -> {
                        if (rawBody.contains("systemctl reboot", true) || rawBody.contains("Added:", true)) {
                            "$osName (rpm-ostree): Update staged! Reboot node to activate new deployment."
                        } else {
                            "$osName (rpm-ostree): No new deployment needed (already current)."
                        }
                    }
                    else -> "$osName ($pkgMgr): Updates applied successfully."
                }
            } else {
                "$osName ($pkgMgr): Update exited with code $exitCode."
            }
        }
    }

    /** Strips control-plane display prefixes/suffixes so retries/re-runs never pass `install` as a package name. */
    fun sanitizeInstallPackages(raw: String): String {
        val stripped = raw.trim()
            .removePrefix("control-plane: install ")
            .substringBefore(" (")
            .trim()
        return stripped.split(Regex("\\s+"))
            .map { it.trim() }
            .filter { Regex("^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,62}$").matches(it) }
            .joinToString(" ")
    }

    /**
     * Installs one or more packages across Void Linux (`xbps-install`), Bazzite/Fedora Atomic
     * (`rpm-ostree install --apply-live` / `brew`), Fedora (`dnf`), Armbian/Debian/Ubuntu (`apt-get`),
     * and Arch (`pacman`).
     */
    suspend fun runNodeInstall(
        context: Context?,
        node: FleetNode,
        packages: String,
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        grantOverseer: Boolean = true,
    ): FleetCommandResult = withContext(Dispatchers.IO) {
        val actionType = FleetControlIntent.ACTION_INSTALL_PKG
        val safePkgs = sanitizeInstallPackages(packages)
        val labelCmd = "control-plane: install $safePkgs"

        if (safePkgs.isBlank()) {
            return@withContext FleetCommandResult(
                node = node,
                action = actionType,
                command = labelCmd,
                isOnline = true,
                exitCode = 2,
                error = "No valid package name specified.",
                summary = "No valid package name specified."
            )
        }

        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext FleetCommandResult(
                node = node,
                action = actionType,
                command = labelCmd,
                isOnline = false,
                error = "Security Policy Violation: ${node.ip} is outside Tailscale CGNAT"
            )
        }

        val started = System.currentTimeMillis()
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = TCP_PREFLIGHT_TIMEOUT_MS)) {
            return@withContext FleetCommandResult(
                node = node,
                action = actionType,
                command = labelCmd,
                isOnline = false,
                durationMs = System.currentTimeMillis() - started,
                error = "Host unreachable on Tailnet (port $port timed out)"
            )
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val hasPass = !password.isNullOrBlank()
        val elevateFn = portableElevateFn(hasPass)

        val script = """
            $elevateFn
            cat /etc/os-release 2>/dev/null | grep -E '^(PRETTY_NAME|NAME|ID)=' | head -n 3;
            echo '___INST_DIV___';
            if command -v xbps-install >/dev/null 2>&1; then
                echo "PKG_MGR=xbps";
                elevate xbps-install -Suy $safePkgs 2>&1 | tail -n 60;
            elif command -v rpm-ostree >/dev/null 2>&1; then
                echo "PKG_MGR=rpm-ostree";
                (elevate rpm-ostree install --apply-live --idempotent -y $safePkgs 2>&1 || elevate rpm-ostree install --idempotent -y $safePkgs 2>&1) | tail -n 60;
            elif command -v dnf >/dev/null 2>&1; then
                echo "PKG_MGR=dnf";
                elevate dnf install -y $safePkgs 2>&1 | tail -n 60;
            elif command -v apt-get >/dev/null 2>&1; then
                echo "PKG_MGR=apt";
                elevate sh -c 'apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y $safePkgs' 2>&1 | tail -n 60;
            elif command -v pacman >/dev/null 2>&1; then
                echo "PKG_MGR=pacman";
                elevate pacman -S --noconfirm --needed $safePkgs 2>&1 | tail -n 60;
            else
                echo "PKG_MGR=unknown";
                exit 1;
            fi
        """.trimIndent()

        try {
            val (triple, crypto) = withPooledNodeSession(
                context = context,
                node = node,
                username = user,
                password = password,
                privateKey = privateKey,
                port = port,
                timeoutMs = FleetSsh.CONNECT_TIMEOUT_MS,
            ) { session, cryptoInfo ->
                if (grantOverseer) ensureOverseerOnSession(session, node, user, password)
                execWithStdin(
                    session = session,
                    command = script,
                    stdinPassword = if (hasPass) password else null,
                    timeoutMs = UPDATE_EXEC_TIMEOUT_MS,
                ) to cryptoInfo
            }
            val (exitCode, stdout, stderr) = triple
            val duration = System.currentTimeMillis() - started
            val parts = stdout.split("___INST_DIV___")
            val osName = FleetSshClient.parseOsRelease(parts.getOrNull(0).orEmpty())
            FleetRegistry.recordDetectedOs(node.hostname, osName)
            val body = parts.getOrNull(1)?.trim().orEmpty()
            val lines = body.lines().map { it.trim() }.filter { it.isNotBlank() }
            val pkgMgr = lines.firstOrNull { it.startsWith("PKG_MGR=") }?.removePrefix("PKG_MGR=") ?: "linux"
            val cleanOutput = lines.filterNot { it.startsWith("PKG_MGR=") || it == FleetInspector.SUDO_SENTINEL }.joinToString("\n")
            val sudoNeeded = FleetCommandGuard.detectSudoRequired(exitCode, stdout, stderr, actionType, labelCmd)
            val summary = when {
                sudoNeeded -> "$osName ($pkgMgr): Sudo password required to install `$safePkgs`."
                exitCode == 0 -> "$osName ($pkgMgr): Installed `$safePkgs` (${duration}ms)."
                else -> "$osName ($pkgMgr): Install of `$safePkgs` exited with code $exitCode."
            }
            FleetCommandResult(
                node = node,
                action = actionType,
                command = "$labelCmd ($osName / $pkgMgr)",
                isOnline = true,
                sudoRequired = sudoNeeded,
                exitCode = exitCode,
                stdout = cleanOutput,
                stderr = stderr,
                durationMs = duration,
                distro = osName,
                summary = summary,
                kex = crypto.kex,
                pqcTier = crypto.pqcTier,
                serverVersion = crypto.serverVersion,
                port = port,
                sshUser = user,
            )
        } catch (e: Exception) {
            FleetCommandResult(
                node = node,
                action = actionType,
                command = labelCmd,
                isOnline = true,
                authRequired = isAuthFailure(e),
                hostKeyChanged = isHostKeyMismatch(e),
                durationMs = System.currentTimeMillis() - started,
                port = port,
                sshUser = user,
                error = FleetSsh.describe(e, user),
                summary = "Package install failed: ${FleetSsh.describe(e, user)}"
            )
        }
    }

    /**
     * Step 1 of Node Reboot: captures current `boot_id` and dispatches a detached background reboot
     * (`sleep 2; systemctl reboot || loginctl reboot || reboot`) so the SSH channel closes cleanly.
     */
    suspend fun triggerReboot(
        context: Context?,
        node: FleetNode,
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        grantOverseer: Boolean = true,
    ): FleetCommandResult = withContext(Dispatchers.IO) {
        val cmdLabel = "control-plane: reboot --graceful --reconnect"
        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_REBOOT,
                command = cmdLabel,
                isOnline = false,
                rebootState = "FAILED",
                error = "Security Policy Violation: ${node.ip} is outside Tailscale CGNAT"
            )
        }

        val started = System.currentTimeMillis()
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = TCP_PREFLIGHT_TIMEOUT_MS)) {
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_REBOOT,
                command = cmdLabel,
                isOnline = false,
                rebootState = "FAILED",
                durationMs = System.currentTimeMillis() - started,
                error = "Host is currently unreachable on Tailnet (port $port timed out)"
            )
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val hasPass = !password.isNullOrBlank()
        val elevateFn = portableElevateFn(hasPass)

        val script = """
            $elevateFn
            cat /proc/sys/kernel/random/boot_id 2>/dev/null || echo 'UNKNOWN_BOOT';
            echo '___BOOT_DIV___';
            cat /etc/os-release 2>/dev/null | grep -E '^(PRETTY_NAME|NAME|ID)=' | head -n 3;
            echo '___BOOT_DIV___';
            elevate sh -c 'nohup sh -c "sleep 2; (command -v systemctl >/dev/null 2>&1 && systemctl reboot) || (command -v loginctl >/dev/null 2>&1 && loginctl reboot) || (command -v reboot >/dev/null 2>&1 && reboot) || /sbin/reboot || /usr/sbin/reboot" >/dev/null 2>&1 & echo MIMI_REBOOT_DISPATCHED'
        """.trimIndent()

        var session: Session? = null
        try {
            session = openNodeSession(context, node, user, password, privateKey, port, FleetSsh.CONNECT_TIMEOUT_MS)
            val crypto = FleetSsh.inspectAndRecordCrypto(node.hostname, session)
            if (grantOverseer) ensureOverseerOnSession(session, node, user, password)
            val (exitCode, stdout, stderr) = execWithStdin(
                session = session,
                command = script,
                stdinPassword = if (hasPass) password else null,
                timeoutMs = 15_000,
            )
            val duration = System.currentTimeMillis() - started
            val sections = stdout.split("___BOOT_DIV___").map { it.trim() }
            val bootIdBefore = sections.getOrNull(0)?.lines()?.firstOrNull()?.trim().orEmpty()
            val osName = FleetSshClient.parseOsRelease(sections.getOrNull(1).orEmpty())
            val dispatched = stdout.contains("MIMI_REBOOT_DISPATCHED")

            if (dispatched) {
                // Evict cached SSH sessions and PQC HTTP forwards for this host immediately.
                FleetSshPool.invalidateHost(node.ip)
                runCatching { AppGraph.pqcTunnels.invalidateHost(node.ip) }
                FleetCommandResult(
                    node = node,
                    action = FleetControlIntent.ACTION_REBOOT,
                    command = cmdLabel,
                    isOnline = true,
                    exitCode = 0,
                    stdout = "Reboot signal accepted on ${node.hostname} ($osName).\nPre-reboot boot_id: ${bootIdBefore.take(18)}…\nWaiting for kernel shutdown and Tailnet reconnect…",
                    stderr = stderr,
                    durationMs = duration,
                    distro = osName,
                    rebootState = "DISPATCHED",
                    bootIdBefore = bootIdBefore,
                    kex = crypto.kex,
                    pqcTier = crypto.pqcTier,
                    serverVersion = crypto.serverVersion,
                    port = port,
                    sshUser = user,
                    summary = "Reboot dispatched to ${node.hostname} ($osName) — watching for Tailnet reconnect…"
                )
            } else {
                FleetCommandResult(
                    node = node,
                    action = FleetControlIntent.ACTION_REBOOT,
                    command = cmdLabel,
                    isOnline = true,
                    sudoRequired = true,
                    exitCode = if (exitCode == 0) 1 else exitCode,
                    stdout = stdout.replace(FleetInspector.SUDO_SENTINEL, "").trim(),
                    stderr = stderr,
                    durationMs = duration,
                    distro = osName,
                    rebootState = "FAILED",
                    bootIdBefore = bootIdBefore,
                    kex = crypto.kex,
                    pqcTier = crypto.pqcTier,
                    serverVersion = crypto.serverVersion,
                    port = port,
                    sshUser = user,
                    error = stderr.ifBlank { "Sudo password required to reboot ${node.hostname}." },
                    summary = "Sudo password required to reboot ${node.hostname}."
                )
            }
        } catch (e: Exception) {
            FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_REBOOT,
                command = cmdLabel,
                isOnline = true,
                authRequired = isAuthFailure(e),
                hostKeyChanged = isHostKeyMismatch(e),
                rebootState = "FAILED",
                durationMs = System.currentTimeMillis() - started,
                port = port,
                sshUser = user,
                error = FleetSsh.describe(e, user),
                summary = "Reboot failed: ${FleetSsh.describe(e, user)}"
            )
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    /**
     * Dispatches a graceful cross-distro poweroff (`systemctl poweroff || loginctl poweroff || poweroff || shutdown -h now`)
     * detached in the background so the SSH channel closes cleanly. Evicts cached SSH & PQC tunnels.
     */
    suspend fun triggerShutdown(
        context: Context?,
        node: FleetNode,
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        grantOverseer: Boolean = true,
    ): FleetCommandResult = withContext(Dispatchers.IO) {
        val cmdLabel = "control-plane: shutdown --graceful"
        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_SHUTDOWN,
                command = cmdLabel,
                isOnline = false,
                rebootState = "FAILED",
                error = "Security Policy Violation: ${node.ip} is outside Tailscale CGNAT"
            )
        }

        val started = System.currentTimeMillis()
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = TCP_PREFLIGHT_TIMEOUT_MS)) {
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_SHUTDOWN,
                command = cmdLabel,
                isOnline = false,
                rebootState = "FAILED",
                durationMs = System.currentTimeMillis() - started,
                error = "Host is currently unreachable on Tailnet (port $port timed out)"
            )
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val hasPass = !password.isNullOrBlank()
        val elevateFn = portableElevateFn(hasPass)

        val script = """
            $elevateFn
            cat /etc/os-release 2>/dev/null | grep -E '^(PRETTY_NAME|NAME|ID)=' | head -n 3;
            echo '___SHUT_DIV___';
            elevate sh -c 'nohup sh -c "sleep 2; (command -v systemctl >/dev/null 2>&1 && systemctl poweroff) || (command -v loginctl >/dev/null 2>&1 && loginctl poweroff) || (command -v poweroff >/dev/null 2>&1 && poweroff) || /sbin/shutdown -h now || /usr/sbin/shutdown -h now" >/dev/null 2>&1 & echo MIMI_SHUTDOWN_DISPATCHED'
        """.trimIndent()

        var session: Session? = null
        try {
            session = openNodeSession(context, node, user, password, privateKey, port, FleetSsh.CONNECT_TIMEOUT_MS)
            val crypto = FleetSsh.inspectAndRecordCrypto(node.hostname, session)
            if (grantOverseer) ensureOverseerOnSession(session, node, user, password)
            val (exitCode, stdout, stderr) = execWithStdin(
                session = session,
                command = script,
                stdinPassword = if (hasPass) password else null,
                timeoutMs = 15_000,
            )
            val duration = System.currentTimeMillis() - started
            val sections = stdout.split("___SHUT_DIV___").map { it.trim() }
            val osName = FleetSshClient.parseOsRelease(sections.getOrNull(0).orEmpty())
            FleetRegistry.recordDetectedOs(node.hostname, osName)
            val dispatched = stdout.contains("MIMI_SHUTDOWN_DISPATCHED")

            if (dispatched) {
                FleetSshPool.invalidateHost(node.ip)
                runCatching { AppGraph.pqcTunnels.invalidateHost(node.ip) }
                FleetCommandResult(
                    node = node,
                    action = FleetControlIntent.ACTION_SHUTDOWN,
                    command = cmdLabel,
                    isOnline = true,
                    exitCode = 0,
                    stdout = "Graceful poweroff signal accepted on ${node.hostname} ($osName).\nNode is shutting down now and will go offline on Tailnet.",
                    stderr = stderr,
                    durationMs = duration,
                    distro = osName,
                    rebootState = "SHUTDOWN_DISPATCHED",
                    kex = crypto.kex,
                    pqcTier = crypto.pqcTier,
                    serverVersion = crypto.serverVersion,
                    port = port,
                    sshUser = user,
                    summary = "Graceful shutdown dispatched to ${node.hostname} ($osName)."
                )
            } else {
                FleetCommandResult(
                    node = node,
                    action = FleetControlIntent.ACTION_SHUTDOWN,
                    command = cmdLabel,
                    isOnline = true,
                    sudoRequired = true,
                    exitCode = if (exitCode == 0) 1 else exitCode,
                    stdout = stdout.replace(FleetInspector.SUDO_SENTINEL, "").trim(),
                    stderr = stderr,
                    durationMs = duration,
                    distro = osName,
                    rebootState = "FAILED",
                    kex = crypto.kex,
                    pqcTier = crypto.pqcTier,
                    serverVersion = crypto.serverVersion,
                    port = port,
                    sshUser = user,
                    error = stderr.ifBlank { "Sudo password required to shut down ${node.hostname}." },
                    summary = "Sudo password required to shut down ${node.hostname}."
                )
            }
        } catch (e: Exception) {
            FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_SHUTDOWN,
                command = cmdLabel,
                isOnline = true,
                authRequired = isAuthFailure(e),
                hostKeyChanged = isHostKeyMismatch(e),
                rebootState = "FAILED",
                durationMs = System.currentTimeMillis() - started,
                port = port,
                sshUser = user,
                error = FleetSsh.describe(e, user),
                summary = "Shutdown failed: ${FleetSsh.describe(e, user)}"
            )
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    /**
     * Read-only zero-touch Hybrid PQC audit for a single node: verifies negotiated SSH KEX
     * (`mlkem768x25519` / `sntrup761x25519` / classical), cipher, OpenSSH banner, TOFU host-key
     * pin status, and whether TCP forwarding is allowed for zero-touch HTTP wrapping.
     */
    suspend fun runPqcAudit(
        context: Context?,
        node: FleetNode,
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
    ): FleetCommandResult = withContext(Dispatchers.IO) {
        val cmdLabel = "control-plane: pqc-audit --zero-touch"
        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_PQC_AUDIT,
                command = cmdLabel,
                isOnline = false,
                error = "Security Policy Violation: ${node.ip} is outside Tailscale CGNAT"
            )
        }

        val started = System.currentTimeMillis()
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = TCP_PREFLIGHT_TIMEOUT_MS)) {
            return@withContext FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_PQC_AUDIT,
                command = cmdLabel,
                isOnline = false,
                durationMs = System.currentTimeMillis() - started,
                port = port,
                error = "Host unreachable on Tailnet (port $port timed out)"
            )
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        try {
            val (triple, crypto) = withPooledNodeSession(
                context = context,
                node = node,
                username = user,
                password = password,
                privateKey = privateKey,
                port = port,
                timeoutMs = FleetSsh.CONNECT_TIMEOUT_MS,
            ) { session, cryptoInfo ->
                val script = "(ssh -V 2>&1 || true); echo '___PQC_DIV___'; " +
                    "(sshd -T 2>/dev/null | grep -iE '^(kexalgorithms|allowtcpforwarding) ' || true)"
                execWithStdin(session, script, timeoutMs = 8_000) to cryptoInfo
            }
            val (_, stdout, stderr) = triple
            val duration = System.currentTimeMillis() - started
            val sections = stdout.split("___PQC_DIV___")
            val sshVer = sections.getOrNull(0)?.trim().orEmpty().ifBlank { crypto.serverVersion }
            val sshdInfo = sections.getOrNull(1)?.trim().orEmpty()
            val pin = FleetHostKeyStore.shared().getPinFor(node.ip, port)
            val tcpFwdBlocked = sshdInfo.contains("allowtcpforwarding no", ignoreCase = true)

            val tierLabel = if (crypto.isHybridPqc) "HYBRID PQC (${crypto.pqcTier})" else "CLASSICAL (${crypto.kex.ifBlank { "unknown" }})"
            val outBody = buildString {
                append("Transport KEX : ${crypto.kex.ifBlank { "unknown" }} [$tierLabel]\n")
                append("Cipher        : ${crypto.cipher.ifBlank { "default" }}\n")
                append("Server Banner : ${crypto.serverVersion.ifBlank { sshVer }}\n")
                append("Host Key Pin  : ${pin?.let { "${it.keyType} ${it.sha256Fingerprint} (TOFU pinned)" } ?: "unpinned"}\n")
                append("Zero-Touch Fwd: ${if (tcpFwdBlocked) "AllowTcpForwarding=no (use PQC Bastion)" else "Ready (direct-tcpip)"}\n")
                if (sshdInfo.isNotBlank()) {
                    append("\n[sshd]\n").append(sshdInfo)
                }
            }
            val summary = "${node.hostname}: $tierLabel • ${if (pin != null) "TOFU pinned" else "unpinned"}"
            FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_PQC_AUDIT,
                command = cmdLabel,
                isOnline = true,
                exitCode = 0,
                stdout = outBody,
                stderr = stderr,
                durationMs = duration,
                kex = crypto.kex,
                pqcTier = crypto.pqcTier,
                serverVersion = crypto.serverVersion,
                port = port,
                sshUser = user,
                summary = summary,
            )
        } catch (e: Exception) {
            FleetCommandResult(
                node = node,
                action = FleetControlIntent.ACTION_PQC_AUDIT,
                command = cmdLabel,
                isOnline = true,
                authRequired = isAuthFailure(e),
                hostKeyChanged = isHostKeyMismatch(e),
                durationMs = System.currentTimeMillis() - started,
                port = port,
                sshUser = user,
                error = FleetSsh.describe(e, user),
                summary = "PQC audit failed: ${FleetSsh.describe(e, user)}"
            )
        }
    }

    /**
     * Step 2 of Node Reboot: Polls [node] after `triggerReboot` until the host comes back online
     * with a new kernel `boot_id` (or fresh uptime), invoking [onStateUpdate] at each stage.
     */
    suspend fun awaitRebootRecovery(
        context: Context?,
        initial: FleetCommandResult,
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        maxWaitSeconds: Int = 180,
        onStateUpdate: suspend (FleetCommandResult, FleetTelemetry?) -> Unit = { _, _ -> },
    ): FleetCommandResult = withContext(Dispatchers.IO) {
        if (initial.rebootState != "DISPATCHED") return@withContext initial
        val node = initial.node
        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val startMs = System.currentTimeMillis()

        // Wait 3.5 seconds for the background `sleep 2; reboot` to tear down sshd
        delay(3500L)

        var sawOffline = false
        val deadline = startMs + maxWaitSeconds * 1000L

        while (System.currentTimeMillis() < deadline) {
            val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000L).toInt()
            val reachable = FleetSsh.tcpReachable(node.ip, port, timeoutMs = 2000)

            if (!reachable) {
                sawOffline = true
                val progress = initial.copy(
                    isOnline = false,
                    rebootState = "REBOOTING",
                    recoverySeconds = elapsedSec,
                    stdout = "Host ${node.hostname} is down for reboot (${elapsedSec}s elapsed).\nPolling Tailnet IP ${node.ip}:$port every 4s for recovery…",
                    summary = "Rebooting ${node.hostname} (${elapsedSec}s elapsed — waiting for Tailnet reconnect)…"
                )
                onStateUpdate(progress, null)
                delay(4000L)
                continue
            }

            // TCP port 22 is open: check if boot_id changed (or if we already saw it go offline)
            var session: Session? = null
            try {
                session = openNodeSession(context, node, user, password, privateKey, port, timeoutMs = 5000)
                val (bootIdNow, _) = FleetSsh.exec(session, "cat /proc/sys/kernel/random/boot_id 2>/dev/null", timeoutMs = 4000)
                val cleanBootNow = bootIdNow.lines().firstOrNull()?.trim().orEmpty()
                val bootChanged = cleanBootNow.isNotBlank() &&
                    initial.bootIdBefore.isNotBlank() &&
                    cleanBootNow != initial.bootIdBefore

                if (bootChanged || sawOffline || elapsedSec >= 12) {
                    session.disconnect()
                    session = null
                    val postTelemetry = FleetSshClient.probe(
                        node = node,
                        username = user,
                        password = password,
                        privateKey = privateKey,
                        port = port,
                        context = context,
                        sshTimeoutMs = 6000,
                    )
                    val totalSec = ((System.currentTimeMillis() - startMs) / 1000L).toInt().coerceAtLeast(1)
                    val recovered = initial.copy(
                        isOnline = true,
                        exitCode = 0,
                        rebootState = "RECOVERED",
                        bootIdAfter = cleanBootNow,
                        recoverySeconds = totalSec,
                        stdout = buildString {
                            append("✓ ${node.hostname} reconnected on Tailnet in ${totalSec}s!\n")
                            if (bootChanged) {
                                append("New kernel boot_id verified: ${cleanBootNow.take(18)}…\n")
                            }
                            append("Uptime: ${postTelemetry.uptime} • Load: ${postTelemetry.loadAvg} • ")
                            append("RAM: ${postTelemetry.memUsedMb}/${postTelemetry.memTotalMb} MB (${postTelemetry.memPct}%)")
                        },
                        summary = "${node.hostname} rebooted and reconnected in ${totalSec}s (${postTelemetry.uptime})"
                    )
                    onStateUpdate(recovered, postTelemetry)
                    return@withContext recovered
                }
            } catch (_: Exception) {
                sawOffline = true
            } finally {
                runCatching { session?.disconnect() }
            }

            val waitingShutdown = initial.copy(
                isOnline = false,
                rebootState = "GOING_DOWN",
                recoverySeconds = elapsedSec,
                stdout = "Stopping services on ${node.hostname} (${elapsedSec}s elapsed)…",
                summary = "Shutting down ${node.hostname} (${elapsedSec}s)…"
            )
            onStateUpdate(waitingShutdown, null)
            delay(3000L)
        }

        val timeoutSec = ((System.currentTimeMillis() - startMs) / 1000L).toInt()
        val timedOut = initial.copy(
            isOnline = false,
            rebootState = "TIMEOUT",
            recoverySeconds = timeoutSec,
            error = "Node did not reconnect within ${maxWaitSeconds}s after reboot.",
            stdout = "Reboot was dispatched to ${node.hostname}, but port $port on ${node.ip} did not respond within ${maxWaitSeconds}s.",
            summary = "${node.hostname} has not yet reconnected after ${maxWaitSeconds}s."
        )
        onStateUpdate(timedOut, null)
        timedOut
    }

    /**
     * Reusable shell elevation helper: reads a single password line from stdin into `_MPW` once
     * (never exposing it on the command line) so scripts with multiple `elevate` calls work reliably,
     * and prints [FleetInspector.SUDO_SENTINEL] when privilege is missing.
     */
    private fun portableElevateFn(hasPass: Boolean): String = """
        _MPW=""
        ${if (hasPass) "IFS= read -r _MPW || true;" else ""}
        elevate() {
            if [ "${'$'}(id -u)" -eq 0 ]; then "${'$'}@";
            elif command -v sudo >/dev/null 2>&1 && sudo -n true 2>/dev/null; then sudo -n "${'$'}@";
            elif [ -n "${'$'}_MPW" ] && command -v sudo >/dev/null 2>&1; then
                if printf '%s\n' "${'$'}_MPW" | sudo -S -p '' -v 2>/dev/null; then
                    printf '%s\n' "${'$'}_MPW" | sudo -S -p '' "${'$'}@"
                else
                    _MPW=""
                    echo "${FleetInspector.SUDO_SENTINEL}"
                    echo "sudo: incorrect password for ${'$'}(whoami)" >&2
                    return 126
                fi
            elif command -v doas >/dev/null 2>&1; then doas "${'$'}@";
            elif command -v sudo >/dev/null 2>&1; then sudo -n "${'$'}@" || { echo "${FleetInspector.SUDO_SENTINEL}"; return 126; };
            else "${'$'}@"; fi
        }
    """.trimIndent()

    /**
     * Runs a structured cross-distro deep inspection ([InspectCategory]) on [node] over pooled SSH.
     * Automatically detects when `sudo` elevation is required and sets `sudoRequired = true` so the
     * UI can prompt the user for a one-time or persistent sudo password.
     */
    suspend fun runInspect(
        context: Context?,
        node: FleetNode,
        category: InspectCategory,
        targetArg: String = "",
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        grantOverseer: Boolean = true,
    ): FleetCommandResult = withContext(Dispatchers.IO) {
        val cleanArg = FleetInspector.sanitizeTargetArg(targetArg)
        val cmdLabel = buildString {
            append("inspect: ").append(category.name.lowercase())
            if (cleanArg.isNotBlank()) append(" ").append(cleanArg)
        }

        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext FleetCommandResult(
                node = node,
                action = category.actionType,
                command = cmdLabel,
                inspectArg = cleanArg,
                isOnline = false,
                error = "Security Policy Violation: ${node.ip} is outside Tailscale CGNAT"
            )
        }

        val started = System.currentTimeMillis()
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = TCP_PREFLIGHT_TIMEOUT_MS)) {
            return@withContext FleetCommandResult(
                node = node,
                action = category.actionType,
                command = cmdLabel,
                inspectArg = cleanArg,
                isOnline = false,
                durationMs = System.currentTimeMillis() - started,
                port = port,
                error = "Host unreachable on Tailnet (port $port timed out)"
            )
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val hasPass = !password.isNullOrBlank()
        val script = FleetInspector.buildScript(category, hasPassword = hasPass, targetArg = cleanArg)

        try {
            val (triple, crypto) = withPooledNodeSession(
                context = context,
                node = node,
                username = user,
                password = password,
                privateKey = privateKey,
                port = port,
                timeoutMs = FleetSsh.CONNECT_TIMEOUT_MS,
            ) { session, cryptoInfo ->
                if (hasPass && grantOverseer) {
                    ensureOverseerOnSession(session, node, user, password)
                }
                execWithStdin(
                    session = session,
                    command = script,
                    stdinPassword = if (hasPass) password else null,
                    timeoutMs = DEFAULT_EXEC_TIMEOUT_MS,
                ) to cryptoInfo
            }
            val (exitCode, rawStdout, stderr) = triple
            val duration = System.currentTimeMillis() - started
            val sudoNeeded = FleetCommandGuard.detectSudoRequired(exitCode, rawStdout, stderr, category.actionType, cmdLabel)
            val parts = rawStdout.split(FleetInspector.DIVIDER)
            val osName = FleetSshClient.parseOsRelease(parts.getOrNull(0).orEmpty())
            FleetRegistry.recordDetectedOs(node.hostname, osName)
            val body = parts.getOrNull(1).orEmpty()
                .lineSequence()
                .filterNot { it.trim() == FleetInspector.SUDO_SENTINEL }
                .joinToString("\n")
                .trim()
            val summary = FleetInspector.summarize(category, osName, body, sudoNeeded, cleanArg)

            FleetCommandResult(
                node = node,
                action = category.actionType,
                command = cmdLabel,
                inspectArg = cleanArg,
                isOnline = true,
                sudoRequired = sudoNeeded,
                exitCode = exitCode,
                stdout = body.ifBlank { "No diagnostic output returned." },
                stderr = stderr,
                durationMs = duration,
                distro = osName,
                summary = summary,
                kex = crypto.kex,
                pqcTier = crypto.pqcTier,
                serverVersion = crypto.serverVersion,
                port = port,
                sshUser = user,
            )
        } catch (e: Exception) {
            FleetCommandResult(
                node = node,
                action = category.actionType,
                command = cmdLabel,
                inspectArg = cleanArg,
                isOnline = true,
                authRequired = isAuthFailure(e),
                hostKeyChanged = isHostKeyMismatch(e),
                durationMs = System.currentTimeMillis() - started,
                port = port,
                sshUser = user,
                error = FleetSsh.describe(e, user),
                summary = "Inspection failed: ${FleetSsh.describe(e, user)}"
            )
        }
    }
}
