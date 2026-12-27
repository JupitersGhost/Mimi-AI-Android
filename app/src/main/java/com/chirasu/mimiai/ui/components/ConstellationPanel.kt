package com.chirasu.mimiai.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.crypto.BiometricGate
import com.chirasu.mimiai.data.ChirasuCardDeck
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.network.FleetCommandResult
import com.chirasu.mimiai.network.FleetControlIntent
import com.chirasu.mimiai.network.FleetControlPlane
import com.chirasu.mimiai.network.FleetHostKeyStore
import com.chirasu.mimiai.network.FleetKeyManager
import com.chirasu.mimiai.network.FleetOverseer2
import com.chirasu.mimiai.network.FleetPinger
import com.chirasu.mimiai.worker.FleetWatchdogWorker
import com.chirasu.mimiai.network.FleetSsh
import com.chirasu.mimiai.network.FleetSshClient
import com.chirasu.mimiai.network.FleetSshPool
import com.chirasu.mimiai.network.FleetTelemetry
import com.chirasu.mimiai.network.HeadscaleController
import com.chirasu.mimiai.network.InspectCategory
import com.chirasu.mimiai.network.NetworkDiscoveryEngine
import com.chirasu.mimiai.network.PingResult
import com.chirasu.mimiai.network.SshCryptoInfo
import com.chirasu.mimiai.network.TailnetAutoSync
import com.chirasu.mimiai.network.TailnetGuard
import com.chirasu.mimiai.network.TailnetState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val HISTORY_SAMPLES = 24
private val AUTO_PING_OPTIONS = listOf(0, 5, 10, 30, 60, 300)

private val AccentGreen = Color(0xFF00E676)
private val AccentCyan = Color(0xFF00E5FF)
private val AccentAmber = Color(0xFFFFB300)
private val AccentRed = Color(0xFFFF5252)

/**
 * The Constellation control plane: everything for the Linux fleet on the Headscale mesh.
 *
 * 1. **Live monitor** — fleet summary, optional ping sweep every N seconds (only while this
 *    page is on screen, so it never drains the battery in the background), and a node list
 *    with latency history. Tap a node to manage it inline.
 * 2. **Access & keys** — the shared fleet password, "Apply to All Devices", and Mimi's public
 *    key for key-only hosts. Each node is signed into with its own account
 *    (demo-exit-01 → shiori, …). Already-keyed nodes are skipped; per-node Force Re-deploy
 *    is the manual override. This only manages credentials — it never touches companions.
 */
@Composable
fun ConstellationPanel(
    onRequestSitRep: (() -> Unit)? = null,
    onRequestPqcAudit: (() -> Unit)? = null,
    onRequestUpdateSweep: (() -> Unit)? = null,
    onAskResident: ((FleetNode, String) -> Unit)? = null,
    onOpenResidentTab: ((FleetNode, String) -> Unit)? = null,
    onSummonResidentToBridge: ((FleetNode, String) -> Unit)? = null,
    onOpenTerminalSftp: ((FleetNode, Int) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val prefs = AppGraph.preferences
    val nodes by FleetRegistry.nodesFlow.collectAsStateWithLifecycle()

    val savedPass by prefs.fleetSshPassword.collectAsStateWithLifecycle(initialValue = "")
    val savedPort by prefs.fleetSshPort.collectAsStateWithLifecycle(initialValue = 22)
    val keyedNodes by prefs.fleetKeyedNodes.collectAsStateWithLifecycle(initialValue = emptySet())
    val nodeAccounts by prefs.fleetNodeAccounts.collectAsStateWithLifecycle(initialValue = emptyMap())
    val autoPingSec by prefs.fleetAutoPingSec.collectAsStateWithLifecycle(initialValue = 0)
    val confirmDestructive by prefs.fleetConfirmDestructive.collectAsStateWithLifecycle(initialValue = true)
    val pqcWrapMode by prefs.pqcWrapMode.collectAsStateWithLifecycle(initialValue = "AUTO")
    val pqcBastionHost by prefs.pqcBastionHost.collectAsStateWithLifecycle(initialValue = "demo-bastion")
    val cryptoByHost by FleetSsh.lastCryptoByHost.collectAsStateWithLifecycle()
    val pinnedKeys by FleetHostKeyStore.shared().pinnedKeys.collectAsStateWithLifecycle()
    val routeTunnels by AppGraph.pqcTunnels.routeStatuses.collectAsStateWithLifecycle()
    val vaultStatus by AppGraph.sudoVault.status.collectAsStateWithLifecycle()
    val watchdogEnabled by prefs.fleetWatchdogEnabled.collectAsStateWithLifecycle(initialValue = false)
    val watchdogInterval by prefs.fleetWatchdogIntervalMin.collectAsStateWithLifecycle(initialValue = 15)

    var passField by remember(savedPass) { mutableStateOf(savedPass) }
    var passVisible by remember { mutableStateOf(false) }
    var expandedHost by remember { mutableStateOf<String?>(null) }
    var credentialHost by remember { mutableStateOf<String?>(null) }
    var accountOverride by remember { mutableStateOf("") }
    var credentialAccount by remember { mutableStateOf("") }
    var nodePickerOpen by remember { mutableStateOf(false) }
    var bastionPickerOpen by remember { mutableStateOf(false) }
    var confirmClearPins by remember { mutableStateOf(false) }
    var confirmWipeVault by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var isPingingAll by remember { mutableStateOf(false) }
    var isSyncingTailnet by remember { mutableStateOf(false) }
    var isDeployingToAll by remember { mutableStateOf(false) }
    var deployingHost by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    var showPubKey by remember { mutableStateOf(false) }

    val pingResults = remember { mutableStateMapOf<String, PingResult>() }
    val sshResults = remember { mutableStateMapOf<String, FleetTelemetry>() }
    val controlResults = remember { mutableStateMapOf<String, com.chirasu.mimiai.network.FleetCommandResult>() }
    val deepVitals = remember { mutableStateMapOf<String, FleetOverseer2.NodeDeepVitals>() }
    var vitalsBusyHost by remember { mutableStateOf<String?>(null) }
    var broadcastSelectedHosts by remember { mutableStateOf<Set<String>>(emptySet()) }
    var broadcastCmd by remember { mutableStateOf("uptime && free -h | awk 'NR==2{print \$3\"/\"\$2}'") }
    var broadcastRunning by remember { mutableStateOf(false) }
    var broadcastResults by remember { mutableStateOf<List<FleetOverseer2.BroadcastNodeResult>>(emptyList()) }
    var probingHost by remember { mutableStateOf<String?>(null) }
    var controlBusyHost by remember { mutableStateOf<String?>(null) }
    /** Last N ping samples per node (null = no reply), oldest first. */
    val history = remember { mutableStateMapOf<String, List<Long?>>() }
    /** hostname -> last deploy failure reason (cleared on success). */
    val deployErrors = remember { mutableStateMapOf<String, String>() }
    var lastSweepAt by remember { mutableStateOf(0L) }
    var nowTick by remember { mutableStateOf(System.currentTimeMillis()) }

    val tailnetStatus by TailnetGuard.status.collectAsStateWithLifecycle()
    val vpnActive = tailnetStatus.isConnectedOrReachable
    var activeSection by remember { mutableStateOf(0) } // 0 = Nodes, 1 = SSH & Keys, 2 = PQC & Safety
    var portField by remember(savedPort) { mutableStateOf(savedPort.toString()) }

    fun record(results: Map<String, PingResult>) {
        pingResults.putAll(results)
        results.forEach { (host, r) ->
            history[host] = ((history[host] ?: emptyList()) + (if (r.isReachable) r.latencyMs else null))
                .takeLast(HISTORY_SAMPLES)
        }
        lastSweepAt = System.currentTimeMillis()
    }

    // "Updated Ns ago" ticker + one-shot initial ping sweep on tab open (never blocked by false-negative Android VPN flags).
    LaunchedEffect(Unit) {
        launch {
            TailnetGuard.refreshStatus(context)
            if (pingResults.isEmpty()) {
                isPingingAll = true
                record(FleetPinger.pingConstellation(nodes, sshPort = savedPort))
                isPingingAll = false
            }
        }
        while (true) {
            nowTick = System.currentTimeMillis()
            delay(1000L)
        }
    }

    fun resolvedUserFor(target: FleetNode): String =
        if (expandedHost == target.hostname && accountOverride.isNotBlank()) {
            accountOverride.trim()
        } else {
            nodeAccounts[target.hostname]?.takeIf { it.isNotBlank() } ?: target.defaultUser
        }

    fun probeOneSsh(target: FleetNode) {
        val user = resolvedUserFor(target)
        probingHost = target.hostname
        scope.launch {
            val t = FleetSshClient.probe(
                node = target,
                username = user,
                password = if (target.hostname in keyedNodes) null else passField.takeIf { it.isNotBlank() },
                port = savedPort,
                context = context,
                sshTimeoutMs = 5000,
            )
            sshResults[target.hostname] = t
            probingHost = null
        }
    }

    fun runNodeCustomCommand(target: FleetNode, cmd: String) {
        if (cmd.isBlank()) return
        val user = resolvedUserFor(target)
        controlBusyHost = target.hostname
        scope.launch {
            val sudoPw = withContext(Dispatchers.IO) {
                FleetControlPlane.resolveSudoPassword(target.hostname, passField.takeIf { it.isNotBlank() })
            }
            val res = FleetControlPlane.executeCommand(
                context = context,
                node = target,
                command = cmd,
                username = user,
                password = sudoPw,
                port = savedPort,
            )
            controlResults[target.hostname] = res
            controlBusyHost = null
        }
    }

    fun runNodeUpdateAction(target: FleetNode, apply: Boolean) {
        val user = resolvedUserFor(target)
        controlBusyHost = target.hostname
        scope.launch {
            val sudoPw = withContext(Dispatchers.IO) {
                FleetControlPlane.resolveSudoPassword(target.hostname, passField.takeIf { it.isNotBlank() })
            }
            val res = FleetControlPlane.runNodeUpdate(
                context = context,
                node = target,
                apply = apply,
                username = user,
                password = sudoPw,
                port = savedPort,
            )
            controlResults[target.hostname] = res
            controlBusyHost = null
        }
    }

    fun runNodePqcAudit(target: FleetNode) {
        val user = resolvedUserFor(target)
        controlBusyHost = target.hostname
        scope.launch {
            val res = FleetControlPlane.runPqcAudit(
                context = context,
                node = target,
                username = user,
                password = if (target.hostname in keyedNodes) null else passField.takeIf { it.isNotBlank() },
                port = savedPort,
            )
            controlResults[target.hostname] = res
            controlBusyHost = null
        }
    }

    fun runNodeInspect(target: FleetNode, category: InspectCategory, targetArg: String = "") {
        val user = resolvedUserFor(target)
        controlBusyHost = target.hostname
        scope.launch {
            val sudoPw = withContext(Dispatchers.IO) {
                FleetControlPlane.resolveSudoPassword(target.hostname, passField.takeIf { it.isNotBlank() })
            }
            val res = FleetControlPlane.runInspect(
                context = context,
                node = target,
                category = category,
                targetArg = targetArg,
                username = user,
                password = sudoPw,
                port = savedPort,
            )
            controlResults[target.hostname] = res
            controlBusyHost = null
        }
    }

    fun runNodeShutdownAction(target: FleetNode) {
        BiometricGate.authenticate(
            context = context,
            title = "Authorize Shutdown",
            subtitle = "Confirm powering off ${target.hostname} (${target.ip})",
            sessionReuseTtlMs = 120_000L,
            onSuccess = {
                val user = resolvedUserFor(target)
                controlBusyHost = target.hostname
                scope.launch {
                    val sudoPw = withContext(Dispatchers.IO) {
                        FleetControlPlane.resolveSudoPassword(target.hostname, passField.takeIf { it.isNotBlank() })
                    }
                    val res = FleetControlPlane.triggerShutdown(
                        context = context,
                        node = target,
                        username = user,
                        password = sudoPw,
                        port = savedPort,
                    )
                    controlResults[target.hostname] = res
                    if (res.rebootState == "SHUTDOWN_DISPATCHED") {
                        record(mapOf(target.hostname to PingResult(target, false, 0L)))
                    }
                    controlBusyHost = null
                }
            },
            onError = { err -> status = "Biometric verification required: $err" },
        )
    }

    fun retryNodeControlWithSudo(
        target: FleetNode,
        prev: FleetCommandResult,
        sudoPassword: String,
        grantNopasswd: Boolean,
        saveToNodeVault: Boolean,
        saveAsFleetPass: Boolean,
    ) {
        if (sudoPassword.isBlank()) return
        val user = resolvedUserFor(target)
        controlBusyHost = target.hostname
        scope.launch {
            if (grantNopasswd) {
                FleetControlPlane.clearOverseerCache(user, target.hostname)
            }
            val inspectCat = InspectCategory.fromAction(prev.action)
            val res = when {
                inspectCat != null -> FleetControlPlane.runInspect(
                    context = context,
                    node = target,
                    category = inspectCat,
                    targetArg = prev.inspectArg,
                    username = user,
                    password = sudoPassword,
                    port = savedPort,
                    grantOverseer = grantNopasswd,
                )
                prev.action == FleetControlIntent.ACTION_UPDATE_CHECK -> FleetControlPlane.runNodeUpdate(
                    context = context,
                    node = target,
                    apply = false,
                    username = user,
                    password = sudoPassword,
                    port = savedPort,
                    grantOverseer = grantNopasswd,
                )
                prev.action == FleetControlIntent.ACTION_UPDATE_APPLY -> FleetControlPlane.runNodeUpdate(
                    context = context,
                    node = target,
                    apply = true,
                    username = user,
                    password = sudoPassword,
                    port = savedPort,
                    grantOverseer = grantNopasswd,
                )
                prev.action == FleetControlIntent.ACTION_INSTALL_PKG -> FleetControlPlane.runNodeInstall(
                    context = context,
                    node = target,
                    packages = prev.command,
                    username = user,
                    password = sudoPassword,
                    port = savedPort,
                    grantOverseer = grantNopasswd,
                )
                prev.action == FleetControlIntent.ACTION_SHUTDOWN -> {
                    val shut = FleetControlPlane.triggerShutdown(
                        context = context,
                        node = target,
                        username = user,
                        password = sudoPassword,
                        port = savedPort,
                        grantOverseer = grantNopasswd,
                    )
                    if (shut.rebootState == "SHUTDOWN_DISPATCHED") {
                        record(mapOf(target.hostname to PingResult(target, false, 0L)))
                    }
                    shut
                }
                prev.action == FleetControlIntent.ACTION_REBOOT -> {
                    val initial = FleetControlPlane.triggerReboot(
                        context = context,
                        node = target,
                        username = user,
                        password = sudoPassword,
                        port = savedPort,
                        grantOverseer = grantNopasswd,
                    )
                    if (initial.isOnline && !initial.sudoRequired && !initial.authRequired && !initial.hostKeyChanged) {
                        withContext(Dispatchers.IO) {
                            if (saveToNodeVault) AppGraph.sudoVault.storePassword(target.hostname, sudoPassword)
                            if (saveAsFleetPass) AppGraph.sudoVault.storeFleetDefault(sudoPassword)
                        }
                        if (saveAsFleetPass) {
                            prefs.setFleetSshPassword(sudoPassword)
                            passField = sudoPassword
                        }
                    }
                    controlResults[target.hostname] = initial
                    if (initial.rebootState == "DISPATCHED") {
                        FleetControlPlane.awaitRebootRecovery(
                            context = context,
                            initial = initial,
                            username = user,
                            password = sudoPassword,
                            port = savedPort,
                            maxWaitSeconds = 180,
                            onStateUpdate = { updated, telemetry ->
                                controlResults[target.hostname] = updated
                                if (telemetry != null) {
                                    sshResults[target.hostname] = telemetry
                                    record(mapOf(target.hostname to PingResult(target, true, telemetry.latencyMs)))
                                } else if (!updated.isOnline) {
                                    record(mapOf(target.hostname to PingResult(target, false, 0L)))
                                }
                            }
                        )
                    }
                    controlBusyHost = null
                    return@launch
                }
                else -> FleetControlPlane.executeCommand(
                    context = context,
                    node = target,
                    command = if (Regex("(?i)(^|[;|&\\s])sudo\\s+").containsMatchIn(prev.command)) prev.command else "sudo ${prev.command}",
                    username = user,
                    password = sudoPassword,
                    port = savedPort,
                    grantOverseer = grantNopasswd,
                )
            }
            // Only seal password into PQC Sudo Vault / fleet prefs AFTER elevation succeeds (never store typos!)
            if (res.isOnline && !res.sudoRequired && !res.authRequired && !res.hostKeyChanged) {
                withContext(Dispatchers.IO) {
                    if (saveToNodeVault) AppGraph.sudoVault.storePassword(target.hostname, sudoPassword)
                    if (saveAsFleetPass) AppGraph.sudoVault.storeFleetDefault(sudoPassword)
                }
                if (saveAsFleetPass) {
                    prefs.setFleetSshPassword(sudoPassword)
                    passField = sudoPassword
                }
            }
            controlResults[target.hostname] = res
            controlBusyHost = null
        }
    }

    fun runNodeRebootAction(target: FleetNode) {
        BiometricGate.authenticate(
            context = context,
            title = "Authorize Reboot",
            subtitle = "Confirm kernel reboot on ${target.hostname} (${target.ip})",
            sessionReuseTtlMs = 120_000L,
            onSuccess = {
                val user = resolvedUserFor(target)
                controlBusyHost = target.hostname
                scope.launch {
                    val pass = withContext(Dispatchers.IO) {
                        FleetControlPlane.resolveSudoPassword(target.hostname, passField.takeIf { it.isNotBlank() })
                    }
                    val initial = FleetControlPlane.triggerReboot(
                        context = context,
                        node = target,
                        username = user,
                        password = pass,
                        port = savedPort,
                    )
                    controlResults[target.hostname] = initial
                    if (initial.rebootState == "DISPATCHED") {
                        com.chirasu.mimiai.network.FleetControlPlane.awaitRebootRecovery(
                            context = context,
                            initial = initial,
                            username = user,
                            password = pass,
                            port = savedPort,
                            maxWaitSeconds = 180,
                            onStateUpdate = { updated, telemetry ->
                                controlResults[target.hostname] = updated
                                if (telemetry != null) {
                                    sshResults[target.hostname] = telemetry
                                    record(mapOf(target.hostname to PingResult(target, true, telemetry.latencyMs)))
                                } else if (!updated.isOnline) {
                                    record(mapOf(target.hostname to PingResult(target, false, 0L)))
                                }
                            }
                        )
                    }
                    controlBusyHost = null
                }
            },
            onError = { err -> status = "Biometric verification required: $err" },
        )
    }

    // Live ping. Lives in this composition, so it stops the moment you leave the tab.
    LaunchedEffect(autoPingSec, savedPort) {
        if (autoPingSec <= 0) return@LaunchedEffect
        while (true) {
            TailnetGuard.refreshStatus(context)
            record(FleetPinger.pingConstellation(nodes, sshPort = savedPort))
            delay(autoPingSec * 1000L)
        }
    }

    fun deployOne(target: FleetNode, explicitUser: String? = null) {
        if (passField.isBlank()) {
            status = "Enter the fleet password in SSH & Keys first."
            activeSection = 1
            return
        }
        val force = target.hostname in keyedNodes
        val user = (explicitUser ?: accountOverride).trim().ifBlank { nodeAccounts[target.hostname] ?: target.defaultUser }
        deployingHost = target.hostname
        status = (if (force) "Re-deploying (override) " else "Deploying ") + "Mimi's key to ${target.hostname} as $user…"
        scope.launch {
            prefs.setFleetSshPassword(passField)
            prefs.setFleetNodeAccount(target.hostname, user)
            val res = FleetKeyManager.deployPublicKey(context, target, passField, savedPort, user, force)
            deployingHost = null
            if (res.isSuccess) {
                prefs.setFleetNodeKeyed(target.hostname, true)
                deployErrors.remove(target.hostname)
                status = "✓ ${res.getOrNull()}"
            } else {
                val why = res.exceptionOrNull()?.message ?: "Unknown error"
                // A failed override means the key no longer works there.
                if (force) prefs.setFleetNodeKeyed(target.hostname, false)
                deployErrors[target.hostname] = why
                status = "✕ ${target.hostname}: $why"
            }
        }
    }

    fun fetchNodeDeepVitals(target: FleetNode) {
        val user = resolvedUserFor(target)
        vitalsBusyHost = target.hostname
        scope.launch {
            val sudoPw = withContext(Dispatchers.IO) {
                FleetControlPlane.resolveSudoPassword(target.hostname, passField.takeIf { it.isNotBlank() })
            }
            val key = FleetKeyManager.readExistingPrivateKey(context).takeIf { it.isNotBlank() }
            val v = FleetOverseer2.fetchNodeVitalsAndServices(
                context = context,
                node = target,
                username = user,
                password = sudoPw,
                privateKey = key,
                port = savedPort,
            )
            deepVitals[target.hostname] = v
            vitalsBusyHost = null
        }
    }

    fun restartNodeService(target: FleetNode, serviceName: String) {
        BiometricGate.authenticate(
            context = context,
            title = "Restart $serviceName",
            subtitle = "Confirm restarting $serviceName on ${target.hostname}",
            sessionReuseTtlMs = 120_000L,
            onSuccess = {
                val user = resolvedUserFor(target)
                controlBusyHost = target.hostname
                scope.launch {
                    val sudoPw = withContext(Dispatchers.IO) {
                        FleetControlPlane.resolveSudoPassword(target.hostname, passField.takeIf { it.isNotBlank() })
                    }
                    val key = FleetKeyManager.readExistingPrivateKey(context).takeIf { it.isNotBlank() }
                    val res = FleetOverseer2.restartService(
                        context = context,
                        node = target,
                        serviceName = serviceName,
                        username = user,
                        password = sudoPw,
                        privateKey = key,
                        port = savedPort,
                    )
                    controlResults[target.hostname] = res
                    controlBusyHost = null
                    fetchNodeDeepVitals(target)
                }
            },
            onError = { err -> status = "Biometric cancelled: $err" },
        )
    }

    fun tailNodeServiceLogs(target: FleetNode, serviceName: String) {
        val user = resolvedUserFor(target)
        controlBusyHost = target.hostname
        scope.launch {
            val sudoPw = withContext(Dispatchers.IO) {
                FleetControlPlane.resolveSudoPassword(target.hostname, passField.takeIf { it.isNotBlank() })
            }
            val key = FleetKeyManager.readExistingPrivateKey(context).takeIf { it.isNotBlank() }
            val res = FleetOverseer2.tailServiceLogs(
                context = context,
                node = target,
                serviceName = serviceName,
                lines = 40,
                username = user,
                password = sudoPw,
                privateKey = key,
                port = savedPort,
            )
            controlResults[target.hostname] = res
            controlBusyHost = null
        }
    }

    fun select(node: FleetNode?) {
        expandedHost = if (node == null || expandedHost == node.hostname) null else node.hostname
        accountOverride = if (node == null) "" else (nodeAccounts[node.hostname] ?: node.defaultUser)
    }

    fun updateAccountOverride(node: FleetNode, newAccount: String) {
        accountOverride = newAccount
        scope.launch { prefs.setFleetNodeAccount(node.hostname, newAccount) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Sub-tab switcher so Live Nodes, Overseer 2.0, SSH Credentials, and PQC Security stay cleanly organized
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val keyedCount = keyedNodes.count { k -> nodes.any { it.hostname == k } }
            val openIncidentList by AppGraph.db.fleetDao().observeRecentIncidents(30).collectAsStateWithLifecycle(initialValue = emptyList())
            val openIncCount = openIncidentList.count { it.resolvedAt == null }
            listOf(
                0 to "Nodes (${nodes.size})",
                4 to if (openIncCount > 0) "Overseer & LAN ($openIncCount!)" else "Overseer & LAN",
                3 to "Watchdog & Broadcast",
                1 to "SSH & Keys ($keyedCount)",
                2 to "PQC & Safety",
            ).forEach { (idx, label) ->
                FilterChip(
                    selected = activeSection == idx,
                    onClick = { activeSection = idx },
                    label = {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (activeSection == idx) FontWeight.Bold else FontWeight.Normal,
                        )
                    },
                )
            }
        }

        if (status.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = status,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (status.startsWith("✓")) AccentGreen else AccentAmber,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        // ───────────────────────── 0.5 OVERSEER, HEADSCALE, PLAYBOOKS & LAN ─────────────────────────
        if (activeSection == 4) {
            val allPeers by FleetRegistry.allNetworkPeersFlow.collectAsStateWithLifecycle()
            val incidents by AppGraph.db.fleetDao().observeRecentIncidents(30).collectAsStateWithLifecycle(initialValue = emptyList())
            val playbooks by AppGraph.db.fleetDao().observePlaybooks().collectAsStateWithLifecycle(initialValue = emptyList())
            val audits by AppGraph.db.fleetDao().observeAuditLog(25).collectAsStateWithLifecycle(initialValue = emptyList())

            var headscaleRoutes by remember { mutableStateOf<List<HeadscaleController.HeadscaleRoute>>(emptyList()) }
            var headscaleBusy by remember { mutableStateOf(false) }
            var headscaleMsg by remember { mutableStateOf("") }
            var lanBusy by remember { mutableStateOf(false) }
            var windowsProbeMsg by remember { mutableStateOf("") }
            var playbookBusyId by remember { mutableStateOf<String?>(null) }
            var playbookOutput by remember { mutableStateOf("") }

            // 1) Incidents Card
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("WATCHDOG INCIDENTS & ALERTS", AccentAmber)
                    val openInc = incidents.filter { it.resolvedAt == null }
                    if (openInc.isEmpty()) {
                        Text("✓ Zero open incidents across the Constellation.", style = MaterialTheme.typography.bodySmall, color = AccentGreen)
                    } else {
                        openInc.forEach { inc ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = AccentRed.copy(alpha = 0.12f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("[${inc.severity}] ${inc.hostname} • ${inc.kind}", fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium, color = AccentRed)
                                        Text(inc.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    OutlinedButton(onClick = { scope.launch { AppGraph.db.fleetDao().resolveIncidentById(inc.id) } }) {
                                        Text("Resolve", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2) Saved Fleet Playbooks Card
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("ONE-TAP FLEET PLAYBOOKS", AccentCyan)
                    playbooks.forEach { pb ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(pb.name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                                    Text("${pb.targetScope} • ${pb.description}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Button(
                                    enabled = playbookBusyId == null,
                                    onClick = {
                                        playbookBusyId = pb.id
                                        playbookOutput = "Running ${pb.name}…"
                                        scope.launch {
                                            val key = FleetKeyManager.readExistingPrivateKey(context).takeIf { it.isNotBlank() }
                                            val targets = when (pb.targetScope.uppercase()) {
                                                "AI_NODES" -> nodes.filter { "ai" in it.tags }
                                                "EXIT_NODES" -> nodes.filter { it.isExitNode }
                                                "ALL_ONLINE" -> nodes.filter { pingResults[it.hostname]?.isReachable == true }.ifEmpty { nodes.take(6) }
                                                else -> pb.targetScope.split(",").mapNotNull { h -> nodes.firstOrNull { it.hostname == h.trim() } }
                                            }
                                            val res = FleetOverseer2.broadcastCommand(
                                                context = context,
                                                nodes = targets,
                                                command = pb.command,
                                                nodeAccounts = nodeAccounts,
                                                fallbackPassword = passField.takeIf { it.isNotBlank() },
                                                privateKey = key,
                                                port = savedPort,
                                            )
                                            val ok = res.count { it.succeeded }
                                            FleetControlPlane.recordAudit(pb.targetScope, "playbook:${pb.id}", pb.command, if (ok == res.size) 0 else 1, "$ok/${res.size} passed")
                                            playbookOutput = buildString {
                                                appendLine("${pb.name}: $ok/${res.size} succeeded")
                                                res.forEach { r ->
                                                    val line = (r.stdout.ifBlank { r.stderr.ifBlank { r.error.orEmpty() } }).trim().replace("\n", " | ").take(140)
                                                    appendLine("${if (r.succeeded) "✓" else "✕"} ${r.node.hostname}: $line")
                                                }
                                            }.trim()
                                            playbookBusyId = null
                                        }
                                    },
                                ) {
                                    Text(if (playbookBusyId == pb.id) "…" else "Run", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                    if (playbookOutput.isNotBlank()) {
                        Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f), modifier = Modifier.fillMaxWidth()) {
                            Text(playbookOutput, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(10.dp))
                        }
                    }
                }
            }

            // 3) Headscale Control Plane Card
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("HEADSCALE CONTROL PLANE", AccentCyan)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !headscaleBusy,
                            onClick = {
                                headscaleBusy = true
                                headscaleMsg = "Querying Headscale routes…"
                                scope.launch {
                                    val r = HeadscaleController.listRoutes(context)
                                    headscaleRoutes = r.data.orEmpty()
                                    headscaleMsg = if (r.ok) "✓ Loaded ${headscaleRoutes.size} route(s) via ${r.source}" else "✕ ${r.message}"
                                    headscaleBusy = false
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Load Routes", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(
                            enabled = !headscaleBusy,
                            onClick = {
                                BiometricGate.authenticate(
                                    context = context,
                                    title = "Generate Pre-Auth Key",
                                    subtitle = "Create a 1-hour Headscale onboarding key",
                                    sessionReuseTtlMs = 120_000L,
                                    onSuccess = {
                                        headscaleBusy = true
                                        scope.launch {
                                            val r = HeadscaleController.createPreAuthKey(context)
                                            headscaleMsg = if (r.ok) "✓ Key: ${r.data}" else "✕ ${r.message}"
                                            if (r.ok && !r.data.isNullOrBlank()) {
                                                clipboard.setText(AnnotatedString(r.data))
                                            }
                                            headscaleBusy = false
                                        }
                                    },
                                    onError = { err -> headscaleMsg = "Biometric cancelled: $err" },
                                )
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("New Pre-Auth Key", style = MaterialTheme.typography.labelSmall) }
                    }
                    if (headscaleMsg.isNotBlank()) {
                        Text(headscaleMsg, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = if (headscaleMsg.startsWith("✓")) AccentGreen else AccentAmber)
                    }
                    headscaleRoutes.forEach { rt ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text("#${rt.id} ${rt.nodeName} → ${rt.prefix}", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                                Text(if (rt.enabled) "Enabled" else "Advertised (disabled)", style = MaterialTheme.typography.labelSmall, color = if (rt.enabled) AccentGreen else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = rt.enabled,
                                onCheckedChange = { wantEnable ->
                                    BiometricGate.authenticate(
                                        context = context,
                                        title = if (wantEnable) "Enable Headscale Route" else "Disable Headscale Route",
                                        subtitle = "${rt.nodeName} ${rt.prefix}",
                                        sessionReuseTtlMs = 120_000L,
                                        onSuccess = {
                                            scope.launch {
                                                val res = HeadscaleController.setRouteEnabled(context, rt.id, wantEnable)
                                                headscaleMsg = if (res.ok) "✓ ${res.message}" else "✕ ${res.message}"
                                                headscaleRoutes = HeadscaleController.listRoutes(context).data.orEmpty()
                                            }
                                        },
                                        onError = { err -> headscaleMsg = "Biometric cancelled: $err" },
                                    )
                                },
                            )
                        }
                    }
                }
            }

            // 4) Full Network Scope: Windows, Mobile & Discovered LAN Devices
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("ENTIRE NETWORK INVENTORY (WINDOWS • MOBILE • LAN)", AccentGreen)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !lanBusy,
                            onClick = {
                                lanBusy = true
                                scope.launch {
                                    val scan = NetworkDiscoveryEngine.scanLanViaJumpHost(context)
                                    status = if (scan.ok) "✓ Discovered ${scan.devices.size} LAN/Gateway host(s) via ${scan.jumpHost}" else "✕ ${scan.error}"
                                    lanBusy = false
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(if (lanBusy) "Scanning…" else "Scan LAN / Router", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(
                            enabled = !lanBusy,
                            onClick = {
                                lanBusy = true
                                scope.launch {
                                    val w = NetworkDiscoveryEngine.probeWindowsHost(context)
                                    windowsProbeMsg = w.summary
                                    lanBusy = false
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Probe demo-gpu-win", style = MaterialTheme.typography.labelSmall) }
                    }
                    if (windowsProbeMsg.isNotBlank()) {
                        Text(windowsProbeMsg, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = AccentCyan)
                    }
                    val nonLinuxPeers = allPeers.filter { it.kind != com.chirasu.mimiai.data.NetworkNodeKind.LINUX_SSH }
                    nonLinuxPeers.forEach { peer ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("${peer.hostname} [${peer.kind.badge}]", fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                                Text("${peer.ip.ifBlank { "Tailnet" }} • ${peer.detail}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(if (peer.online) "●" else "○", color = if (peer.online) AccentGreen else AccentRed)
                        }
                    }
                }
            }

            // 5) Audit Log Card
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionLabel("OVERSEER AUDIT TRAIL (${audits.size})", MaterialTheme.colorScheme.primary)
                    if (audits.isEmpty()) {
                        Text("No privileged actions logged yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        audits.take(12).forEach { a ->
                            Text(
                                "${if (a.exitCode == 0) "✓" else "✕"} ${a.hostname} [${a.action}] (${a.deviceName.ifBlank { "Mobile" }}): ${a.command.take(72)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = if (a.exitCode == 0) MaterialTheme.colorScheme.onSurface else AccentAmber,
                            )
                        }
                    }
                }
            }
        }

        // ───────────────────────── 1. LIVE MONITOR ─────────────────────────
        if (activeSection == 0) Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(14.dp)) {
                val reachable = nodes.count { pingResults[it.hostname]?.isReachable == true }
                val latencies = nodes.mapNotNull { pingResults[it.hostname]?.takeIf { p -> p.isReachable }?.latencyMs }
                val avg = if (latencies.isEmpty()) null else latencies.average().toLong()

                SectionLabel("LIVE MONITOR", AccentCyan)
                Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(top = 4.dp)) {
                    Text(
                        text = if (pingResults.isEmpty()) "—" else "$reachable",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            pingResults.isEmpty() -> MaterialTheme.colorScheme.onSurface
                            reachable == nodes.size -> AccentGreen
                            else -> AccentAmber
                        }
                    )
                    Text(
                        text = " / ${nodes.size} online",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                    Spacer(Modifier.weight(1f))
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = avg?.let { "avg ${it} ms" } ?: "",
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = when {
                                lastSweepAt == 0L -> "not pinged yet"
                                else -> "updated ${((nowTick - lastSweepAt) / 1000).coerceAtLeast(0)}s ago"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Text(
                    text = "${tailnetStatus.detail} • 🔑 ${keyedNodes.count { k -> nodes.any { it.hostname == k } }}/${nodes.size} passwordless",
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        vpnActive || reachable > 0 -> AccentGreen
                        tailnetStatus.state == TailnetState.DISCONNECTED -> AccentRed
                        else -> AccentAmber
                    }
                )

                // Live ping interval
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Live", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    AUTO_PING_OPTIONS.forEach { sec ->
                        FilterChip(
                            selected = autoPingSec == sec,
                            onClick = { scope.launch { prefs.setFleetAutoPingSec(sec) } },
                            label = {
                                Text(
                                    text = when {
                                        sec == 0 -> "Off"
                                        sec >= 60 && sec % 60 == 0 -> if (sec == 60) "60s" else "${sec / 60}m"
                                        else -> "${sec}s"
                                    },
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        )
                    }
                }
                if (autoPingSec > 0) {
                    val intervalText = when {
                        autoPingSec >= 60 && autoPingSec % 60 == 0 -> if (autoPingSec == 60) "60s" else "${autoPingSec / 60}m"
                        else -> "${autoPingSec}s"
                    }
                    Text(
                        "Pinging every $intervalText while this tab is open.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Search + one-shot sweep
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Search host, resident or IP…", style = MaterialTheme.typography.labelSmall) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            isPingingAll = true
                            scope.launch {
                                TailnetGuard.refreshStatus(context)
                                val res = FleetPinger.pingConstellation(nodes, sshPort = savedPort)
                                record(res)
                                if (res.values.none { it.isReachable } && !TailnetGuard.isVpnActive(context)) {
                                    status = "✕ No nodes responded — check that Tailscale VPN is connected."
                                } else {
                                    status = ""
                                }
                                isPingingAll = false
                            }
                        },
                        enabled = !isPingingAll
                    ) {
                        if (isPingingAll) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                        } else {
                            Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(4.dp))
                        Text("Ping All")
                    }
                }

                // Dynamic Headscale / Tailnet mesh sync
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            isSyncingTailnet = true
                            status = "Syncing live Headscale / Tailnet peers over SSH…"
                            scope.launch {
                                val res = TailnetAutoSync.syncViaSsh(context)
                                status = if (res.ok) "✓ ${res.toSummary()}" else "✕ ${res.toSummary()}"
                                if (res.ok && res.merge != null && (res.merge.updatedIpByHost.isNotEmpty() || res.merge.addedHosts.isNotEmpty())) {
                                    val fresh = FleetPinger.pingConstellation(FleetRegistry.ALL_NODES, sshPort = savedPort)
                                    record(fresh)
                                }
                                isSyncingTailnet = false
                            }
                        },
                        enabled = !isSyncingTailnet,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isSyncingTailnet) {
                            CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.Lan, null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(if (isSyncingTailnet) "Syncing Tailnet…" else "Sync Tailnet Roster (Headscale / Tailscale)")
                    }
                }

                if (onRequestSitRep != null || onRequestUpdateSweep != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (onRequestSitRep != null) {
                            Button(
                                onClick = onRequestSitRep,
                                modifier = Modifier.weight(1.25f),
                                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                    containerColor = AccentCyan.copy(alpha = 0.15f),
                                    contentColor = AccentCyan
                                ),
                                border = androidx.compose.foundation.BorderStroke(1.dp, AccentCyan.copy(alpha = 0.5f))
                            ) {
                                Icon(Icons.Rounded.Hub, contentDescription = null, modifier = Modifier.size(16.dp), tint = AccentCyan)
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "Overseer SitRep",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        if (onRequestUpdateSweep != null) {
                            Button(
                                onClick = onRequestUpdateSweep,
                                modifier = Modifier.weight(1f),
                                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                    containerColor = AccentAmber.copy(alpha = 0.14f),
                                    contentColor = AccentAmber
                                ),
                                border = androidx.compose.foundation.BorderStroke(1.dp, AccentAmber.copy(alpha = 0.5f))
                            ) {
                                Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(15.dp), tint = AccentAmber)
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    "Updates All",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                val filtered = if (searchQuery.isBlank()) nodes else nodes.filter { n ->
                    n.hostname.contains(searchQuery, true) ||
                        n.ip.contains(searchQuery, true) ||
                        n.residentPersonas.any { it.contains(searchQuery, true) }
                }

                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    filtered.forEach { node ->
                        NodeRow(
                            node = node,
                            ping = pingResults[node.hostname],
                            samples = history[node.hostname].orEmpty(),
                            keyed = node.hostname in keyedNodes,
                            effectiveAccount = nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser,
                            crypto = cryptoByHost[node.hostname],
                            error = deployErrors[node.hostname],
                            expanded = expandedHost == node.hostname,
                            onToggle = { select(node) },
                            onPing = {
                                scope.launch {
                                    record(mapOf(node.hostname to FleetPinger.pingNode(node, sshPort = savedPort)))
                                }
                            },
                        ) {
                            NodeActions(
                                node = node,
                                keyed = node.hostname in keyedNodes,
                                account = accountOverride,
                                onAccountChange = { updateAccountOverride(node, it) },
                                deploying = deployingHost == node.hostname,
                                probing = probingHost == node.hostname,
                                controlBusy = controlBusyHost == node.hostname,
                                telemetry = sshResults[node.hostname],
                                controlResult = controlResults[node.hostname],
                                pinnedKey = FleetHostKeyStore.shared().getPinFor(node.ip, savedPort),
                                hasSavedFleetPass = passField.isNotBlank() || vaultStatus.hasFleetDefault,
                                hasVaultEntry = node.hostname.lowercase() in vaultStatus.storedHosts,
                                busy = isDeployingToAll || deployingHost != null || controlBusyHost == node.hostname,
                                onDeploy = { deployOne(node) },
                                onProbeSsh = { probeOneSsh(node) },
                                onCheckUpdates = { runNodeUpdateAction(node, apply = false) },
                                onApplyUpdates = { runNodeUpdateAction(node, apply = true) },
                                onPqcAudit = { runNodePqcAudit(node) },
                                onRebootNode = { runNodeRebootAction(node) },
                                onShutdownNode = { runNodeShutdownAction(node) },
                                onClearNodeVault = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) { AppGraph.sudoVault.removeEntry(node.hostname) }
                                        status = "✓ Removed ${node.hostname} sudo entry from PQC Vault."
                                    }
                                },
                                onInspect = { cat -> runNodeInspect(node, cat) },
                                onAskResident = onAskResident?.let { cb -> { resToken -> cb(node, resToken) } },
                                onOpenResidentTab = onOpenResidentTab?.let { cb -> { resToken -> cb(node, resToken) } },
                                onSummonResidentToBridge = onSummonResidentToBridge?.let { cb -> { resToken -> cb(node, resToken) } },
                                onRetryWithSudo = { prev, pw, grant, saveNode, saveFleet ->
                                    retryNodeControlWithSudo(node, prev, pw, grant, saveNode, saveFleet)
                                },
                                onResetPin = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            FleetHostKeyStore.shared().clearPinsForIp(node.ip)
                                            FleetSshPool.invalidateHost(node.ip)
                                            AppGraph.pqcTunnels.invalidateHost(node.ip)
                                        }
                                        status = "✓ Cleared TOFU host pin for ${node.hostname}."
                                    }
                                },
                                onRunCommand = { cmd -> runNodeCustomCommand(node, cmd) },
                                deepVitals = deepVitals[node.hostname],
                                vitalsBusy = vitalsBusyHost == node.hostname,
                                onFetchDeepVitals = { fetchNodeDeepVitals(node) },
                                onRestartService = { svc -> restartNodeService(node, svc) },
                                onTailServiceLogs = { svc -> tailNodeServiceLogs(node, svc) },
                                onOpenTerminalSftp = onOpenTerminalSftp?.let { cb -> { tab -> cb(node, tab) } },
                            )
                        }
                    }
                }
            }
        }

        // ───────────────────────── 1b. OVERSEER 2.0: WATCHDOG & PARALLEL BROADCAST ─────────────────────────
        if (activeSection == 3) {
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("PROACTIVE FLEET WATCHDOG ALERTS", AccentCyan)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Background Node Alerts", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Sends an Android notification whenever a Constellation node goes Offline or comes back Online — with 1-tap 'Investigate with Mimi'.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = watchdogEnabled,
                            onCheckedChange = { on ->
                                scope.launch {
                                    prefs.setFleetWatchdogEnabled(on)
                                    FleetWatchdogWorker.syncSchedule(context, on, watchdogInterval)
                                    status = if (on) "✓ Fleet Watchdog enabled (every ${watchdogInterval}m)." else "Fleet Watchdog paused."
                                }
                            },
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("Interval", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                        listOf(15, 30, 60).forEach { mins ->
                            FilterChip(
                                selected = watchdogInterval == mins,
                                onClick = {
                                    scope.launch {
                                        prefs.setFleetWatchdogIntervalMin(mins)
                                        if (watchdogEnabled) FleetWatchdogWorker.syncSchedule(context, true, mins)
                                    }
                                },
                                label = { Text("${mins}m", style = MaterialTheme.typography.labelSmall) },
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(
                            onClick = {
                                FleetWatchdogWorker.triggerImmediateCheck(context)
                                status = "✓ Watchdog check queued in background."
                            },
                        ) {
                            Text("Check Now", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("MULTI-NODE PARALLEL BROADCAST", AccentGreen)
                    Text(
                        "Select multiple Constellation nodes and execute a command in parallel over SSH.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                val onlineHosts = nodes.filter { pingResults[it.hostname]?.isReachable == true }.map { it.hostname }.toSet()
                                broadcastSelectedHosts = if (onlineHosts.isNotEmpty()) onlineHosts else nodes.map { it.hostname }.toSet()
                            },
                        ) { Text("All Online", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(
                            onClick = { broadcastSelectedHosts = nodes.map { it.hostname }.toSet() },
                        ) { Text("All (${nodes.size})", style = MaterialTheme.typography.labelSmall) }
                        OutlinedButton(
                            onClick = { broadcastSelectedHosts = emptySet() },
                        ) { Text("Clear", style = MaterialTheme.typography.labelSmall) }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        nodes.forEach { n ->
                            val selected = n.hostname in broadcastSelectedHosts
                            val isUp = pingResults[n.hostname]?.isReachable == true
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    broadcastSelectedHosts = if (selected) broadcastSelectedHosts - n.hostname else broadcastSelectedHosts + n.hostname
                                },
                                label = {
                                    Text(
                                        (if (isUp) "● " else "") + n.hostname,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isUp && !selected) AccentGreen else MaterialTheme.colorScheme.onSurface,
                                    )
                                },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = broadcastCmd,
                        onValueChange = { broadcastCmd = it },
                        label = { Text("Command to broadcast (${broadcastSelectedHosts.size} selected)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !broadcastRunning && broadcastSelectedHosts.isNotEmpty() && broadcastCmd.isNotBlank(),
                        onClick = {
                            val targets = nodes.filter { it.hostname in broadcastSelectedHosts }
                            BiometricGate.authenticate(
                                context = context,
                                title = "Authorize Fleet Broadcast",
                                subtitle = "Run command on ${targets.size} Constellation nodes",
                                sessionReuseTtlMs = 120_000L,
                                onSuccess = {
                                    broadcastRunning = true
                                    broadcastResults = emptyList()
                                    scope.launch {
                                        val key = FleetKeyManager.readExistingPrivateKey(context).takeIf { it.isNotBlank() }
                                        val res = FleetOverseer2.broadcastCommand(
                                            context = context,
                                            nodes = targets,
                                            command = broadcastCmd.trim(),
                                            nodeAccounts = nodeAccounts,
                                            fallbackPassword = passField.takeIf { it.isNotBlank() },
                                            privateKey = key,
                                            port = savedPort,
                                        )
                                        broadcastResults = res
                                        broadcastRunning = false
                                        val okCount = res.count { it.succeeded }
                                        status = "✓ Broadcast finished: $okCount/${res.size} succeeded."
                                    }
                                },
                                onError = { err -> status = "Biometric verification required: $err" },
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (broadcastRunning) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Spacer(Modifier.width(8.dp))
                            Text("Running on ${broadcastSelectedHosts.size} nodes…")
                        } else {
                            Icon(Icons.Rounded.Terminal, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Broadcast Run (${broadcastSelectedHosts.size} nodes)")
                        }
                    }
                    if (broadcastResults.isNotEmpty()) {
                        val passed = broadcastResults.count { it.succeeded }
                        Text(
                            "Results: $passed / ${broadcastResults.size} passed",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (passed == broadcastResults.size) AccentGreen else AccentAmber,
                        )
                        broadcastResults.forEach { r ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            "${if (r.succeeded) "✓" else "✕"} ${r.node.hostname}",
                                            fontWeight = FontWeight.Bold,
                                            fontFamily = FontFamily.Monospace,
                                            color = if (r.succeeded) AccentGreen else AccentRed,
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                        Text(
                                            "exit=${r.exitCode} • ${r.durationMs}ms",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    val outPreview = (r.stdout.ifBlank { r.stderr.ifBlank { r.error.orEmpty() } }).trim()
                                    if (outPreview.isNotBlank()) {
                                        Text(
                                            outPreview.take(400),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ───────────────────────── 2. ACCESS & KEYS ─────────────────────────
        if (activeSection == 1) Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(14.dp)) {
                SectionLabel("ACCESS & KEYS", MaterialTheme.colorScheme.primary)
                Text(
                    text = "All nodes share one password. Each is signed into with its own account (demo-exit-01 → shiori, demo-worker-01 → astrae, …).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )

                // Node picker (credentials & TOFU host pin only — does not duplicate Live Monitor controls).
                Box(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    val picked = nodes.firstOrNull { it.hostname == credentialHost }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { nodePickerOpen = true }
                            .border(1.dp, AccentCyan.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                    ) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Lan, null, tint = AccentCyan, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = picked?.displayName ?: "Pick a node to override account / deploy key…",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                picked?.let {
                                    val acct = nodeAccounts[it.hostname] ?: it.defaultUser
                                    Text("${it.ip} • signs in as $acct", style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (picked != null) {
                                IconButton(onClick = { credentialHost = null; credentialAccount = "" }, modifier = Modifier.size(24.dp)) {
                                    Icon(Icons.Rounded.Close, "Clear selection", modifier = Modifier.size(16.dp))
                                }
                            } else {
                                Icon(if (nodePickerOpen) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                            }
                        }
                    }
                    DropdownMenu(
                        expanded = nodePickerOpen,
                        onDismissRequest = { nodePickerOpen = false },
                        modifier = Modifier.fillMaxWidth(0.92f).heightIn(max = 460.dp)
                    ) {
                        nodes.forEach { node ->
                            DropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(node.hostname, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                            Text(node.personaLabel, style = MaterialTheme.typography.labelMedium, color = AccentCyan)
                                            Text("${node.ip} • ${nodeAccounts[node.hostname] ?: node.defaultUser}", style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        if (node.hostname in keyedNodes) Text("🔑")
                                    }
                                },
                                onClick = {
                                    nodePickerOpen = false
                                    credentialHost = node.hostname
                                    credentialAccount = nodeAccounts[node.hostname] ?: node.defaultUser
                                }
                            )
                        }
                    }
                }
                nodes.firstOrNull { it.hostname == credentialHost }?.let { picked ->
                    val pickedPin = FleetHostKeyStore.shared().getPinFor(picked.ip, savedPort)
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = credentialAccount,
                                onValueChange = {
                                    credentialAccount = it
                                    scope.launch { prefs.setFleetNodeAccount(picked.hostname, it) }
                                    if (expandedHost == picked.hostname) accountOverride = it
                                },
                                label = { Text("Account override on ${picked.hostname}", style = MaterialTheme.typography.labelSmall) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = { deployOne(picked, explicitUser = credentialAccount) },
                                    enabled = !isDeployingToAll && deployingHost == null,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.VpnKey, null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (picked.hostname in keyedNodes) "Re-deploy Key" else "Deploy Key", style = MaterialTheme.typography.labelSmall)
                                }
                                if (pickedPin != null) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    FleetHostKeyStore.shared().clearPinsForIp(picked.ip)
                                                    FleetSshPool.invalidateHost(picked.ip)
                                                    AppGraph.pqcTunnels.invalidateHost(picked.ip)
                                                }
                                                status = "✓ Cleared TOFU host pin for ${picked.hostname}."
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Reset Host Pin", style = MaterialTheme.typography.labelSmall, color = AccentAmber)
                                    }
                                }
                            }
                            if (pickedPin != null) {
                                Text(
                                    text = "TOFU Pin: ${pickedPin.keyType} ${pickedPin.sha256Fingerprint}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = passField,
                        onValueChange = { passField = it },
                        label = { Text("Fleet SSH password", style = MaterialTheme.typography.labelSmall) },
                        singleLine = true,
                        visualTransformation = if (passVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { passVisible = !passVisible }) {
                                Icon(if (passVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null, Modifier.size(18.dp))
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = portField,
                        onValueChange = { raw ->
                            val clean = raw.filter(Char::isDigit).take(5)
                            portField = clean
                            clean.toIntOrNull()?.takeIf { it in 1..65535 }?.let { validPort ->
                                scope.launch { prefs.setFleetSshPort(validPort) }
                            }
                        },
                        label = { Text("Port", style = MaterialTheme.typography.labelSmall) },
                        singleLine = true,
                        modifier = Modifier.width(86.dp)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                prefs.setFleetSshPassword(passField)
                                withContext(Dispatchers.IO) {
                                    if (passField.isNotBlank()) {
                                        AppGraph.sudoVault.storeFleetDefault(passField)
                                    } else {
                                        AppGraph.sudoVault.removeEntry(com.chirasu.mimiai.util.PqcSudoVault.FLEET_DEFAULT_SCOPE)
                                    }
                                }
                                status = if (passField.isNotBlank()) {
                                    "✓ Fleet password saved in PQC Vault (ML-KEM-768 + AES-256-GCM)."
                                } else {
                                    "✓ Fleet password cleared from DataStore & PQC Vault."
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("Save", style = MaterialTheme.typography.labelMedium) }

                    Button(
                        onClick = {
                            if (passField.isBlank()) {
                                status = "Enter the fleet password first."
                                return@Button
                            }
                            isDeployingToAll = true
                            val skip = keyedNodes.toSet()
                            val todo = nodes.count { it.hostname !in skip }
                            status = if (todo == 0) "All nodes already keyed — nothing to do."
                                     else "Deploying Mimi's key to $todo nodes (skipping ${nodes.size - todo} already keyed)…"
                            scope.launch {
                                prefs.setFleetSshPassword(passField)
                                val results = FleetKeyManager.deployToFleet(
                                    context = context,
                                    nodes = nodes,
                                    password = passField,
                                    port = savedPort,
                                    alreadyKeyed = skip,
                                    nodeAccounts = nodeAccounts,
                                ) { done, total, current -> status = "Deploying: $done / $total • $current" }
                                var ok = 0
                                var skipped = 0
                                nodes.forEach { node ->
                                    val res = results[node.hostname]
                                    when {
                                        res?.getOrNull() == FleetKeyManager.SKIPPED -> skipped++
                                        res?.isSuccess == true -> {
                                            ok++
                                            prefs.setFleetNodeKeyed(node.hostname, true)
                                            deployErrors.remove(node.hostname)
                                        }
                                        else -> deployErrors[node.hostname] = res?.exceptionOrNull()?.message ?: "No result"
                                    }
                                }
                                isDeployingToAll = false
                                val active = ok + skipped
                                status = when {
                                    todo == 0 -> "✓ All ${nodes.size} nodes already keyed — nothing redeployed."
                                    active == nodes.size -> "✓ Key active on all ${nodes.size} nodes ($ok new, $skipped already keyed)."
                                    else -> "Key active on $active / ${nodes.size} ($ok new, $skipped skipped) — failures are marked in the list."
                                }
                            }
                        },
                        enabled = !isDeployingToAll && deployingHost == null,
                        modifier = Modifier.weight(1.8f)
                    ) {
                        if (isDeployingToAll) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                        } else {
                            Icon(Icons.Rounded.VpnKey, null, modifier = Modifier.size(14.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Apply to All Devices", style = MaterialTheme.typography.labelMedium)
                    }
                }

                // Mimi's public key, for key-only hosts (e.g. demo-bastion / Kagura)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (showPubKey) "Hide Mimi's public key" else "Show Mimi's public key (for key-only hosts)",
                        style = MaterialTheme.typography.labelSmall,
                        color = AccentCyan,
                        modifier = Modifier.weight(1f).clickable { showPubKey = !showPubKey }
                    )
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(FleetKeyManager.getOrGenerateKeyPair(context).publicKey))
                            status = "✓ Public key copied — append it to ~/.ssh/authorized_keys on the host."
                        },
                        modifier = Modifier.size(28.dp)
                    ) { Icon(Icons.Rounded.ContentCopy, "Copy public key", Modifier.size(16.dp)) }
                }
                AnimatedVisibility(showPubKey) {
                    val pub = remember { FleetKeyManager.getOrGenerateKeyPair(context).publicKey }
                    Text(pub, fontSize = 9.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        // ───────────────────────── 3. ZERO-TOUCH HYBRID PQC & SAFETY ─────────────────────────
        if (activeSection == 2) Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(14.dp)) {
                SectionLabel("ZERO-TOUCH HYBRID PQC & SAFETY", AccentCyan)
                Text(
                    text = "Wraps Tailnet HTTP traffic (Ollama, llama.cpp, Vision, SearXNG) inside Hybrid-PQC SSH tunnels (ML-KEM-768 / SNTRUP761) without modifying every device. Non-PQC or Windows hosts relay through one PQC bastion.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )

                // PQC Wrap Mode Selector
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Wrap", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    listOf("OFF" to "Off", "AUTO" to "Auto (Zero-Touch)", "STRICT" to "Strict PQC").forEach { (modeVal, label) ->
                        FilterChip(
                            selected = pqcWrapMode == modeVal,
                            onClick = { scope.launch { prefs.setPqcWrapMode(modeVal) } },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }

                // Bastion Relay Selector
                val bastionOptions = remember(nodes) {
                    val preferred = listOf("demo-bastion", "demo-exit-01", "demo-nexus")
                    val ordered = preferred.mapNotNull { h -> nodes.firstOrNull { it.hostname == h } } +
                        nodes.filter { it.hostname !in preferred }
                    ordered
                }
                Box(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { bastionPickerOpen = true }
                            .border(1.dp, AccentCyan.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                    ) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Shield, null, tint = AccentCyan, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = if (pqcBastionHost.isBlank()) "PQC Bastion Relay: None (Direct only)"
                                           else "PQC Bastion Relay: $pqcBastionHost",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    text = "Fallback relay for Windows (GTX 1080 Ti) or older OpenSSH hosts.",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Icon(if (bastionPickerOpen) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                        }
                    }
                    DropdownMenu(
                        expanded = bastionPickerOpen,
                        onDismissRequest = { bastionPickerOpen = false },
                        modifier = Modifier.fillMaxWidth(0.92f).heightIn(max = 380.dp)
                    ) {
                        DropdownMenuItem(
                            text = { Text("None (Direct PQC SSH only)") },
                            onClick = {
                                bastionPickerOpen = false
                                scope.launch { prefs.setPqcBastionHost("") }
                            }
                        )
                        bastionOptions.forEach { b ->
                            DropdownMenuItem(
                                text = {
                                    Text("${b.hostname} (${b.ip}) — ${b.personaLabel}", style = MaterialTheme.typography.labelMedium)
                                },
                                onClick = {
                                    bastionPickerOpen = false
                                    scope.launch { prefs.setPqcBastionHost(b.hostname) }
                                }
                            )
                        }
                    }
                }

                // Active Wrapped HTTP Tunnels
                if (routeTunnels.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "LIVE HTTP TRANSPORT STATUS (${routeTunnels.size})",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = AccentCyan
                        )
                        routeTunnels.values.sortedBy { it.key }.forEach { st ->
                            val badgeCol = when {
                                st.isPqcProtected -> AccentGreen
                                st.kind == com.chirasu.mimiai.network.TunnelTransportKind.BLOCKED_STRICT -> AccentRed
                                else -> AccentAmber
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = st.key,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp
                                )
                                Text(
                                    text = if (st.isPqcProtected) "🛡 ${st.shortBadge}" else st.shortBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = badgeCol
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    AppGraph.pqcTunnels.invalidateAll()
                                    FleetSshPool.invalidateAll()
                                }
                                status = "✓ Reset SSH session pool & PQC HTTP tunnels (will reconnect on next request)."
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Reset Tunnels", style = MaterialTheme.typography.labelSmall)
                    }
                    if (onRequestPqcAudit != null) {
                        Button(
                            onClick = onRequestPqcAudit,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = AccentCyan.copy(alpha = 0.16f),
                                contentColor = AccentCyan
                            ),
                            border = androidx.compose.foundation.BorderStroke(1.dp, AccentCyan.copy(alpha = 0.5f)),
                            modifier = Modifier.weight(1.1f)
                        ) {
                            Icon(Icons.Rounded.Shield, null, modifier = Modifier.size(14.dp), tint = AccentCyan)
                            Spacer(Modifier.width(4.dp))
                            Text("PQC Fleet Audit", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 10.dp))

                // PQC-Encrypted Sudo Vault (ML-KEM-768 + HKDF-SHA256 + AES-256-GCM)
                Column(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Lock, null, tint = AccentCyan, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "PQC Sudo Vault (${vaultStatus.totalEntries} sealed)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = AccentCyan
                        )
                    }
                    Text(
                        text = "${vaultStatus.algorithm}" +
                            (if (vaultStatus.hardwareBacked) " • Android Keystore TEE" else "") +
                            (if (vaultStatus.publicKeyFingerprint.isNotBlank()) "\nKey: ${vaultStatus.publicKeyFingerprint}" else "") +
                            "\nStored: " +
                            (if (vaultStatus.hasFleetDefault) "Fleet default" else "No fleet default") +
                            (if (vaultStatus.storedHosts.isNotEmpty()) " + ${vaultStatus.storedHosts.size} node override(s)" else ""),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 3.dp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { AppGraph.sudoVault.rotateKeyPair() }
                                    status = "✓ Rotated ML-KEM-768 vault keypair & re-sealed all entries."
                                }
                            },
                            modifier = Modifier.weight(1.2f)
                        ) {
                            Text("Rotate ML-KEM Key", style = MaterialTheme.typography.labelSmall)
                        }
                        OutlinedButton(
                            onClick = {
                                if (!confirmWipeVault) {
                                    confirmWipeVault = true
                                } else {
                                    confirmWipeVault = false
                                    scope.launch {
                                        withContext(Dispatchers.IO) { AppGraph.sudoVault.clearAll() }
                                        status = "✓ Wiped all entries from PQC Sudo Vault."
                                    }
                                }
                            },
                            enabled = vaultStatus.totalEntries > 0,
                            modifier = Modifier.weight(0.9f)
                        ) {
                            Text(
                                text = if (confirmWipeVault) "Confirm Wipe?" else "Wipe Vault",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (confirmWipeVault) AccentRed else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 10.dp))

                // TOFU Host Key Pinning Summary
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "TOFU SSH Host-Key Pins (${pinnedKeys.size} hosts)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Pins each host's public key on first connect and blocks MITM / key changes.",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            if (!confirmClearPins) {
                                confirmClearPins = true
                            } else {
                                confirmClearPins = false
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        FleetHostKeyStore.shared().clearAll()
                                        FleetSshPool.invalidateAll()
                                        AppGraph.pqcTunnels.invalidateAll()
                                    }
                                    status = "✓ Cleared all TOFU host-key pins."
                                }
                            }
                        },
                        enabled = pinnedKeys.isNotEmpty()
                    ) {
                        Text(
                            text = if (confirmClearPins) "Confirm Clear?" else "Clear Pins",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (confirmClearPins) AccentRed else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 10.dp))

                // Chat Confirmation Gate Switch
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Confirm Reboots & Upgrades in Chat",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Shows inline Confirm / Cancel buttons before Mimi reboots a node or applies OS updates. Bypass anytime with /reboot! or --force.",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = confirmDestructive,
                        onCheckedChange = { scope.launch { prefs.setFleetConfirmDestructive(it) } }
                    )
                }
            }
        }
    }
}

@Composable
private fun NodeRow(
    node: FleetNode,
    ping: PingResult?,
    samples: List<Long?>,
    keyed: Boolean,
    effectiveAccount: String,
    crypto: SshCryptoInfo?,
    error: String?,
    expanded: Boolean,
    onToggle: () -> Unit,
    onPing: () -> Unit,
    actions: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = if (expanded) 0.95f else 0.65f),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (expanded) Modifier.border(1.dp, AccentCyan.copy(alpha = 0.5f), RoundedCornerShape(10.dp)) else Modifier)
    ) {
        Column {
            Row(
                modifier = Modifier.clickable(onClick = onToggle).padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                ping == null -> Color.Gray.copy(alpha = 0.4f)
                                ping.isReachable -> AccentGreen
                                else -> AccentRed
                            }
                        )
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(node.hostname, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        if (keyed) {
                            Spacer(Modifier.width(6.dp))
                            Text("🔑", style = MaterialTheme.typography.labelSmall)
                        }
                        if (crypto != null && crypto.kex.isNotBlank()) {
                            Spacer(Modifier.width(6.dp))
                            val pqcCol = if (crypto.isHybridPqc) AccentCyan else AccentAmber
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = pqcCol.copy(alpha = 0.14f)
                            ) {
                                Text(
                                    text = if (crypto.isHybridPqc) "🛡 ${crypto.pqcTier}" else "CLASSIC",
                                    fontSize = 8.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = pqcCol,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Text(node.personaLabel, style = MaterialTheme.typography.labelSmall, color = AccentCyan, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${node.ip} • $effectiveAccount" + (if (node.description.isNotBlank()) " • ${node.description}" else ""),
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    error?.let { Text("✕ $it", fontSize = 10.sp, color = AccentAmber) }
                }
                if (samples.size >= 2) {
                    Sparkline(samples, Modifier.size(width = 52.dp, height = 18.dp).padding(end = 6.dp))
                }
                ping?.let {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = (if (it.isReachable) AccentGreen else AccentRed).copy(alpha = 0.15f),
                        modifier = Modifier.padding(end = 4.dp)
                    ) {
                        Text(
                            text = if (it.isReachable) "${it.latencyMs}ms" else "Offline",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = if (it.isReachable) AccentGreen else AccentRed,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                IconButton(onClick = onPing, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.Refresh, "Ping ${node.hostname}", modifier = Modifier.size(16.dp))
                }
            }
            AnimatedVisibility(expanded) {
                Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) { actions() }
            }
        }
    }
}

/** Per-node credential, live telemetry & Control Plane actions (Updates, Reboot, Custom SSH). */
@Composable
private fun NodeActions(
    node: FleetNode,
    keyed: Boolean,
    account: String,
    onAccountChange: (String) -> Unit,
    deploying: Boolean,
    probing: Boolean,
    controlBusy: Boolean,
    telemetry: FleetTelemetry?,
    controlResult: FleetCommandResult?,
    pinnedKey: com.chirasu.mimiai.network.PinnedHostKey?,
    hasSavedFleetPass: Boolean,
    hasVaultEntry: Boolean,
    busy: Boolean,
    onDeploy: () -> Unit,
    onProbeSsh: () -> Unit,
    onCheckUpdates: () -> Unit,
    onApplyUpdates: () -> Unit,
    onPqcAudit: () -> Unit,
    onRebootNode: () -> Unit,
    onShutdownNode: () -> Unit,
    onClearNodeVault: () -> Unit,
    onInspect: (InspectCategory) -> Unit,
    onAskResident: ((String) -> Unit)? = null,
    onOpenResidentTab: ((String) -> Unit)? = null,
    onSummonResidentToBridge: ((String) -> Unit)? = null,
    onRetryWithSudo: (FleetCommandResult, String, Boolean, Boolean, Boolean) -> Unit,
    onResetPin: () -> Unit,
    onRunCommand: (String) -> Unit,
    deepVitals: FleetOverseer2.NodeDeepVitals? = null,
    vitalsBusy: Boolean = false,
    onFetchDeepVitals: () -> Unit = {},
    onRestartService: (String) -> Unit = {},
    onTailServiceLogs: (String) -> Unit = {},
    onOpenTerminalSftp: ((Int) -> Unit)? = null,
) {
    var customCmd by remember(node.hostname) { mutableStateOf("") }
    var confirmUpdate by remember(node.hostname) { mutableStateOf(false) }
    var confirmReboot by remember(node.hostname) { mutableStateOf(false) }
    var confirmShutdown by remember(node.hostname) { mutableStateOf(false) }

    Column {
        OutlinedTextField(
            value = account,
            onValueChange = onAccountChange,
            label = { Text("Account on ${node.hostname}", style = MaterialTheme.typography.labelSmall) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onDeploy,
                enabled = !busy,
                modifier = Modifier.weight(1f)
            ) {
                if (deploying) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                } else {
                    Icon(Icons.Rounded.VpnKey, null, modifier = Modifier.size(14.dp))
                }
                Spacer(Modifier.width(6.dp))
                Text(if (keyed) "Re-deploy Key" else "Deploy Key")
            }
            OutlinedButton(
                onClick = onProbeSsh,
                enabled = !busy && !probing,
                modifier = Modifier.weight(1f)
            ) {
                if (probing) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(14.dp))
                }
                Spacer(Modifier.width(6.dp))
                Text("SSH Telemetry")
            }
        }

        // Pillar 4: Fallback-Ready Interactive PTY Terminal, SFTP Config Editor & Container Stack
        if (onOpenTerminalSftp != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(onClick = { onOpenTerminalSftp(0) }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Terminal, null, modifier = Modifier.size(14.dp), tint = AccentCyan)
                    Spacer(Modifier.width(4.dp))
                    Text("PTY Shell", style = MaterialTheme.typography.labelSmall)
                }
                OutlinedButton(onClick = { onOpenTerminalSftp(1) }, modifier = Modifier.weight(1f)) {
                    Text("SFTP / Files", style = MaterialTheme.typography.labelSmall)
                }
                OutlinedButton(onClick = { onOpenTerminalSftp(2) }, modifier = Modifier.weight(1f)) {
                    Text("Containers", style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        // Fleet Overseer 2.0: Live GPU & AI/Infra Service Health card
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onFetchDeepVitals,
                enabled = !busy && !vitalsBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (vitalsBusy) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    Text("Checking GPU & Services…", style = MaterialTheme.typography.labelSmall)
                } else {
                    Icon(Icons.Rounded.Hub, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("GPU & Service Health (Overseer 2.0)", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (deepVitals != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            ) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!deepVitals.error.isNullOrBlank()) {
                        Text(deepVitals.error, style = MaterialTheme.typography.labelSmall, color = AccentRed)
                    } else {
                        deepVitals.cpuTempC?.let { t ->
                            Text("CPU Thermal: ${t}°C", style = MaterialTheme.typography.labelSmall, color = AccentCyan, fontFamily = FontFamily.Monospace)
                        }
                        if (deepVitals.gpus.isEmpty()) {
                            Text("GPU: No NVIDIA/AMD telemetry detected", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            deepVitals.gpus.forEach { g ->
                                Text("GPU: ${g.summary}", style = MaterialTheme.typography.labelSmall, color = AccentGreen, fontFamily = FontFamily.Monospace)
                            }
                        }
                        if (deepVitals.services.isEmpty()) {
                            Text("Services: No monitored AI/Constellation units loaded", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            deepVitals.services.forEach { svc ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "${if (svc.isHealthy) "●" else "○"} ${svc.name} (${svc.state})",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = if (svc.isHealthy) AccentGreen else AccentRed,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        OutlinedButton(
                                            onClick = { onTailServiceLogs(svc.name) },
                                            enabled = !busy,
                                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) { Text("Logs", fontSize = 10.sp) }
                                        OutlinedButton(
                                            onClick = { onRestartService(svc.name) },
                                            enabled = !busy,
                                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) { Text("Restart", fontSize = 10.sp, color = AccentAmber) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Control Plane Actions Row: Check Updates, Apply Updates, PQC Audit
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedButton(
                onClick = {
                    confirmUpdate = false
                    confirmReboot = false
                    confirmShutdown = false
                    onCheckUpdates()
                },
                enabled = !busy,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Rounded.SystemUpdateAlt, null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("Upd?", style = MaterialTheme.typography.labelSmall)
            }
            OutlinedButton(
                onClick = {
                    confirmReboot = false
                    confirmShutdown = false
                    if (!confirmUpdate) {
                        confirmUpdate = true
                    } else {
                        confirmUpdate = false
                        onApplyUpdates()
                    }
                },
                enabled = !busy,
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = if (confirmUpdate) "Confirm?" else "Upgrade",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (confirmUpdate) AccentAmber else MaterialTheme.colorScheme.primary
                )
            }
            OutlinedButton(
                onClick = {
                    confirmUpdate = false
                    confirmReboot = false
                    confirmShutdown = false
                    onPqcAudit()
                },
                enabled = !busy,
                modifier = Modifier.weight(0.9f)
            ) {
                Icon(Icons.Rounded.Shield, null, modifier = Modifier.size(14.dp), tint = AccentCyan)
                Spacer(Modifier.width(3.dp))
                Text("PQC", style = MaterialTheme.typography.labelSmall, color = AccentCyan)
            }
        }

        // Power Lifecycle Row: Reboot & Shutdown (both double-tap confirmed)
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedButton(
                onClick = {
                    confirmUpdate = false
                    confirmShutdown = false
                    if (!confirmReboot) {
                        confirmReboot = true
                    } else {
                        confirmReboot = false
                        onRebootNode()
                    }
                },
                enabled = !busy,
                colors = if (confirmReboot) ButtonDefaults.outlinedButtonColors(contentColor = AccentAmber) else ButtonDefaults.outlinedButtonColors(),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(14.dp), tint = if (confirmReboot) AccentAmber else MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Text(
                    text = if (confirmReboot) "Confirm Reboot?" else "Restart / Reboot",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (confirmReboot) AccentAmber else MaterialTheme.colorScheme.onSurface
                )
            }
            OutlinedButton(
                onClick = {
                    confirmUpdate = false
                    confirmReboot = false
                    if (!confirmShutdown) {
                        confirmShutdown = true
                    } else {
                        confirmShutdown = false
                        onShutdownNode()
                    }
                },
                enabled = !busy,
                colors = if (confirmShutdown) ButtonDefaults.outlinedButtonColors(contentColor = AccentRed) else ButtonDefaults.outlinedButtonColors(),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Rounded.PowerSettingsNew, null, modifier = Modifier.size(14.dp), tint = if (confirmShutdown) AccentRed else AccentRed.copy(alpha = 0.75f))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = if (confirmShutdown) "Confirm Poweroff?" else "Shut Down",
                    style = MaterialTheme.typography.labelSmall,
                    color = AccentRed
                )
            }
        }

        if (hasVaultEntry) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "🔐 PQC Sudo Vault (ML-KEM-768) sealed for ${node.hostname}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    color = AccentCyan,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "Clear",
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 10.sp,
                    color = AccentAmber,
                    modifier = Modifier.clickable(onClick = onClearNodeVault).padding(start = 8.dp)
                )
            }
        }

        // Deep Inspection Chips Row (Services, Temps/GPU, Top Procs, Docker, Net/Ports, Logs, Storage, Deep Triage)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Inspect",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = AccentCyan
            )
            InspectCategory.entries.forEach { cat ->
                FilterChip(
                    selected = controlResult?.action == cat.actionType,
                    onClick = {
                        confirmUpdate = false
                        confirmReboot = false
                        onInspect(cat)
                    },
                    enabled = !busy,
                    label = { Text(cat.chipLabel, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }

        val hostResidents = remember(node.hostname) { ChirasuCardDeck.residentsForHost(node.hostname) }
        var pickedResidentId by remember(node.hostname) {
            mutableStateOf(hostResidents.firstOrNull()?.id ?: node.primaryResident)
        }
        val activeResident = remember(node.hostname, pickedResidentId, hostResidents) {
            hostResidents.firstOrNull { it.id == pickedResidentId } ?: hostResidents.firstOrNull()
        }
        val activeResToken = activeResident?.id ?: node.primaryResident
        val activeResLabel = activeResident?.name ?: node.primaryResident

        if (hostResidents.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                hostResidents.forEach { r ->
                    FilterChip(
                        selected = r.id == activeResident?.id,
                        onClick = { pickedResidentId = r.id },
                        label = { Text("${r.name} (${r.designation})", style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
        }

        if (onOpenResidentTab != null || onSummonResidentToBridge != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onOpenResidentTab != null) {
                    Button(
                        onClick = { onOpenResidentTab(activeResToken) },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "💬 1:1 Tab ($activeResLabel)",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                if (onSummonResidentToBridge != null) {
                    OutlinedButton(
                        onClick = { onSummonResidentToBridge(activeResToken) },
                        enabled = !busy,
                        border = androidx.compose.foundation.BorderStroke(1.dp, AccentCyan.copy(alpha = 0.5f)),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "✦ Bridge ($activeResLabel)",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = AccentCyan,
                        )
                    }
                }
            }
        }

        if (onAskResident != null) {
            OutlinedButton(
                onClick = { onAskResident(activeResLabel) },
                enabled = !busy,
                border = androidx.compose.foundation.BorderStroke(1.dp, AccentCyan.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
            ) {
                Icon(Icons.Rounded.Hub, null, tint = AccentCyan, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Ask $activeResLabel to Check ${node.hostname}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = AccentCyan
                )
            }
        }

        if (pinnedKey != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "📌 TOFU: ${pinnedKey.keyType} ${pinnedKey.sha256Fingerprint.take(24)}…",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "Reset pin",
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 10.sp,
                    color = AccentAmber,
                    modifier = Modifier.clickable(onClick = onResetPin).padding(start = 8.dp)
                )
            }
        }

        // Custom SSH Command Execution Box
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = customCmd,
                onValueChange = { customCmd = it },
                label = { Text("SSH command (e.g. lsblk, df -h, sudo sv status)", style = MaterialTheme.typography.labelSmall) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = { if (customCmd.isNotBlank()) onRunCommand(customCmd) },
                enabled = !busy && customCmd.isNotBlank(),
                modifier = Modifier.padding(top = 4.dp)
            ) {
                if (controlBusy) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                } else {
                    Icon(Icons.Rounded.PlayArrow, "Run command", modifier = Modifier.size(16.dp))
                }
            }
        }

        if (telemetry != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            ) {
                Column(Modifier.padding(10.dp)) {
                    if (telemetry.error != null) {
                        Text(
                            text = "SSH Error: ${telemetry.error}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentRed
                        )
                    } else {
                        val ramStr = if (telemetry.memTotalMb > 0) "${telemetry.memUsedMb}/${telemetry.memTotalMb} MB (${telemetry.memPct}%)" else "—"
                        val diskStr = if (telemetry.diskTotal.isNotBlank()) "${telemetry.diskUsed}/${telemetry.diskTotal} (${telemetry.diskPct}%)" else "—"
                        Text(
                            text = "${telemetry.osInfo.ifBlank { node.os }} · up ${telemetry.uptime.ifBlank { "?" }} (${telemetry.latencyMs}ms)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = AccentGreen
                        )
                        Text(
                            text = "Load: ${telemetry.loadAvg.ifBlank { "—" }}  ·  RAM: $ramStr  ·  Disk: $diskStr",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
            }
        }

        if (controlResult != null) {
            val isRebooting = controlResult.action == "reboot" &&
                (controlResult.rebootState == "DISPATCHED" || controlResult.rebootState == "GOING_DOWN" || controlResult.rebootState == "REBOOTING")
            val headerColor = when {
                controlResult.blockedReason != null || controlResult.error != null -> AccentRed
                controlResult.sudoRequired -> AccentAmber
                isRebooting -> AccentCyan
                controlResult.exitCode > 0 -> AccentAmber
                else -> AccentGreen
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color.Black.copy(alpha = 0.85f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .border(1.dp, headerColor.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            ) {
                Column(Modifier.padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (controlResult.sudoRequired) Icons.Rounded.Lock else Icons.Rounded.Terminal,
                            null,
                            tint = headerColor,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = controlResult.summary.ifBlank { controlResult.command },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = headerColor
                        )
                    }
                    if (isRebooting) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                            color = AccentCyan,
                            trackColor = AccentCyan.copy(alpha = 0.2f)
                        )
                    }
                    val outText = buildString {
                        if (controlResult.stdout.isNotBlank()) append(controlResult.stdout)
                        if (controlResult.stderr.isNotBlank()) {
                            if (isNotEmpty()) append("\n")
                            append("[stderr] ").append(controlResult.stderr)
                        }
                        if (isEmpty() && controlResult.error != null) append(controlResult.error)
                    }
                    if (outText.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = outText.take(1800),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = Color.White.copy(alpha = 0.88f)
                        )
                    }
                }
            }

            if (controlResult.sudoRequired && !controlResult.hostKeyChanged && !controlResult.authRequired) {
                var sudoPass by remember(controlResult) { mutableStateOf("") }
                var sudoVisible by remember(node.hostname, controlResult.action) { mutableStateOf(false) }
                var grantNopasswd by remember(node.hostname, controlResult.action) { mutableStateOf(true) }
                var saveToNodeVault by remember(node.hostname, controlResult.action) { mutableStateOf(true) }
                var saveAsFleet by remember(node.hostname, controlResult.action, hasSavedFleetPass) {
                    mutableStateOf(!hasSavedFleetPass)
                }
                val sudoRejected = controlResult.stderr.contains("incorrect password", true) ||
                    controlResult.stderr.contains("Sorry, try again", true) ||
                    controlResult.stderr.contains("Authentication failed", true)

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .border(1.dp, (if (sudoRejected) AccentRed else AccentAmber).copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Lock, null, tint = if (sudoRejected) AccentRed else AccentAmber, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "SUDO PASSWORD REQUIRED // ${node.hostname.uppercase()}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = if (sudoRejected) AccentRed else AccentAmber
                            )
                        }
                        Text(
                            text = if (sudoRejected) {
                                "⚠ Sudo password rejected — enter the correct password for ${account.trim().ifBlank { node.defaultUser }}:"
                            } else {
                                "Enter sudo password for ${account.trim().ifBlank { node.defaultUser }} to elevate & retry:"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (sudoRejected) AccentRed else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                        OutlinedTextField(
                            value = sudoPass,
                            onValueChange = { sudoPass = it },
                            label = { Text("Sudo password", style = MaterialTheme.typography.labelSmall) },
                            singleLine = true,
                            visualTransformation = if (sudoVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { sudoVisible = !sudoVisible }) {
                                    Icon(
                                        if (sudoVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable { grantNopasswd = !grantNopasswd }.padding(top = 2.dp)
                        ) {
                            Checkbox(
                                checked = grantNopasswd,
                                onCheckedChange = { grantNopasswd = it },
                                modifier = Modifier.size(30.dp)
                            )
                            Text(
                                text = "Grant Overseer NOPASSWD on ${node.hostname}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable { saveToNodeVault = !saveToNodeVault }
                        ) {
                            Checkbox(
                                checked = saveToNodeVault,
                                onCheckedChange = { saveToNodeVault = it },
                                modifier = Modifier.size(30.dp)
                            )
                            Text(
                                text = "Store in PQC Sudo Vault (ML-KEM-768) for ${node.hostname}",
                                style = MaterialTheme.typography.labelSmall,
                                color = AccentCyan
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable { saveAsFleet = !saveAsFleet }
                        ) {
                            Checkbox(
                                checked = saveAsFleet,
                                onCheckedChange = { saveAsFleet = it },
                                modifier = Modifier.size(30.dp)
                            )
                            Text(
                                text = "Also save as fleet-wide default in PQC Vault",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(
                            onClick = {
                                if (sudoPass.isNotBlank()) {
                                    onRetryWithSudo(controlResult, sudoPass, grantNopasswd, saveToNodeVault, saveAsFleet)
                                }
                            },
                            enabled = !busy && sudoPass.isNotBlank(),
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                        ) {
                            if (controlBusy) {
                                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                                Spacer(Modifier.width(6.dp))
                            } else {
                                Icon(Icons.Rounded.Lock, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                text = if (grantNopasswd) "Elevate & Retry" else "One-Time Sudo & Retry",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }

        Text(
            text = if (keyed) "Already keyed — Apply to All skips this node. Re-deploy rewrites the key here only."
                   else "Uses the fleet password below to install Mimi's key, then verifies a password-free login.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}

/** Tiny latency history; gaps (no reply) are drawn as red ticks on the baseline. */
@Composable
private fun Sparkline(samples: List<Long?>, modifier: Modifier) {
    Canvas(modifier) {
        val values = samples.filterNotNull()
        val max = (values.maxOrNull() ?: 1L).coerceAtLeast(10L).toFloat()
        val step = if (samples.size > 1) size.width / (samples.size - 1) else size.width
        var prev: Offset? = null
        samples.forEachIndexed { i, v ->
            val x = i * step
            if (v == null) {
                drawLine(AccentRed, Offset(x, size.height), Offset(x, size.height - 4f), strokeWidth = 2f)
                prev = null
            } else {
                val point = Offset(x, size.height - (v / max) * size.height)
                prev?.let { drawLine(AccentGreen, it, point, strokeWidth = 2.5f, cap = StrokeCap.Round) }
                prev = point
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String, color: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        color = color
    )
}
