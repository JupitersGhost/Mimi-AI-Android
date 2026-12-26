package com.chirasu.mimiai.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.RouteEntity
import com.chirasu.mimiai.network.TailnetGuard
import com.chirasu.mimiai.ui.components.LocalGgufHubCard
import com.chirasu.mimiai.util.DevicePlatform
import kotlinx.coroutines.launch
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RouteEditorScreen(nav: NavHostController, routeIdArg: String) {
    val isNew = routeIdArg == "new"
    val id = remember(routeIdArg) { if (isNew) "route_${UUID.randomUUID()}" else routeIdArg }
    var loaded by remember { mutableStateOf(false) }
    var builtIn by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(true) }
    var sortOrder by remember { mutableStateOf(100) }
    var name by remember { mutableStateOf("Custom") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("11434") }
    var backend by remember { mutableStateOf("OLLAMA") }
    var model by remember { mutableStateOf("") }
    var backendMenu by remember { mutableStateOf(false) }
    var fleetHostMenu by remember { mutableStateOf(false) }
    var modelPickerMenu by remember { mutableStateOf(false) }
    var discoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var diagnostic by remember { mutableStateOf("") }
    var thinkingSupport by remember { mutableStateOf<String?>(null) }
    var capability by remember { mutableStateOf(com.chirasu.mimiai.data.RouteCapability.TEXT) }
    var contextWindow by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val detected by AppGraph.routeMonitor.details.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(id) {
        if (!isNew) {
            val route = AppGraph.db.routeDao().getById(id)
            if (route != null) {
                builtIn = route.isBuiltIn
                enabled = route.isEnabled
                sortOrder = route.sortOrder
                name = route.displayName
                host = route.host
                port = route.port.toString()
                backend = route.backendType
                model = route.model
                thinkingSupport = route.thinkingSupport
                capability = route.capability
                contextWindow = route.contextWindow
                loaded = true
            }
        } else {
            loaded = true
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isNew) "Add route" else name) },
                navigationIcon = { IconButton(onClick = { nav.navigateUp() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { inner ->
        if (!loaded) return@Scaffold
        Column(
            Modifier.fillMaxSize().padding(inner).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(name, { name = it }, label = { Text("Hardware / route name") }, modifier = Modifier.fillMaxWidth())

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Route enabled", fontWeight = FontWeight.SemiBold)
                    Text("Disabled routes are skipped by background health checks and auto-failover.", style = MaterialTheme.typography.labelSmall)
                }
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }

            if (backend == "LOCAL_GGUF") {
                Text("Context Window (${DevicePlatform.nominalRamGb}GB LPDDR5X + UFS 4.0)", fontWeight = FontWeight.Bold)
                Text(
                    AppGraph.localGguf.memoryTelemetrySummary(contextWindow, AppGraph.localGguf.resolveModelFile(model)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(selected = contextWindow == null, onClick = { contextWindow = null }, label = { Text("Auto") })
                    FilterChip(selected = contextWindow == 4096, onClick = { contextWindow = 4096 }, label = { Text("4K") })
                    FilterChip(selected = contextWindow == 8192, onClick = { contextWindow = 8192 }, label = { Text("8K") })
                    FilterChip(selected = contextWindow == 12288, onClick = { contextWindow = 12288 }, label = { Text("12K") })
                    FilterChip(selected = contextWindow == 16384, onClick = { contextWindow = 16384 }, label = { Text("16K") })
                    FilterChip(selected = contextWindow == 32768, onClick = { contextWindow = 32768 }, label = { Text("32K") })
                }
                LocalGgufHubCard(
                    selectedModelName = model,
                    onModelSelected = { model = it },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val temp = RouteEntity(id, name.ifBlank { DevicePlatform.localGgufRouteDisplayName }, "127.0.0.1", 18089, backend, model, builtIn, true, sortOrder, thinkingSupport = thinkingSupport, contextWindow = contextWindow)
                                val result = AppGraph.inferenceRouter.health(temp)
                                diagnostic = buildString {
                                    append(if (result.reachable) "✓ Ready" else "✕ Not Ready")
                                    if (result.detail.isNotBlank()) append("\n${result.detail}")
                                    if (result.models.isNotEmpty()) append("\nInstalled: ${result.models.joinToString()}")
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Check status") }
                    Button(
                        onClick = {
                            scope.launch {
                                val r = AppGraph.db.routeDao().getById(id) ?: return@launch
                                AppGraph.db.routeDao().upsert(r.copy(displayName = name.trim(), model = model.trim(), isEnabled = enabled, contextWindow = contextWindow))
                                AppGraph.routeMonitor.checkOne(id)
                                snackbar.showSnackbar("Route saved")
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Save") }
                }
                if (diagnostic.isNotBlank()) Text(diagnostic, style = MaterialTheme.typography.bodySmall)
                return@Column
            }

            if (backend == "ONBOARD") {
                Text("${DevicePlatform.npuFullName} • Gemini Nano", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                Text(
                    "Runs 100% offline and private directly on your ${DevicePlatform.deviceShortName} hardware (${DevicePlatform.npuShortName}) via Android AICore. No Tailnet IP or port required.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val temp = RouteEntity(id, name.ifBlank { DevicePlatform.onboardRouteDisplayName }, "", 0, backend, model, builtIn, true, sortOrder)
                                val result = AppGraph.inferenceRouter.health(temp)
                                diagnostic = buildString {
                                    append(if (result.reachable) "✓ Ready" else "✕ Not Ready")
                                    if (result.detail.isNotBlank()) append("\n${result.detail}")
                                    if (result.models.isNotEmpty()) append("\nModel: ${result.models.joinToString()}")
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Check status") }
                    Button(
                        onClick = {
                            scope.launch {
                                val r = AppGraph.db.routeDao().getById(id) ?: return@launch
                                AppGraph.db.routeDao().upsert(r.copy(displayName = name.trim(), isEnabled = enabled))
                                AppGraph.routeMonitor.checkOne(id)
                                snackbar.showSnackbar("Route saved")
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("Save") }
                }
                if (diagnostic.isNotBlank()) Text(diagnostic, style = MaterialTheme.typography.bodySmall)
                return@Column
            }

            // Remote Tailnet backend (OLLAMA or LLAMA_CPP)
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Backend:", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                FilterChip(
                    selected = backend == "OLLAMA",
                    onClick = {
                        backend = "OLLAMA"
                        if (port.isBlank() || port == "8080" || port == "8081") port = "11434"
                    },
                    label = { Text("Ollama") },
                )
                FilterChip(
                    selected = backend == "LLAMA_CPP",
                    onClick = {
                        backend = "LLAMA_CPP"
                        if (port.isBlank() || port == "11434") port = "8080"
                    },
                    label = { Text("llama.cpp") },
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { raw ->
                        val trimmed = raw.trim()
                        if (trimmed.contains("://") || (trimmed.count { it == ':' } == 1 && trimmed.substringAfter(':').all(Char::isDigit))) {
                            val fallbackP = port.toIntOrNull() ?: if (backend == "OLLAMA") 11434 else 8080
                            val (cleanH, cleanP) = TailnetGuard.normalizeHostAndPort(trimmed, fallbackP)
                            host = cleanH
                            port = cleanP.toString()
                        } else {
                            host = trimmed
                        }
                    },
                    label = { Text("Tailnet IP or MagicDNS host") },
                    placeholder = { Text("100.64.99.17 or demo-lab") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Box {
                    OutlinedButton(onClick = { fleetHostMenu = true }) {
                        Text("Pick host")
                    }
                    DropdownMenu(
                        expanded = fleetHostMenu,
                        onDismissRequest = { fleetHostMenu = false },
                        modifier = Modifier.heightIn(max = 360.dp),
                    ) {
                        DropdownMenuItem(
                            text = { Text("W5500 + RX 470 16GB (100.64.99.26)") },
                            onClick = {
                                fleetHostMenu = false
                                host = "100.64.99.26"
                                port = "8080"
                                if (isNew && name == "Custom") name = "W5500 + RX 470 (16GB)"
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("GTX 1080 Ti (100.64.99.24)") },
                            onClick = {
                                fleetHostMenu = false
                                host = "100.64.99.24"
                                if (isNew && name == "Custom") name = "GTX 1080 Ti"
                            },
                        )
                        FleetRegistry.ALL_NODES.forEach { n ->
                            DropdownMenuItem(
                                text = { Text("${n.hostname} (${n.ip}) — ${n.primaryResident}") },
                                onClick = {
                                    fleetHostMenu = false
                                    host = n.ip
                                    if (isNew && name == "Custom") name = n.hostname
                                },
                            )
                        }
                    }
                }
            }

            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter(Char::isDigit) },
                label = { Text("Port") },
                placeholder = { Text(if (backend == "OLLAMA") "11434" else "8080") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )

            val health = detected[id]
            val availableModels = (discoveredModels + health?.models.orEmpty()).distinct()

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Model tag / filename") },
                    placeholder = { Text(if (backend == "OLLAMA") "qwen3:8b" else "Qwen3-8B.gguf") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                if (availableModels.isNotEmpty()) {
                    Box {
                        OutlinedButton(onClick = { modelPickerMenu = true }) {
                            Text("Models (${availableModels.size})")
                        }
                        DropdownMenu(
                            expanded = modelPickerMenu,
                            onDismissRequest = { modelPickerMenu = false },
                            modifier = Modifier.heightIn(max = 320.dp),
                        ) {
                            availableModels.forEach { m ->
                                DropdownMenuItem(
                                    text = { Text(m) },
                                    onClick = {
                                        model = m
                                        modelPickerMenu = false
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Capability selector (Text, Vision, or Both)
            if (backend == "OLLAMA") {
                Text("Route capability", fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = capability == com.chirasu.mimiai.data.RouteCapability.TEXT,
                        onClick = { capability = com.chirasu.mimiai.data.RouteCapability.TEXT },
                        label = { Text("Chat text") },
                    )
                    FilterChip(
                        selected = capability == com.chirasu.mimiai.data.RouteCapability.VISION,
                        onClick = { capability = com.chirasu.mimiai.data.RouteCapability.VISION },
                        label = { Text("Vision only") },
                    )
                    FilterChip(
                        selected = capability == com.chirasu.mimiai.data.RouteCapability.BOTH,
                        onClick = { capability = com.chirasu.mimiai.data.RouteCapability.BOTH },
                        label = { Text("Chat + Vision") },
                    )
                }
            }

            val detectedLabel = when (health?.supportsThinking) {
                true -> "detected: template supports thinking"
                false -> "detected: no thinking support"
                null -> "not detected yet"
            }
            Text("Thinking / Effort support", fontWeight = FontWeight.Bold)
            Text(
                detectedLabel + (health?.contextTokens?.let { " · context $it" } ?: ""),
                style = MaterialTheme.typography.labelSmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = thinkingSupport == null,
                    onClick = { thinkingSupport = null },
                    label = { Text("Auto") },
                )
                FilterChip(
                    selected = thinkingSupport == "on",
                    onClick = { thinkingSupport = "on" },
                    label = { Text("Force on") },
                )
                FilterChip(
                    selected = thinkingSupport == "off",
                    onClick = { thinkingSupport = "off" },
                    label = { Text("Force off") },
                )
            }

            Text("Context Window (Tokens)", fontWeight = FontWeight.Bold)
            val detectedWindowLabel = health?.contextTokens?.let { "detected: $it tokens" } ?: "default: 4096 tokens"
            Text(
                "Token budget for conversation history & memory ($detectedWindowLabel).",
                style = MaterialTheme.typography.labelSmall,
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(selected = contextWindow == null, onClick = { contextWindow = null }, label = { Text("Auto") })
                FilterChip(selected = contextWindow == 4096, onClick = { contextWindow = 4096 }, label = { Text("4K") })
                FilterChip(selected = contextWindow == 8192, onClick = { contextWindow = 8192 }, label = { Text("8K") })
                FilterChip(selected = contextWindow == 16384, onClick = { contextWindow = 16384 }, label = { Text("16K") })
                FilterChip(selected = contextWindow == 32768, onClick = { contextWindow = 32768 }, label = { Text("32K") })
                FilterChip(selected = contextWindow == 65536, onClick = { contextWindow = 65536 }, label = { Text("64K") })
                FilterChip(selected = contextWindow == 131072, onClick = { contextWindow = 131072 }, label = { Text("128K") })
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val defaultP = if (backend == "OLLAMA") 11434 else 8080
                            val (cleanH, cleanP) = TailnetGuard.normalizeHostAndPort(host, port.toIntOrNull() ?: defaultP)
                            host = cleanH
                            port = cleanP.toString()
                            diagnostic = "Testing connection to $cleanH:$cleanP…"
                            val temp = RouteEntity(
                                id = id,
                                displayName = name.ifBlank { "Custom" },
                                host = cleanH,
                                port = cleanP,
                                backendType = backend,
                                model = model.trim(),
                                isBuiltIn = builtIn,
                                isEnabled = true,
                                sortOrder = sortOrder,
                                thinkingSupport = thinkingSupport,
                                capability = capability,
                                contextWindow = contextWindow,
                            )
                            val result = AppGraph.inferenceRouter.health(temp)
                            if (result.reachable && TailnetGuard.isTailnetHost(cleanH)) {
                                TailnetGuard.recordReachable("$cleanH:$cleanP")
                            }
                            if (result.models.isNotEmpty()) {
                                discoveredModels = result.models
                                if (model.isBlank()) model = result.models.first()
                            }
                            diagnostic = buildString {
                                append(if (result.reachable) "✓ Connected" else "✕ Unreachable")
                                result.latencyMs?.let { append(" • ${it}ms") }
                                if (result.detail.isNotBlank()) append("\n${result.detail}")
                                if (result.models.isNotEmpty()) append("\nModels: ${result.models.joinToString()}")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("Test connection") }
                Button(
                    onClick = {
                        scope.launch {
                            val defaultP = if (backend == "OLLAMA") 11434 else 8080
                            val (cleanH, cleanP) = TailnetGuard.normalizeHostAndPort(host, port.toIntOrNull() ?: defaultP)
                            host = cleanH
                            port = cleanP.toString()
                            val existingSort = AppGraph.db.routeDao().getById(id)?.sortOrder ?: sortOrder
                            AppGraph.db.routeDao().upsert(
                                RouteEntity(
                                    id = id,
                                    displayName = name.trim().ifBlank { "Custom" },
                                    host = cleanH,
                                    port = cleanP,
                                    backendType = backend,
                                    model = model.trim(),
                                    isBuiltIn = builtIn,
                                    isEnabled = enabled,
                                    sortOrder = existingSort,
                                    thinkingSupport = thinkingSupport,
                                    capability = capability,
                                    contextWindow = contextWindow,
                                )
                            )
                            AppGraph.routeMonitor.checkOne(id)
                            snackbar.showSnackbar("Route saved")
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("Save") }
            }

            if (diagnostic.isNotBlank()) {
                Text(
                    diagnostic,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (diagnostic.startsWith("✓")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            }

            // ─── Pillar 5: Remote GGUF Hot-Swapper & Distributed ggml-rpc Tensor Cluster ───
            if (backend == "LLAMA_CPP" && host.isNotBlank()) {
                val context = androidx.compose.ui.platform.LocalContext.current
                var scannedGgufs by remember { mutableStateOf<List<com.chirasu.mimiai.network.AiClusterOrchestrator.RemoteGgufEntry>>(emptyList()) }
                var rpcWorkers by remember { mutableStateOf<List<com.chirasu.mimiai.network.AiClusterOrchestrator.RpcWorkerStatus>>(emptyList()) }
                var selectedRpcEndpoints by remember { mutableStateOf<Set<String>>(emptySet()) }
                var kvQuant by remember { mutableStateOf("q8_0") }
                var clusterBusy by remember { mutableStateOf(false) }
                var clusterNote by remember { mutableStateOf("") }

                androidx.compose.material3.Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Remote GGUF Hot-Swap & ggml-rpc Cluster", fontWeight = FontWeight.Bold)
                        Text(
                            "Scan remote .gguf weights over SSH, tune KV cache quant (q8_0/q4_0), and shard 32B–70B models across Constellation VRAM." +
                                (if (com.chirasu.mimiai.network.AiClusterOrchestrator.hasBundledGgmlRpc(context)) " • Mobile libggml-rpc.so bundled ✓" else ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("q8_0" to "KV q8_0", "q4_0" to "KV q4_0", "f16" to "KV f16").forEach { (q, lbl) ->
                                FilterChip(selected = kvQuant == q, onClick = { kvQuant = q }, label = { Text(lbl) })
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = !clusterBusy,
                                onClick = {
                                    clusterBusy = true
                                    scope.launch {
                                        val temp = RouteEntity(id, name, host, port.toIntOrNull() ?: 8080, backend, model, builtIn, enabled, sortOrder, contextWindow = contextWindow)
                                        scannedGgufs = com.chirasu.mimiai.network.AiClusterOrchestrator.scanRemoteGgufModels(context, temp)
                                        clusterNote = if (scannedGgufs.isEmpty()) "No .gguf files found in standard model dirs on $host"
                                        else "Found ${scannedGgufs.size} GGUF model(s) on $host"
                                        clusterBusy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("Scan Remote GGUFs") }
                            OutlinedButton(
                                enabled = !clusterBusy,
                                onClick = {
                                    clusterBusy = true
                                    scope.launch {
                                        rpcWorkers = com.chirasu.mimiai.network.AiClusterOrchestrator.probeRpcCluster(context)
                                        clusterNote = "${rpcWorkers.count { it.online }}/${rpcWorkers.size} ggml-rpc workers listening"
                                        clusterBusy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("Probe RPC Pool") }
                        }

                        if (rpcWorkers.isNotEmpty()) {
                            rpcWorkers.forEach { w ->
                                val ep = "${w.ip}:${w.rpcPort}"
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                    FilterChip(
                                        selected = ep in selectedRpcEndpoints,
                                        onClick = {
                                            selectedRpcEndpoints = if (ep in selectedRpcEndpoints) selectedRpcEndpoints - ep else selectedRpcEndpoints + ep
                                        },
                                        label = { Text("${if (w.online) "🟢" else "⚪"} ${w.hostname} ($ep)") },
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            com.chirasu.mimiai.crypto.BiometricGate.authenticate(
                                                context = context,
                                                title = if (w.online) "Stop RPC Worker" else "Start RPC Worker",
                                                subtitle = "${w.hostname} (${w.label})",
                                                onSuccess = {
                                                    scope.launch {
                                                        clusterNote = com.chirasu.mimiai.network.AiClusterOrchestrator.toggleRemoteRpcWorker(context, w.hostname, w.ip, !w.online, w.rpcPort)
                                                        rpcWorkers = com.chirasu.mimiai.network.AiClusterOrchestrator.probeRpcCluster(context)
                                                    }
                                                },
                                            )
                                        },
                                    ) { Text(if (w.online) "Stop RPC" else "Start RPC") }
                                }
                            }
                        }

                        scannedGgufs.take(12).forEach { g ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(Modifier.weight(1f)) {
                                    Text(g.fileName, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                                    if (g.sizeMb > 0) Text("${g.sizeMb} MB", style = MaterialTheme.typography.labelSmall)
                                }
                                Button(
                                    enabled = !clusterBusy,
                                    onClick = {
                                        com.chirasu.mimiai.crypto.BiometricGate.authenticate(
                                            context = context,
                                            title = "Hot-Swap Remote GGUF",
                                            subtitle = "$host → ${g.fileName}",
                                            onSuccess = {
                                                clusterBusy = true
                                                scope.launch {
                                                    val temp = RouteEntity(id, name, host, port.toIntOrNull() ?: 8080, backend, model, builtIn, enabled, sortOrder, thinkingSupport, capability, contextWindow)
                                                    val res = com.chirasu.mimiai.network.AiClusterOrchestrator.hotSwapRemoteModel(
                                                        context = context,
                                                        route = temp,
                                                        modelPath = g.fullPath,
                                                        contextTokens = contextWindow ?: 8192,
                                                        kvCacheQuant = kvQuant,
                                                        rpcWorkers = selectedRpcEndpoints.toList(),
                                                    )
                                                    res.onSuccess { msg ->
                                                        model = g.fileName
                                                        clusterNote = msg
                                                    }.onFailure { e -> clusterNote = "✕ ${e.message}" }
                                                    clusterBusy = false
                                                }
                                            },
                                        )
                                    },
                                ) { Text("Load") }
                            }
                        }

                        if (clusterNote.isNotBlank()) {
                            Text(clusterNote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            Text(
                "Routes are compute backends. Characters choose their preferred backend in Character Settings (or per-chat via the Backend chip).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
