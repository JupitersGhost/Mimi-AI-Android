package com.chirasu.mimiai.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.R
import com.chirasu.mimiai.crypto.BiometricGate
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.ChatRepository
import com.chirasu.mimiai.data.ChirasuCardDeck
import com.chirasu.mimiai.data.FleetHardwareEntity
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.ResidentRegistry
import com.chirasu.mimiai.network.CollectorStreamClient
import com.chirasu.mimiai.network.FleetPowerAndHardwareBus
import com.chirasu.mimiai.network.FleetSsh
import com.chirasu.mimiai.network.HeadscaleController
import com.chirasu.mimiai.network.UniversalNodeController
import com.chirasu.mimiai.rag.FleetConfigRagIndexer
import com.chirasu.mimiai.ui.Destinations
import com.chirasu.mimiai.ui.components.ChirasuTopologyMapCard
import com.chirasu.mimiai.ui.components.ConstellationPanel
import com.chirasu.mimiai.ui.components.MainBottomBar
import com.chirasu.mimiai.ui.components.NodeTerminalSftpDialog
import kotlinx.coroutines.launch

/** Dedicated Constellation tab: CHIRASU Live Topology, War Room, Fallback Workstations, PTY/SFTP & Fleet Control Plane. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ConstellationScreen(nav: NavHostController) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val nodes by FleetRegistry.nodesFlow.collectAsStateWithLifecycle()
    val livePings by com.chirasu.mimiai.network.FleetPinger.latestPings.collectAsStateWithLifecycle()
    val routeStatuses by AppGraph.routeMonitor.statuses.collectAsStateWithLifecycle()
    val collectorFrame by CollectorStreamClient.latestFrame.collectAsStateWithLifecycle()
    val sseConnected by CollectorStreamClient.streamConnected.collectAsStateWithLifecycle()
    val cryptoByHost by FleetSsh.lastCryptoByHost.collectAsStateWithLifecycle()
    val hardwareRows by AppGraph.db.fleetDao().observeHardware().collectAsStateWithLifecycle(initialValue = emptyList())

    val quarantinedSet = remember(hardwareRows) {
        hardwareRows.filter { it.quarantined }.map { it.hostname }.toSet()
    }
    val collectorOnlineMap = remember(collectorFrame, routeStatuses) {
        val base = LinkedHashMap<String, Boolean>()
        routeStatuses[BuiltIns.ROUTE_W5500_RX470]?.let { st ->
            if (st == com.chirasu.mimiai.network.RouteMonitor.Status.ONLINE) base["demo-gpu-02"] = true
            else if (st == com.chirasu.mimiai.network.RouteMonitor.Status.OFFLINE) base["demo-gpu-02"] = false
        }
        routeStatuses[BuiltIns.ROUTE_GTX]?.let { st ->
            if (st == com.chirasu.mimiai.network.RouteMonitor.Status.ONLINE) base["demo-gpu-win"] = true
            else if (st == com.chirasu.mimiai.network.RouteMonitor.Status.OFFLINE) base["demo-gpu-win"] = false
        }
        collectorFrame?.nodes?.forEach { (host, sample) -> base[host] = sample.online }
        base
    }

    var terminalDialogNode by remember { mutableStateOf<Pair<FleetNode, Int>?>(null) }
    var wolSetupHost by remember { mutableStateOf<String?>(null) }
    var wolMacInput by remember { mutableStateOf("") }
    var bootstrapScriptDialog by remember { mutableStateOf<String?>(null) }
    var workstationSummary by remember { mutableStateOf("") }
    var actionBusy by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        CollectorStreamClient.startForegroundSse()
        onDispose { CollectorStreamClient.stopForegroundSse() }
    }

    fun dispatchToMimiCommand(cmd: String) {
        scope.launch {
            AppGraph.preferences.setSelectedCharacter(BuiltIns.CHARACTER_MIMI)
            val repo = ChatRepository(context, AppGraph.db, AppGraph.preferences)
            val conv = AppGraph.db.conversationDao().latestForCharacter(BuiltIns.CHARACTER_MIMI)
                ?: repo.createConversation(BuiltIns.CHARACTER_MIMI)
            repo.send(conv.id, cmd)
            nav.navigate(Destinations.chat(conv.id))
        }
    }

    fun openResidentPersonalTab(hostname: String, residentToken: String) {
        scope.launch {
            val repo = ChatRepository(context, AppGraph.db, AppGraph.preferences)
            val charId = ChirasuCardDeck.resolveOrSeedResidentCharacterId(
                context = context,
                db = AppGraph.db,
                hostname = hostname,
                residentToken = residentToken,
            )
            AppGraph.preferences.setSelectedCharacter(charId)
            val conv = repo.latestOrCreate(charId)
            nav.navigate(Destinations.chat(conv.id)) { launchSingleTop = true }
        }
    }

    fun summonResidentToOverseerBridge(hostname: String, residentToken: String) {
        scope.launch {
            val repo = ChatRepository(context, AppGraph.db, AppGraph.preferences)
            val charId = ChirasuCardDeck.resolveOrSeedResidentCharacterId(
                context = context,
                db = AppGraph.db,
                hostname = hostname,
                residentToken = residentToken,
            )
            val bridge = repo.getOrCreateBridgeRoom()
            val participants = com.chirasu.mimiai.network.OverseerBridgeEngine.parseParticipantIds(
                bridge.participantIds,
                bridge.characterId,
            ).toMutableList()
            val now = System.currentTimeMillis()
            if (charId !in participants) {
                participants.add(charId)
                AppGraph.db.conversationDao().setParticipantIds(bridge.id, participants.joinToString(","), now)
            }
            if (bridge.banterLimit < 1) {
                AppGraph.db.conversationDao().setBanterLimit(bridge.id, 2, now)
            }
            nav.navigate(Destinations.chat(bridge.id)) { launchSingleTop = true }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(R.drawable.chirasu_logo),
                            contentDescription = "CHIRASU",
                            modifier = Modifier.size(34.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("Constellation", fontWeight = FontWeight.Bold)
                            Text(
                                if (sseConnected) "CHIRASU NERVE MESH • SSE LIVE" else "CHIRASU CONTROL PLANE",
                                fontSize = 9.sp,
                                letterSpacing = 1.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
            )
        },
        bottomBar = { MainBottomBar(nav, "constellation") },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { inner ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner),
            contentAlignment = Alignment.TopCenter,
        ) {
            val isWideNoc = maxWidth >= 720.dp
            Column(
                modifier = Modifier
                    .then(if (isWideNoc) Modifier.widthIn(max = 1120.dp).fillMaxWidth() else Modifier.fillMaxSize())
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = if (isWideNoc) 24.dp else 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // ─── Pillar 7: Interactive CHIRASU Topology Map, PTY/SFTP, WoL, Quarantine & War Room ───
                ChirasuTopologyMapCard(
                    linuxNodes = nodes,
                    pingResults = livePings,
                    collectorOnlineByHost = collectorOnlineMap,
                    cryptoByHost = cryptoByHost,
                    quarantinedHosts = quarantinedSet,
                    sseConnected = sseConnected,
                    onOpenDirectOperativeChat = { hostname, residentToken ->
                        openResidentPersonalTab(hostname, residentToken)
                    },
                    onSummonToBridge = { hostname, residentToken ->
                        summonResidentToOverseerBridge(hostname, residentToken)
                    },
                    onOpenTerminalSftp = { targetNode, tab ->
                        terminalDialogNode = targetNode to tab
                    },
                    onWakeNode = { hostname ->
                        scope.launch {
                            val hw = AppGraph.db.fleetDao().getHardware(hostname)
                            if (hw?.macAddress.isNullOrBlank()) {
                                wolSetupHost = hostname
                                wolMacInput = ""
                            } else {
                                val r = FleetPowerAndHardwareBus.wakeNode(context, hostname)
                                snackbar.showSnackbar(r.message)
                            }
                        }
                    },
                    onToggleQuarantine = { hostname, quarantine ->
                        BiometricGate.authenticate(
                            context = context,
                            title = if (quarantine) "Red-Alert Node Quarantine" else "Lift Node Quarantine",
                            subtitle = "Confirm zero-trust firewall & route action on $hostname",
                            onSuccess = {
                                scope.launch {
                                    val r = HeadscaleController.setNodeQuarantine(context, hostname, quarantine)
                                    snackbar.showSnackbar(r.message)
                                }
                            },
                        )
                    },
                    onLaunchWarRoom = {
                        dispatchToMimiCommand("/warroom Full Constellation Security, Headscale & GPU Cluster Readiness")
                    },
                )

                // ─── Pillars 3, 4, 6 & 7: GPU Workstations, Zero-Touch Bootstrap & Fleet Config Vault Sync ───
                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("GPU Workstations, Zero-Touch Mesh & Config RAG", fontWeight = FontWeight.Bold)
                        Text(
                            "3-tier fallback controls for demo-gpu-02 (Qwen3.6 32B) & demo-gpu-win (GTX 1080 Ti), Headscale PQC onboarding, and Vault RAG.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(
                                enabled = !actionBusy,
                                onClick = {
                                    actionBusy = true
                                    scope.launch {
                                        val w1 = UniversalNodeController.inspectWorkstationWithFallback(context, "demo-gpu-02")
                                        val w2 = UniversalNodeController.inspectWorkstationWithFallback(context, "demo-gpu-win")
                                        workstationSummary = "• ${w1.hostname}: ${w1.tier.badge} (${w1.activeModel.ifBlank { "Qwen3.6-32B" }})\n• ${w2.hostname}: ${w2.tier.badge} (${w2.activeModel.ifBlank { "Qwen3-14B" }})"
                                        actionBusy = false
                                    }
                                },
                            ) { Text("Probe GPU Rigs") }

                            OutlinedButton(
                                onClick = {
                                    wolSetupHost = "demo-gpu-02"
                                    wolMacInput = hardwareRows.firstOrNull { it.hostname == "demo-gpu-02" }?.macAddress.orEmpty()
                                },
                            ) { Text("Set GPU WoL MAC") }

                            OutlinedButton(
                                enabled = !actionBusy,
                                onClick = {
                                    BiometricGate.authenticate(
                                        context = context,
                                        title = "Mint Zero-Touch Bootstrap",
                                        subtitle = "Create 1h Headscale key + PQC SSH script",
                                        onSuccess = {
                                            actionBusy = true
                                            scope.launch {
                                                val res = HeadscaleController.generateZeroTouchBootstrap(context)
                                                if (res.ok && res.data != null) {
                                                    bootstrapScriptDialog = res.data.oneLinerScript
                                                } else {
                                                    snackbar.showSnackbar(res.message)
                                                }
                                                actionBusy = false
                                            }
                                        },
                                    )
                                },
                            ) { Text("Zero-Touch Bootstrap") }

                            OutlinedButton(
                                enabled = !actionBusy,
                                onClick = {
                                    actionBusy = true
                                    scope.launch {
                                        val msg = FleetConfigRagIndexer.syncFleetConfigsToVault(context)
                                        workstationSummary = msg
                                        actionBusy = false
                                    }
                                },
                            ) { Text("Sync Fleet Config RAG") }
                        }

                        if (workstationSummary.isNotBlank()) {
                            Text(
                                workstationSummary,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                ConstellationPanel(
                    onRequestSitRep = { dispatchToMimiCommand("/sitrep") },
                    onRequestPqcAudit = { dispatchToMimiCommand("/pqc-audit") },
                    onRequestUpdateSweep = { dispatchToMimiCommand("/updates all") },
                    onAskResident = { node, resident ->
                        dispatchToMimiCommand("Mimi, ask $resident to check on ${node.hostname} and its health")
                    },
                    onOpenResidentTab = { node, resident ->
                        openResidentPersonalTab(node.hostname, resident)
                    },
                    onSummonResidentToBridge = { node, resident ->
                        summonResidentToOverseerBridge(node.hostname, resident)
                    },
                    onOpenTerminalSftp = { targetNode, tab ->
                        terminalDialogNode = targetNode to tab
                    },
                )
            }
        }
    }

    terminalDialogNode?.let { (targetNode, initialTab) ->
        NodeTerminalSftpDialog(
            node = targetNode,
            initialTab = initialTab,
            onDismiss = { terminalDialogNode = null },
        )
    }

    if (wolSetupHost != null) {
        val host = wolSetupHost!!
        AlertDialog(
            onDismissRequest = { wolSetupHost = null },
            title = { Text("Configure Wake-on-LAN ($host)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Save $host's Ethernet MAC so Mimi & Tessa can wake it automatically over Tailnet via demo-nexus whenever a heavy query arrives.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("demo-gpu-02", "demo-gpu-win", "demo-handheld", "demo-exit-01").forEach { cand ->
                            OutlinedButton(onClick = {
                                wolSetupHost = cand
                                wolMacInput = hardwareRows.firstOrNull { it.hostname == cand }?.macAddress.orEmpty()
                            }) { Text(cand, fontSize = 11.sp) }
                        }
                    }
                    OutlinedTextField(
                        value = wolMacInput,
                        onValueChange = { wolMacInput = it },
                        label = { Text("MAC Address (AA:BB:CC:DD:EE:FF)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val norm = FleetPowerAndHardwareBus.normalizeMac(wolMacInput)
                        scope.launch {
                            if (norm == null) {
                                snackbar.showSnackbar("Invalid MAC format — expected AA:BB:CC:DD:EE:FF")
                            } else {
                                val prev = AppGraph.db.fleetDao().getHardware(host)
                                AppGraph.db.fleetDao().upsertHardware(
                                    (prev ?: FleetHardwareEntity(hostname = host)).copy(
                                        macAddress = norm,
                                        wolEnabled = true,
                                        updatedAt = System.currentTimeMillis(),
                                    )
                                )
                                val wakeRes = FleetPowerAndHardwareBus.wakeNode(context, host, norm)
                                wolSetupHost = null
                                snackbar.showSnackbar(wakeRes.message)
                            }
                        }
                    },
                ) { Text("Save & Wake Now") }
            },
            dismissButton = {
                TextButton(onClick = { wolSetupHost = null }) { Text("Cancel") }
            },
        )
    }

    if (bootstrapScriptDialog != null) {
        val script = bootstrapScriptDialog!!
        AlertDialog(
            onDismissRequest = { bootstrapScriptDialog = null },
            title = { Text("Zero-Touch PQC Node Bootstrap") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Run on any fresh Linux box to join Headscale, install Mimi's Ed25519 key, and harden sshd to ML-KEM-768 PQC KEX (key valid 1h):",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = script,
                        onValueChange = {},
                        readOnly = true,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    clipboard.setText(AnnotatedString(script))
                    bootstrapScriptDialog = null
                    scope.launch { snackbar.showSnackbar("Bootstrap one-liner copied to clipboard") }
                }) { Text("Copy One-Liner") }
            },
            dismissButton = {
                TextButton(onClick = { bootstrapScriptDialog = null }) { Text("Close") }
            },
        )
    }
}
