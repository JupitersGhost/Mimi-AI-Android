package com.chirasu.mimiai.ui.screens

import com.chirasu.mimiai.data.BuiltIns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeveloperMode
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.canSee
import com.chirasu.mimiai.network.FleetSshPool
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.TailnetAutoSync
import com.chirasu.mimiai.network.TailnetGuard
import com.chirasu.mimiai.network.TailnetState
import com.chirasu.mimiai.network.VisionClient
import com.chirasu.mimiai.ui.Destinations
import com.chirasu.mimiai.ui.components.LocalGgufHubCard
import com.chirasu.mimiai.ui.components.MainBottomBar
import com.chirasu.mimiai.ui.components.PulseDot
import com.chirasu.mimiai.util.BackupManager
import com.chirasu.mimiai.util.DevicePlatform
import com.chirasu.mimiai.util.RemoteSyncMeta
import com.chirasu.mimiai.util.SpeechInput
import com.chirasu.mimiai.util.SpeechOutput
import com.chirasu.mimiai.util.TailnetSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val StatusGreen = Color(0xFF00E676)
private val StatusAmber = Color(0xFFFFB300)
private val StatusRed = Color(0xFFFF5252)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(nav: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = AppGraph.preferences

    val routes by AppGraph.db.routeDao().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val statuses by AppGraph.routeMonitor.statuses.collectAsStateWithLifecycle()
    val tailnetStatus by TailnetGuard.status.collectAsStateWithLifecycle()
    val fleetNodes by FleetRegistry.nodesFlow.collectAsStateWithLifecycle()
    val keyedNodes by prefs.fleetKeyedNodes.collectAsStateWithLifecycle(initialValue = emptySet())
    val pqcWrapMode by prefs.pqcWrapMode.collectAsStateWithLifecycle(initialValue = "AUTO")
    val syncHost by prefs.syncHost.collectAsStateWithLifecycle(initialValue = "demo-lab")
    val savedSyncPass by prefs.syncPassphrase.collectAsStateWithLifecycle(initialValue = "")
    val lastSyncSummary by prefs.lastSyncSummary.collectAsStateWithLifecycle(initialValue = "")

    val autoFailover by prefs.autoFailover.collectAsStateWithLifecycle(initialValue = true)
    val autoMemory by prefs.autoMemory.collectAsStateWithLifecycle(initialValue = true)
    val notify by prefs.notifyReplies.collectAsStateWithLifecycle(initialValue = true)
    val preview by prefs.notificationPreview.collectAsStateWithLifecycle(initialValue = false)
    val promptOverride by prefs.promptOverride.collectAsStateWithLifecycle(initialValue = false)

    val installedGguf by AppGraph.localGguf.installedModels.collectAsStateWithLifecycle()
    val ggufEngine by AppGraph.localGguf.engineStatus.collectAsStateWithLifecycle()

    var verifyingTailnet by remember { mutableStateOf(false) }
    var syncingTailnet by remember { mutableStateOf(false) }
    var tailnetCheckNote by remember { mutableStateOf("") }
    var expandGguf by remember { mutableStateOf(false) }
    var expandVoice by remember { mutableStateOf(false) }
    var expandVision by remember { mutableStateOf(false) }
    var expandSearch by remember { mutableStateOf(false) }
    var expandTailnetSync by remember { mutableStateOf(false) }
    var expandAdvanced by remember { mutableStateOf(false) }
    var backupStatus by remember { mutableStateOf("") }
    var advancedNotice by remember { mutableStateOf("") }
    var syncPassField by remember(savedSyncPass) { mutableStateOf(savedSyncPass) }
    var syncPassVisible by remember { mutableStateOf(false) }
    var syncHostMenu by remember { mutableStateOf(false) }
    var syncBusy by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf("") }
    var remoteMeta by remember { mutableStateOf<RemoteSyncMeta?>(null) }
    var confirmPull by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        AppGraph.routeMonitor.start(scope)
        TailnetGuard.refreshStatus(context)
        withContext(Dispatchers.IO) { AppGraph.localGguf.refreshInstalledModels() }
    }

    val tailscaleLaunchIntent = remember(context) {
        context.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            runCatching { BackupManager.export(context, uri) }
                .onSuccess { backupStatus = "✓ Backup exported." }
                .onFailure { backupStatus = "✕ Export failed: ${it.message}" }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { BackupManager.import(context, uri) }
                .onSuccess { backupStatus = "✓ Backup restored." }
                .onFailure { backupStatus = "✕ Import failed: ${it.message}" }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Settings", fontWeight = FontWeight.Bold)
                        Text(
                            "${DevicePlatform.deviceShortName} • ${DevicePlatform.npuShortName}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            )
        },
        bottomBar = { MainBottomBar(nav, "settings") },
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ═══════════════════════ 0. SOVEREIGN SECURITY & OFFLINE KNOWLEDGE ═══════════════════════
            SectionHeader("SOVEREIGN PQC & OFFLINE KNOWLEDGE")
            val pqcAudit by AppGraph.pqcIdentity.audit.collectAsStateWithLifecycle()
            Card(
                onClick = { nav.navigate(Destinations.PQC_SECURITY) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Post-Quantum Security Fortress", fontWeight = FontWeight.Bold)
                        Text(
                            "ML-KEM-1024 + ML-DSA-65 + SLH-DSA • ${if (pqcAudit.dbEncryptedSqlCipher) "SQLCipher DB Encrypted" else "DB Standard"} • ${pqcAudit.trustedPeersCount} paired",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("Open →", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            Card(
                onClick = { nav.navigate(Destinations.KNOWLEDGE_VAULT) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Offline PQC Knowledge Vault (Local RAG)", fontWeight = FontWeight.Bold)
                        Text(
                            "Import PDFs, Markdown, code/configs & .zip archives encrypted with ML-KEM-1024",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("Open →", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            val bioLockEnabled by prefs.biometricLockEnabled.collectAsStateWithLifecycle(initialValue = false)
            val bioGraceSec by prefs.biometricGraceSec.collectAsStateWithLifecycle(initialValue = 60)
            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Biometric App Lock", fontWeight = FontWeight.Bold)
                            Text(
                                if (bioLockEnabled) "Locks after ${if (bioGraceSec == 0) "leaving immediately" else "${bioGraceSec / 60}m in background"}"
                                else "Protect chats, memories & Fleet SSH with fingerprint / device lock",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = bioLockEnabled,
                            onCheckedChange = { on -> scope.launch { prefs.setBiometricLockEnabled(on) } },
                        )
                    }
                    if (bioLockEnabled) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(0 to "Immediate", 60 to "1m", 300 to "5m", 900 to "15m").forEach { (sec, label) ->
                                FilterChip(
                                    selected = bioGraceSec == sec,
                                    onClick = { scope.launch { prefs.setBiometricGraceSec(sec) } },
                                    label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                )
                            }
                        }
                    }
                }
            }

            // Overseer Background Reliability, Thermal Telemetry & Security Mode (Pixel & S25 Ultra)
            val batteryUnrestricted = remember(context) { DevicePlatform.isIgnoringBatteryOptimizations(context) }
            val thermalLevel = remember(context) { DevicePlatform.currentThermalLevel(context) }
            val fullRootOverseer by prefs.fleetFullRootOverseer.collectAsStateWithLifecycle(initialValue = false)
            val sreAutoHeal by prefs.sreAutoHealTier0.collectAsStateWithLifecycle(initialValue = false)
            val autoWakeGpus by prefs.autoWakeGpuRoutes.collectAsStateWithLifecycle(initialValue = true)
            val savedCollectorUrl by prefs.overseerCollectorUrl.collectAsStateWithLifecycle(initialValue = "")
            val savedSecondaryCollectorUrl by prefs.overseerSecondaryCollectorUrl.collectAsStateWithLifecycle(initialValue = "")
            val savedNtfyUrl by prefs.overseerNtfyUrl.collectAsStateWithLifecycle(initialValue = "")
            val savedHeadscaleUrl by prefs.headscaleApiUrl.collectAsStateWithLifecycle(initialValue = "")
            var collectorField by remember(savedCollectorUrl) { mutableStateOf(savedCollectorUrl) }
            var secondaryCollectorField by remember(savedSecondaryCollectorUrl) { mutableStateOf(savedSecondaryCollectorUrl) }
            var ntfyField by remember(savedNtfyUrl) { mutableStateOf(savedNtfyUrl) }
            var headscaleUrlField by remember(savedHeadscaleUrl) { mutableStateOf(savedHeadscaleUrl) }
            var overseerActionStatus by remember { mutableStateOf("") }
            var expandOverseerInfra by remember { mutableStateOf(false) }

            Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clickable { expandOverseerInfra = !expandOverseerInfra },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Overseer Reliability, Battery & Collector", fontWeight = FontWeight.Bold)
                            Text(
                                "${if (batteryUnrestricted) "✓ Battery Unrestricted" else "⚠ Battery Optimized (may delay alerts)"} • Thermal: ${thermalLevel.label}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (batteryUnrestricted) MaterialTheme.colorScheme.onSurfaceVariant else StatusAmber,
                            )
                        }
                        Icon(if (expandOverseerInfra) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }
                    AnimatedVisibility(visible = expandOverseerInfra || !batteryUnrestricted) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!batteryUnrestricted) {
                                Text(
                                    if (DevicePlatform.isSamsung)
                                        "One UI Deep Sleep can freeze Fleet Watchdog & Tailscale VPN. Set both Mimi-AI and Tailscale to Unrestricted battery."
                                    else
                                        "Android Doze can defer background Watchdog alerts. Grant Unrestricted battery for continuous Overseer monitoring.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = StatusAmber,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        runCatching { context.startActivity(DevicePlatform.requestBatteryUnrestrictedIntent(context)) }
                                            .onFailure { context.startActivity(DevicePlatform.appDetailsSettingsIntent(context.packageName)) }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(if (batteryUnrestricted) "Mimi Battery OK" else "Unrestrict Mimi-AI", style = MaterialTheme.typography.labelSmall)
                                }
                                OutlinedButton(
                                    onClick = {
                                        runCatching { context.startActivity(DevicePlatform.appDetailsSettingsIntent("com.tailscale.ipn")) }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Tailscale Battery", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            HorizontalDivider()
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Full-Root Sudoers Provisioning", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        if (fullRootOverseer) "Grants NOPASSWD: ALL + Polkit on newly keyed Linux nodes."
                                        else "Least-privilege default: scoped sudoers (systemctl, journalctl, docker, tailscale, smartctl).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = fullRootOverseer,
                                    onCheckedChange = { on -> scope.launch { prefs.setFleetFullRootOverseer(on) } },
                                )
                            }
                            OutlinedTextField(
                                value = collectorField,
                                onValueChange = { collectorField = it },
                                label = { Text("Primary Collector 2.0 URL (SSE + Snapshot)", style = MaterialTheme.typography.labelSmall) },
                                placeholder = { Text("http://100.64.99.3:8787/snapshot") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = secondaryCollectorField,
                                onValueChange = { secondaryCollectorField = it },
                                label = { Text("Secondary HA Collector URL (demo-headscale failover)", style = MaterialTheme.typography.labelSmall) },
                                placeholder = { Text("http://100.64.99.1:8787/snapshot") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = ntfyField,
                                onValueChange = { ntfyField = it },
                                label = { Text("Self-Hosted Tailnet ntfy Topic URL (sub-second pre-triage)", style = MaterialTheme.typography.labelSmall) },
                                placeholder = { Text("http://100.64.99.3:8090/fleet-alerts") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = headscaleUrlField,
                                onValueChange = { headscaleUrlField = it },
                                label = { Text("Headscale REST API URL (optional)", style = MaterialTheme.typography.labelSmall) },
                                placeholder = { Text("http://100.64.99.3:8080") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Tier-0 Autonomous SRE Self-Healing", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                    Text("Auto-restart crashed AI/search daemons (ollama, llama-server, searxng) & verify recovery.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked = sreAutoHeal, onCheckedChange = { on -> scope.launch { prefs.setSreAutoHealTier0(on) } })
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("On-Demand GPU Wake-on-LAN", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                    Text("Auto-wake sleeping GPU rigs (W5500+RX470 / GTX 1080 Ti) via Tailnet jump SBC on heavy queries.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked = autoWakeGpus, onCheckedChange = { on -> scope.launch { prefs.setAutoWakeGpuRoutes(on) } })
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            prefs.setOverseerCollectorUrl(collectorField)
                                            prefs.setOverseerSecondaryCollectorUrl(secondaryCollectorField)
                                            prefs.setOverseerNtfyUrl(ntfyField)
                                            prefs.setHeadscaleApiUrl(headscaleUrlField)
                                            overseerActionStatus = "✓ Saved Collector 2.0 HA, ntfy & Headscale endpoints"
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Save Endpoints", style = MaterialTheme.typography.labelSmall)
                                }
                                Button(
                                    onClick = {
                                        com.chirasu.mimiai.crypto.BiometricGate.authenticate(
                                            context = context,
                                            title = "Provision Full-Root Overseer",
                                            subtitle = "Deploy 90-mimi-overseer across keyed Linux nodes",
                                            onSuccess = {
                                                overseerActionStatus = "Provisioning Full-Root Overseer across Constellation…"
                                                scope.launch {
                                                    overseerActionStatus = com.chirasu.mimiai.agent.AutonomousSreEngine.provisionFullRootAcrossFleet(context).lines().firstOrNull().orEmpty()
                                                }
                                            },
                                        )
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Unlock Fleet Root", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            if (overseerActionStatus.isNotBlank()) {
                                Text(overseerActionStatus, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }

            // ═══════════════════════ 1. TAILNET & NETWORK ═══════════════════════
            SectionHeader("NETWORK & TAILNET")
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val dotColor = when (tailnetStatus.state) {
                        TailnetState.CONNECTED_VPN, TailnetState.REACHABLE_DIRECT -> StatusGreen
                        TailnetState.UNKNOWN_UNPROBED -> StatusAmber
                        TailnetState.DISCONNECTED -> StatusRed
                    }
                    val headline = when (tailnetStatus.state) {
                        TailnetState.CONNECTED_VPN -> "Tailnet Connected"
                        TailnetState.REACHABLE_DIRECT -> "Tailnet Reachable (Direct Route)"
                        TailnetState.UNKNOWN_UNPROBED -> "Tailnet Unverified"
                        TailnetState.DISCONNECTED -> "Tailnet Disconnected"
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(11.dp).clip(CircleShape).background(dotColor))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(headline, fontWeight = FontWeight.Bold)
                            Text(
                                tailnetStatus.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !verifyingTailnet,
                            onClick = {
                                verifyingTailnet = true
                                tailnetCheckNote = "Probing Tailnet & refreshing AI routes…"
                                scope.launch {
                                    val routeTargets = routes
                                        .filter { it.isEnabled && TailnetGuard.isTailnetHost(it.host) && it.port > 0 }
                                        .map { it.host to it.port }
                                    val st = TailnetGuard.probeReachability(context, routeTargets)
                                    runCatching { AppGraph.routeMonitor.checkAll(force = true) }
                                    val onlineTailRoutes = routes.count {
                                        it.isEnabled &&
                                            TailnetGuard.isTailnetHost(it.host) &&
                                            AppGraph.routeMonitor.statuses.value[it.id] == RouteMonitor.Status.ONLINE
                                    }
                                    tailnetCheckNote = if (st.isConnectedOrReachable) {
                                        "✓ ${st.detail} • $onlineTailRoutes remote AI route(s) online"
                                    } else {
                                        "✕ ${st.detail}"
                                    }
                                    verifyingTailnet = false
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            if (verifyingTailnet) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            } else {
                                Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(if (verifyingTailnet) "Verifying…" else "Verify Tailnet")
                        }
                        if (tailscaleLaunchIntent != null) {
                            OutlinedButton(
                                onClick = { runCatching { context.startActivity(tailscaleLaunchIntent) } },
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Tailscale")
                            }
                        }
                    }

                    OutlinedButton(
                        enabled = !syncingTailnet,
                        onClick = {
                            syncingTailnet = true
                            tailnetCheckNote = "Syncing Headscale / Tailnet peer roster over SSH…"
                            scope.launch {
                                val res = TailnetAutoSync.syncViaSsh(context)
                                tailnetCheckNote = if (res.ok) "✓ ${res.toSummary()}" else "✕ ${res.toSummary()}"
                                syncingTailnet = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (syncingTailnet) {
                            CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.Sync, null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(if (syncingTailnet) "Syncing Tailnet Roster…" else "Auto-Sync Fleet IPs from Headscale")
                    }

                    if (tailnetCheckNote.isNotBlank()) {
                        Text(
                            tailnetCheckNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (tailnetCheckNote.startsWith("✓")) StatusGreen else StatusAmber,
                        )
                    }

                    HorizontalDivider()

                    // PQC HTTP Transport Wrapping right where network routing lives
                    Column {
                        Text("Tailnet HTTP Encryption (PQC SSH Wrap)", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            when (pqcWrapMode) {
                                "OFF" -> "Off: Direct Tailscale WireGuard HTTP (fastest, zero SSH overhead)."
                                "STRICT" -> "Strict: Blocks Tailnet HTTP unless a Hybrid-PQC SSH tunnel succeeds."
                                else -> "Auto: Wraps HTTP via PQC SSH on keyed hosts; uses direct WireGuard otherwise."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf("OFF" to "Off (Direct)", "AUTO" to "Auto", "STRICT" to "Strict PQC").forEach { (mode, label) ->
                                FilterChip(
                                    selected = pqcWrapMode == mode,
                                    onClick = {
                                        scope.launch {
                                            prefs.setPqcWrapMode(mode)
                                            runCatching { AppGraph.routeMonitor.checkAll() }
                                        }
                                    },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }

                    HorizontalDivider()

                    // Direct shortcut to Fleet Control Plane
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { nav.navigate(Destinations.CONSTELLATION) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Lan, null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text("Constellation Fleet & SSH Keys", fontWeight = FontWeight.SemiBold)
                            val keyedCount = keyedNodes.count { k -> fleetNodes.any { it.hostname == k } }
                            Text(
                                "${fleetNodes.size} Linux nodes • $keyedCount passwordless • PQC Sudo Vault",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(Icons.Rounded.ChevronRight, null)
                    }
                }
            }

            // ═══════════════════════ 2. AI BACKENDS & MODELS ═══════════════════════
            SectionHeader("AI BACKENDS & MODELS")
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val enabledRoutes = routes.filter { it.isEnabled }
                    val onlineRoutes = enabledRoutes.filter { statuses[it.id] == RouteMonitor.Status.ONLINE }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { nav.navigate(Destinations.ROUTES) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Hub, null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text("AI Inference Routes", fontWeight = FontWeight.Bold)
                            Text(
                                "${onlineRoutes.size} of ${enabledRoutes.size} enabled backends online — tap to edit or test",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(Icons.Rounded.ChevronRight, null)
                    }

                    if (enabledRoutes.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            enabledRoutes.forEach { route ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    tonalElevation = 3.dp,
                                    modifier = Modifier.clickable {
                                        if (route.backendType == "AUTO" || route.backendType == "SMART_AUTO") nav.navigate(Destinations.ROUTES)
                                        else nav.navigate(Destinations.route(route.id))
                                    },
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        PulseDot(statuses[route.id])
                                        Spacer(Modifier.width(6.dp))
                                        Text(route.displayName, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    SettingsToggleRow(
                        title = "Auto-failover",
                        subtitle = "Automatically use another online route when a character's preferred server is offline.",
                        checked = autoFailover,
                        onCheckedChange = { scope.launch { prefs.setAutoFailover(it) } },
                    )

                    HorizontalDivider()

                    // Collapsible On-Device GGUF Manager
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandGguf = !expandGguf }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Memory, null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text("On-Device Offline Models (.gguf)", fontWeight = FontWeight.SemiBold)
                            val sub = when {
                                installedGguf.isEmpty() -> "No local .gguf downloaded yet — tap to download offline weights"
                                ggufEngine.state == com.chirasu.mimiai.network.LocalGgufManager.EngineState.RUNNING ->
                                    "${installedGguf.size} installed • Active in RAM (${ggufEngine.activeModel})"
                                else -> "${installedGguf.size} model(s) installed on phone storage"
                            }
                            Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(if (expandGguf) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }

                    AnimatedVisibility(expandGguf) {
                        Box(Modifier.padding(top = 6.dp)) {
                            LocalGgufHubCard()
                        }
                    }
                }
            }

            // ═══════════════════════ 3. CAPABILITIES ═══════════════════════
            SectionHeader("CAPABILITIES (VOICE, VISION & SEARCH)")

            // --- 3A. Voice & Speech ---
            val ttsEngine by prefs.ttsEngine.collectAsStateWithLifecycle(initialValue = null)
            val autoSpeak by prefs.autoSpeak.collectAsStateWithLifecycle(initialValue = false)
            val sttOnDevice by prefs.sttOnDevice.collectAsStateWithLifecycle(initialValue = true)
            val geminiVoiceEnabled by prefs.geminiVoiceEnabled.collectAsStateWithLifecycle(initialValue = false)
            val voiceSummary = buildString {
                append(if (autoSpeak) "Auto-speak ON" else "Auto-speak OFF")
                append(" • ")
                append(if (sttOnDevice) "On-device STT" else "System STT")
                if (geminiVoiceEnabled) append(" • Cloud Gemini Voice")
            }

            ExpandableSettingsCard(
                icon = Icons.Rounded.RecordVoiceOver,
                title = "Voice & Speech",
                summary = voiceSummary,
                expanded = expandVoice,
                onToggle = { expandVoice = !expandVoice },
            ) {
                VoiceSettingsContent()
            }

            // --- 3B. Image Understanding (Vision) ---
            val visionEnabled by prefs.visionEnabled.collectAsStateWithLifecycle(initialValue = true)
            val visionRouteId by prefs.visionRouteId.collectAsStateWithLifecycle(initialValue = null)
            val visionModel by prefs.visionModel.collectAsStateWithLifecycle(initialValue = "")
            val visionCapable = routes.filter { it.canSee }
            val chosenVision = visionCapable.firstOrNull { it.id == visionRouteId } ?: visionCapable.firstOrNull()
            val visionSummary = if (!visionEnabled) "Disabled"
            else "${chosenVision?.displayName ?: "No node"} • ${visionModel.ifBlank { "default" }}"

            ExpandableSettingsCard(
                icon = Icons.Rounded.Visibility,
                title = "Image Understanding (Vision)",
                summary = visionSummary,
                expanded = expandVision,
                onToggle = { expandVision = !expandVision },
            ) {
                VisionSettingsContent(
                    visionEnabled = visionEnabled,
                    visionCapable = visionCapable,
                    chosenVision = chosenVision,
                    visionModel = visionModel,
                    statuses = statuses,
                )
            }

            // --- 3C. Web Search (SearXNG) ---
            val searchUrl by prefs.searchUrl.collectAsStateWithLifecycle(initialValue = "")
            val searchMax by prefs.searchMaxResults.collectAsStateWithLifecycle(initialValue = 5)
            val searchSummary = if (searchUrl.isBlank()) "Disabled"
            else "$searchUrl • $searchMax results"

            ExpandableSettingsCard(
                icon = Icons.Rounded.Public,
                title = "Web Search (SearXNG)",
                summary = searchSummary,
                expanded = expandSearch,
                onToggle = { expandSearch = !expandSearch },
            ) {
                SearchSettingsContent(searchUrl = searchUrl, searchMax = searchMax)
            }

            // ═══════════════════════ 4. CHAT, MEMORY & NOTIFICATIONS ═══════════════════════
            SectionHeader("CHAT, MEMORY & NOTIFICATIONS")
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Notifications, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text("Behavior & Alerts", fontWeight = FontWeight.Bold)
                    }
                    SettingsToggleRow(
                        title = "Auto-save explicit memories",
                        subtitle = "Phrases like “remember that…” or “from now on…” save to the active character.",
                        checked = autoMemory,
                        onCheckedChange = { scope.launch { prefs.setAutoMemory(it) } },
                    )
                    HorizontalDivider()
                    SettingsToggleRow(
                        title = "Background reply notifications",
                        subtitle = "Notify when a character finishes replying while Mimi-AI is in the background.",
                        checked = notify,
                        onCheckedChange = { scope.launch { prefs.setNotifyReplies(it) } },
                    )
                    if (notify) {
                        SettingsToggleRow(
                            title = "Show reply preview on lock screen",
                            subtitle = "Include a short excerpt of the message in the notification.",
                            checked = preview,
                            onCheckedChange = { scope.launch { prefs.setNotificationPreview(it) } },
                        )
                    }
                }
            }

            // ═══════════════════════ 5. BACKUP & ADVANCED ═══════════════════════
            SectionHeader("BACKUP & ADVANCED")
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Backup, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text("Backup & Restore", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "Export or restore characters, modes, memories, chat history, routes, and custom avatars.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { exportLauncher.launch("Mimi-AI-backup.zip") },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.Backup, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Export")
                        }
                        OutlinedButton(
                            onClick = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.Restore, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Import")
                        }
                    }
                    if (backupStatus.isNotBlank()) {
                        Text(backupStatus, style = MaterialTheme.typography.labelSmall)
                    }

                    HorizontalDivider()

                    // Cross-Device Encrypted Sync (S25 Ultra <-> Pixel) over Hybrid-PQC Tailnet SSH
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandTailnetSync = !expandTailnetSync }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Sync, null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text("Cross-Device Tailnet Sync (AES-256-GCM)", fontWeight = FontWeight.SemiBold)
                            Text(
                                lastSyncSummary.ifBlank { "Sync chats, characters & memories between phones via $syncHost" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(if (expandTailnetSync) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }

                    AnimatedVisibility(expandTailnetSync) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                            Text(
                                "Encrypts your snapshot client-side with AES-256-GCM before uploading ~/.mimi-ai/mimi-sync.enc over Hybrid-PQC SSH. Never uploads SSH passwords or the PQC Sudo Vault.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            val targetNode = fleetNodes.firstOrNull { it.hostname == syncHost } ?: fleetNodes.first()
                            Box {
                                OutlinedButton(
                                    onClick = { syncHostMenu = true },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Sync Host: ${targetNode.hostname} (${targetNode.ip})")
                                }
                                DropdownMenu(expanded = syncHostMenu, onDismissRequest = { syncHostMenu = false }) {
                                    fleetNodes.forEach { n ->
                                        DropdownMenuItem(
                                            text = { Text("${n.hostname} (${n.ip}) — ${n.personaLabel.ifBlank { "Linux" }}") },
                                            onClick = {
                                                syncHostMenu = false
                                                remoteMeta = null
                                                confirmPull = false
                                                scope.launch { prefs.setSyncHost(n.hostname) }
                                            },
                                        )
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = syncPassField,
                                onValueChange = {
                                    syncPassField = it
                                    confirmPull = false
                                },
                                label = { Text("Sync Passphrase (min 6 chars)") },
                                singleLine = true,
                                visualTransformation = if (syncPassVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { syncPassVisible = !syncPassVisible }) {
                                        Icon(
                                            if (syncPassVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            contentDescription = "Toggle passphrase visibility",
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )

                            OutlinedButton(
                                enabled = !syncBusy,
                                onClick = {
                                    syncBusy = true
                                    syncStatus = "Checking ${targetNode.hostname}…"
                                    scope.launch {
                                        runCatching { TailnetSyncManager.checkRemote(context, targetNode) }
                                            .onSuccess { meta ->
                                                remoteMeta = meta
                                                syncStatus = if (meta != null) {
                                                    "✓ Remote snapshot: ${meta.sourceDevice} • ${meta.formatTimestamp()} • ${meta.formatSize()}"
                                                } else {
                                                    "No snapshot stored on ${targetNode.hostname} yet."
                                                }
                                            }
                                            .onFailure { syncStatus = "✕ Check failed: ${it.message}" }
                                        syncBusy = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Check Remote Snapshot")
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !syncBusy && syncPassField.length >= 6,
                                    onClick = {
                                        syncBusy = true
                                        confirmPull = false
                                        syncStatus = "Encrypting & pushing to ${targetNode.hostname}…"
                                        scope.launch {
                                            prefs.setSyncPassphrase(syncPassField)
                                            runCatching { TailnetSyncManager.pushToHost(context, targetNode, syncPassField) }
                                                .onSuccess { meta ->
                                                    remoteMeta = meta
                                                    syncStatus = "✓ Pushed ${meta.formatSize()} encrypted snapshot to ${targetNode.hostname}"
                                                }
                                                .onFailure { syncStatus = "✕ Push failed: ${it.message}" }
                                            syncBusy = false
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    if (syncBusy) {
                                        CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                                    } else {
                                        Icon(Icons.Rounded.CloudUpload, null, modifier = Modifier.size(16.dp))
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    Text("Push")
                                }
                                OutlinedButton(
                                    enabled = !syncBusy && syncPassField.length >= 6,
                                    onClick = {
                                        if (!confirmPull) {
                                            confirmPull = true
                                            syncStatus = "Tap Pull again to overwrite local chats & settings with ${targetNode.hostname}'s encrypted snapshot."
                                            return@OutlinedButton
                                        }
                                        confirmPull = false
                                        syncBusy = true
                                        syncStatus = "Downloading & decrypting from ${targetNode.hostname}…"
                                        scope.launch {
                                            prefs.setSyncPassphrase(syncPassField)
                                            runCatching { TailnetSyncManager.pullFromHost(context, targetNode, syncPassField) }
                                                .onSuccess { meta ->
                                                    remoteMeta = meta
                                                    syncStatus = "✓ Restored snapshot from ${meta?.sourceDevice ?: targetNode.hostname}"
                                                }
                                                .onFailure { syncStatus = "✕ Pull failed: ${it.message}" }
                                            syncBusy = false
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.CloudDownload, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (confirmPull) "Confirm Pull" else "Pull")
                                }
                            }

                            if (syncStatus.isNotBlank()) {
                                Text(
                                    syncStatus,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when {
                                        syncStatus.startsWith("✓") -> StatusGreen
                                        syncStatus.startsWith("✕") -> StatusRed
                                        else -> StatusAmber
                                    },
                                )
                            }
                        }
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandAdvanced = !expandAdvanced }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.DeveloperMode, null, tint = MaterialTheme.colorScheme.tertiary)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text("Advanced & Troubleshooting", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Prompt override & connection pool reset",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(if (expandAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    }

                    AnimatedVisibility(expandAdvanced) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 6.dp)) {
                            SettingsToggleRow(
                                title = "Unlock built-in prompt editing (debug)",
                                subtitle = "Allows editing protected core prompts for Mimi, Yui, and Aoi (with Reset to default).",
                                checked = promptOverride,
                                onCheckedChange = { scope.launch { prefs.setPromptOverride(it) } },
                            )
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            AppGraph.pqcTunnels.invalidateAll()
                                            FleetSshPool.invalidateAll()
                                        }
                                        runCatching { AppGraph.routeMonitor.checkAll() }
                                        advancedNotice = "✓ Reset SSH sessions, PQC tunnels, and refreshed all routes."
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Reset SSH Pool & Re-check All Routes")
                            }
                            if (advancedNotice.isNotBlank()) {
                                Text(advancedNotice, style = MaterialTheme.typography.labelSmall, color = StatusGreen)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun VoiceSettingsContent() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = AppGraph.preferences

    val ttsEngine by prefs.ttsEngine.collectAsStateWithLifecycle(initialValue = null)
    val autoSpeak by prefs.autoSpeak.collectAsStateWithLifecycle(initialValue = false)
    val sttOnDevice by prefs.sttOnDevice.collectAsStateWithLifecycle(initialValue = true)
    val engines by SpeechOutput.engines.collectAsStateWithLifecycle()
    val onboardVoices by SpeechOutput.voices.collectAsStateWithLifecycle()
    val savedOnboardVoice by prefs.onboardVoiceName.collectAsStateWithLifecycle(initialValue = null)

    var engineMenu by remember { mutableStateOf(false) }
    var onboardVoiceMenu by remember { mutableStateOf(false) }
    var modelInstalled by remember { mutableStateOf<Boolean?>(null) }
    var modelDownloadStatus by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(sttOnDevice) {
        if (sttOnDevice) {
            SpeechInput.checkOnDeviceModelSupport(context) { installed, _ -> modelInstalled = installed }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SettingsToggleRow(
            title = "Read replies aloud automatically",
            subtitle = "Speaks each sentence as it streams in.",
            checked = autoSpeak,
            onCheckedChange = { scope.launch { prefs.setAutoSpeak(it) } },
        )

        SettingsToggleRow(
            title = "On-device speech recognition",
            subtitle = "Keeps microphone dictation local on ${DevicePlatform.deviceShortName}.",
            checked = sttOnDevice,
            onCheckedChange = { scope.launch { prefs.setSttOnDevice(it) } },
        )

        if (sttOnDevice && modelInstalled == false) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    modelDownloadStatus ?: "On-device speech pack not downloaded yet.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        SpeechInput.triggerModelDownload(context) { status ->
                            modelDownloadStatus = status
                            if (status.contains("ready", ignoreCase = true)) modelInstalled = true
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text("Download", style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        HorizontalDivider()

        Text("On-Device TTS Engine & Default Voice", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { engineMenu = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(engines.firstOrNull { it.second == ttsEngine }?.first ?: "System default TTS", maxLines = 1)
                }
                DropdownMenu(expanded = engineMenu, onDismissRequest = { engineMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("System default") },
                        onClick = {
                            engineMenu = false
                            scope.launch {
                                prefs.setTtsEngine(null)
                                SpeechOutput.init(context, null)
                            }
                        },
                    )
                    engines.forEach { (label, pkg) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = {
                                engineMenu = false
                                scope.launch {
                                    prefs.setTtsEngine(pkg)
                                    SpeechOutput.init(context, pkg)
                                }
                            },
                        )
                    }
                }
            }
        }

        val selectedOnboard = onboardVoices.firstOrNull { it.name == savedOnboardVoice }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { onboardVoiceMenu = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(selectedOnboard?.label ?: "System default voice", maxLines = 1)
                }
                DropdownMenu(expanded = onboardVoiceMenu, onDismissRequest = { onboardVoiceMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("System default voice") },
                        onClick = {
                            onboardVoiceMenu = false
                            scope.launch { prefs.setOnboardVoiceName(null) }
                        },
                    )
                    onboardVoices.forEach { v ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(v.label)
                                    Text(v.detail, style = MaterialTheme.typography.labelSmall)
                                }
                            },
                            onClick = {
                                onboardVoiceMenu = false
                                scope.launch { prefs.setOnboardVoiceName(v.name) }
                            },
                        )
                    }
                }
            }
            Button(
                onClick = {
                    SpeechOutput.speakOnDevice(
                        "Hello! This is your ${DevicePlatform.deviceShortName} on-device voice.",
                        savedOnboardVoice,
                        -1L,
                        flush = true,
                    )
                },
            ) {
                Text("Preview")
            }
        }

        HorizontalDivider()

        // Per-Character Multi-Voice Profiles + Self-Hosted Tailnet LAN Neural TTS
        val perCharVoices by prefs.perCharacterVoices.collectAsStateWithLifecycle(initialValue = true)
        val lanTtsEnabled by prefs.lanTtsEnabled.collectAsStateWithLifecycle(initialValue = false)
        val lanTtsUrl by prefs.lanTtsUrl.collectAsStateWithLifecycle(initialValue = "")
        val lanTtsModel by prefs.lanTtsModel.collectAsStateWithLifecycle(initialValue = "kokoro")
        var lanUrlField by remember(lanTtsUrl) { mutableStateOf(lanTtsUrl) }
        var lanModelField by remember(lanTtsModel) { mutableStateOf(lanTtsModel) }
        var lanTestStatus by remember { mutableStateOf<String?>(null) }

        SettingsToggleRow(
            title = "Distinct Per-Character Voices (53-Character Roster)",
            subtitle = "Automatically gives Mimi, Tessa, Rena, Gorō, Neptonius, and every Bridge speaker their own voice, accent, pitch, and cadence.",
            checked = perCharVoices,
            onCheckedChange = { scope.launch { prefs.setPerCharacterVoices(it) } },
        )

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = {
                    SpeechOutput.speak(
                        "All systems online, Senpai! Ready on the Overseer Bridge.",
                        voiceName = null,
                        messageId = -10L,
                        flush = true,
                        characterId = BuiltIns.CHARACTER_MIMI,
                    )
                },
                modifier = Modifier.weight(1f),
            ) { Text("Mimi", style = MaterialTheme.typography.labelSmall) }
            OutlinedButton(
                onClick = {
                    SpeechOutput.speak(
                        "Not enough certainty. Hand it here, let's measure what answers.",
                        voiceName = null,
                        messageId = -11L,
                        flush = true,
                        characterId = BuiltIns.CHARACTER_TESSA,
                    )
                },
                modifier = Modifier.weight(1f),
            ) { Text("Tessa", style = MaterialTheme.typography.labelSmall) }
            OutlinedButton(
                onClick = {
                    SpeechOutput.speak(
                        "Delta logged. Zero anomalies across the shadow perimeter.",
                        voiceName = null,
                        messageId = -12L,
                        flush = true,
                        characterId = "chirasu_rena",
                    )
                },
                modifier = Modifier.weight(1f),
            ) { Text("Rena", style = MaterialTheme.typography.labelSmall) }
            OutlinedButton(
                onClick = {
                    SpeechOutput.speak(
                        "Haha! Storm sensors are roaring at full strength, Aniki!",
                        voiceName = null,
                        messageId = -13L,
                        flush = true,
                        characterId = "chirasu_goro",
                    )
                },
                modifier = Modifier.weight(1f),
            ) { Text("Gorō", style = MaterialTheme.typography.labelSmall) }
        }

        SettingsToggleRow(
            title = "Tailnet LAN Neural TTS (Kokoro / Piper / Speaches)",
            subtitle = "Routes speech to an OpenAI-compatible /v1/audio/speech server on your Tailnet (PQC-wrapped) with seamless on-device fallback.",
            checked = lanTtsEnabled,
            onCheckedChange = { scope.launch { prefs.setLanTtsEnabled(it) } },
        )

        if (lanTtsEnabled) {
            OutlinedTextField(
                value = lanUrlField,
                onValueChange = { lanUrlField = it },
                label = { Text("LAN TTS Server URL") },
                placeholder = { Text("http://100.64.99.26:8880") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = lanModelField,
                    onValueChange = { lanModelField = it },
                    label = { Text("Model ID") },
                    placeholder = { Text("kokoro") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        scope.launch {
                            prefs.setLanTtsUrl(lanUrlField)
                            prefs.setLanTtsModel(lanModelField)
                            lanTestStatus = "Testing LAN TTS…"
                            val blob = com.chirasu.mimiai.network.LanNeuralTtsClient.synthesize(
                                baseUrl = lanUrlField,
                                text = "Tailnet neural voice link verified on CHIRASU.",
                                voice = "bf_emma",
                                model = lanModelField,
                            )
                            if (blob != null) {
                                lanTestStatus = "✓ Connected (${blob.bytes.size / 1024} KB ${blob.extension})"
                                com.chirasu.mimiai.network.LanNeuralTtsClient.playAudio(context, blob)
                            } else {
                                lanTestStatus = "✕ Unreachable — will auto-fallback to on-device voice"
                            }
                        }
                    }
                ) { Text("Save & Test") }
            }
            if (!lanTestStatus.isNullOrBlank()) {
                Text(
                    lanTestStatus!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (lanTestStatus!!.startsWith("✓")) StatusGreen else StatusAmber,
                )
            }
        }

        HorizontalDivider()

        // Optional Cloud Gemini Voice
        val geminiVoiceEnabled by prefs.geminiVoiceEnabled.collectAsStateWithLifecycle(initialValue = false)
        val geminiApiKey by prefs.geminiApiKey.collectAsStateWithLifecycle(initialValue = "")
        val geminiVoiceName by prefs.geminiVoiceName.collectAsStateWithLifecycle(initialValue = "Aoede")
        var apiKeyInput by remember(geminiApiKey) { mutableStateOf(geminiApiKey) }
        var voiceMenuExpanded by remember { mutableStateOf(false) }
        var voiceTestStatus by remember { mutableStateOf<String?>(null) }
        var testingVoice by remember { mutableStateOf(false) }
        val geminiVoiceOptions = listOf("Aoede", "Kore", "Puck", "Fenrir", "Charon", "Zephyr", "Leda")

        SettingsToggleRow(
            title = "Optional Cloud Gemini Neural Voice",
            subtitle = "Uses Gemini neural TTS when online and falls back to on-device TTS offline.",
            checked = geminiVoiceEnabled,
            onCheckedChange = { scope.launch { prefs.setGeminiVoiceEnabled(it) } },
        )

        if (geminiVoiceEnabled) {
            OutlinedTextField(
                value = apiKeyInput,
                onValueChange = { apiKeyInput = it },
                label = { Text("Gemini API Key") },
                placeholder = { Text("AIzaSy…") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { voiceMenuExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Voice: $geminiVoiceName")
                    }
                    DropdownMenu(expanded = voiceMenuExpanded, onDismissRequest = { voiceMenuExpanded = false }) {
                        geminiVoiceOptions.forEach { vName ->
                            DropdownMenuItem(
                                text = { Text(vName) },
                                onClick = {
                                    voiceMenuExpanded = false
                                    scope.launch { prefs.setGeminiVoiceName(vName) }
                                },
                            )
                        }
                    }
                }
                Button(
                    enabled = !testingVoice,
                    onClick = {
                        testingVoice = true
                        voiceTestStatus = "Saving key & testing voice…"
                        scope.launch {
                            val cleanKey = apiKeyInput.trim()
                            prefs.setGeminiApiKey(cleanKey)
                            val (_, msg) = com.chirasu.mimiai.network.GeminiVoiceClient.testVoice(
                                context,
                                cleanKey,
                                geminiVoiceName,
                            )
                            testingVoice = false
                            voiceTestStatus = msg
                        }
                    },
                ) {
                    Text(if (testingVoice) "Testing…" else "Save & Test")
                }
            }
            if (voiceTestStatus != null) {
                Text(
                    text = voiceTestStatus!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (voiceTestStatus!!.startsWith("✓")) StatusGreen else MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun VisionSettingsContent(
    visionEnabled: Boolean,
    visionCapable: List<com.chirasu.mimiai.data.RouteEntity>,
    chosenVision: com.chirasu.mimiai.data.RouteEntity?,
    visionModel: String,
    statuses: Map<String, RouteMonitor.Status>,
) {
    val scope = rememberCoroutineScope()
    val prefs = AppGraph.preferences
    var visionModelField by remember(visionModel) { mutableStateOf(visionModel) }
    var visionMenu by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var catalog by remember { mutableStateOf<List<VisionClient.VisionModel>>(emptyList()) }
    var visionDiag by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SettingsToggleRow(
            title = "Enable image attachments in chat",
            subtitle = "Describes attached photos via your chosen vision node so characters can react to them.",
            checked = visionEnabled,
            onCheckedChange = { scope.launch { prefs.setVisionEnabled(it) } },
        )

        if (visionEnabled) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Vision node:", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                Box(Modifier.weight(1f)) {
                    OutlinedButton(onClick = { visionMenu = true }, modifier = Modifier.fillMaxWidth()) {
                        PulseDot(statuses[chosenVision?.id])
                        Spacer(Modifier.width(8.dp))
                        Text(chosenVision?.displayName ?: "Select node", maxLines = 1)
                    }
                    DropdownMenu(expanded = visionMenu, onDismissRequest = { visionMenu = false }) {
                        visionCapable.forEach { r ->
                            val label = if (r.backendType == "ONBOARD") {
                                "${r.displayName} (On-device ${DevicePlatform.npuShortName})"
                            } else {
                                "${r.displayName} (${r.host}:${r.port})"
                            }
                            DropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        PulseDot(statuses[r.id])
                                        Spacer(Modifier.width(8.dp))
                                        Text(label)
                                    }
                                },
                                onClick = {
                                    visionMenu = false
                                    catalog = emptyList()
                                    scope.launch {
                                        prefs.setVisionRouteId(r.id)
                                        if (r.backendType == "ONBOARD") {
                                            prefs.setVisionModel("gemini-nano")
                                            visionModelField = "gemini-nano"
                                        } else if (visionModelField == "gemini-nano") {
                                            prefs.setVisionModel(r.model)
                                            visionModelField = r.model
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            if (chosenVision?.backendType != "ONBOARD") {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = visionModelField,
                        onValueChange = { visionModelField = it },
                        label = { Text("Vision model tag") },
                        placeholder = { Text("qwen3-vl:2b") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Box {
                        OutlinedButton(
                            onClick = {
                                modelMenu = true
                                val r = chosenVision
                                if (r != null && !scanning) {
                                    scope.launch {
                                        scanning = true
                                        catalog = runCatching { AppGraph.vision.catalog(r) }
                                            .onFailure { e -> visionDiag = "✕ Couldn't list models: ${e.message ?: "unreachable"}" }
                                            .getOrDefault(emptyList())
                                        scanning = false
                                    }
                                }
                            },
                        ) {
                            Text(if (scanning) "Scanning…" else "Pick")
                        }
                        DropdownMenu(expanded = modelMenu, onDismissRequest = { modelMenu = false }) {
                            if (scanning) {
                                DropdownMenuItem(text = { Text("Querying node models…") }, onClick = {})
                            } else if (catalog.isEmpty()) {
                                DropdownMenuItem(text = { Text("No models found — check node reachability") }, onClick = { modelMenu = false })
                            }
                            catalog.forEach { m ->
                                DropdownMenuItem(
                                    enabled = m.supportsVision,
                                    text = {
                                        Column {
                                            Text(m.name, fontWeight = if (m.name == visionModelField) FontWeight.Bold else FontWeight.Normal)
                                            Text(
                                                if (m.supportsVision) "Vision capable${m.parameterSize?.let { " • $it" }.orEmpty()}"
                                                else "Text only",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (m.supportsVision) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    },
                                    onClick = {
                                        modelMenu = false
                                        visionModelField = m.name
                                        scope.launch {
                                            prefs.setVisionModel(m.name)
                                            visionDiag = "✓ Vision model set to ${m.name}"
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            Button(
                onClick = {
                    scope.launch {
                        val r = chosenVision
                        if (r == null) {
                            visionDiag = "Pick a vision node first."
                        } else {
                            if (r.backendType != "ONBOARD" && visionModelField.isNotBlank()) {
                                prefs.setVisionModel(visionModelField.trim())
                            }
                            prefs.setVisionRouteId(r.id)
                            visionDiag = "Saving & testing ${r.displayName}…"
                            val health = AppGraph.routeMonitor.checkOne(r.id)
                            visionDiag = if (!health.reachable) {
                                "✕ Unreachable: ${health.detail}"
                            } else {
                                buildString {
                                    append("✓ Reachable")
                                    health.latencyMs?.let { append(" • ${it}ms") }
                                    if (health.models.isNotEmpty()) {
                                        append(" • models: ${health.models.joinToString(", ")}")
                                    }
                                }
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Save & Test Vision Node")
            }

            if (visionDiag.isNotBlank()) {
                Text(
                    visionDiag,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (visionDiag.startsWith("✓")) StatusGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SearchSettingsContent(searchUrl: String, searchMax: Int) {
    val scope = rememberCoroutineScope()
    val prefs = AppGraph.preferences
    var searchField by remember(searchUrl) { mutableStateOf(searchUrl) }
    var searchDiag by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Self-hosted SearXNG endpoint on your Tailnet. Toggle search anytime in chat using the 🔍 chip.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = searchField,
            onValueChange = { searchField = it },
            label = { Text("SearXNG URL") },
            placeholder = { Text("http://100.64.99.27:8888") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    scope.launch {
                        val clean = searchField.trim()
                        prefs.setSearchUrl(clean)
                        if (clean.isBlank()) {
                            searchDiag = "Web search disabled."
                        } else {
                            searchDiag = "Saving & testing…"
                            searchDiag = AppGraph.search.test(clean)
                        }
                    }
                },
                modifier = Modifier.weight(1f),
            ) {
                Text("Save & Test")
            }
            if (searchField.isNotBlank()) {
                TextButton(
                    onClick = {
                        searchField = ""
                        scope.launch {
                            prefs.setSearchUrl("")
                            searchDiag = "Web search disabled."
                        }
                    },
                ) {
                    Text("Disable")
                }
            }
        }
        if (searchDiag.isNotBlank()) {
            Text(
                searchDiag,
                style = MaterialTheme.typography.labelSmall,
                color = if (searchDiag.startsWith("✓")) StatusGreen else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column {
            Text(
                "Results per search: $searchMax",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Slider(
                value = searchMax.toFloat(),
                onValueChange = { scope.launch { prefs.setSearchMaxResults(it.toInt()) } },
                valueRange = 2f..10f,
                steps = 7,
            )
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 4.dp),
    )
}

@Composable
private fun ExpandableSettingsCard(
    icon: ImageVector,
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text(title, fontWeight = FontWeight.Bold)
                    Text(
                        summary,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
            }
            AnimatedVisibility(expanded) {
                Column(Modifier.padding(top = 12.dp)) {
                    HorizontalDivider(Modifier.padding(bottom = 12.dp))
                    content()
                }
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
