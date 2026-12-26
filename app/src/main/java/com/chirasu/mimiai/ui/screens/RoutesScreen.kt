package com.chirasu.mimiai.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.TailnetGuard
import com.chirasu.mimiai.ui.Destinations
import com.chirasu.mimiai.ui.components.PulseDot
import com.chirasu.mimiai.util.DevicePlatform
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoutesScreen(nav: NavHostController) {
    val routes by AppGraph.db.routeDao().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val statuses by AppGraph.routeMonitor.statuses.collectAsStateWithLifecycle()
    val details by AppGraph.routeMonitor.details.collectAsStateWithLifecycle()
    val tunnelStatuses by AppGraph.pqcTunnels.routeStatuses.collectAsStateWithLifecycle()
    val tailnetStatus by TailnetGuard.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { AppGraph.routeMonitor.start(scope) }

    val tailnetRoutes = remember(routes) {
        routes.filter { it.backendType != "ONBOARD" && it.backendType != "LOCAL_GGUF" && it.backendType != "AUTO" && it.backendType != "SMART_AUTO" }
    }
    val localAndMetaRoutes = remember(routes) {
        routes.filter { it.backendType == "ONBOARD" || it.backendType == "LOCAL_GGUF" || it.backendType == "AUTO" || it.backendType == "SMART_AUTO" }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val onlineCount = routes.count { it.isEnabled && statuses[it.id] == RouteMonitor.Status.ONLINE }
                    Column {
                        Text("AI Routes")
                        Text(
                            "$onlineCount / ${routes.count { it.isEnabled }} enabled online • ${tailnetStatus.detail}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { nav.navigateUp() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                    }
                },
                actions = {
                    IconButton(
                        enabled = !refreshing,
                        onClick = {
                            refreshing = true
                            scope.launch {
                                runCatching { AppGraph.routeMonitor.checkAll(force = true) }
                                refreshing = false
                            }
                        },
                    ) {
                        if (refreshing) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.Refresh, "Refresh all routes")
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { nav.navigate(Destinations.route("new")) },
                icon = { Icon(Icons.Rounded.Add, null) },
                text = { Text("Add route") },
            )
        },
    ) { inner ->
        LazyColumn(
            Modifier.fillMaxSize().padding(inner).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (tailnetRoutes.isNotEmpty()) {
                item(key = "header_tailnet") {
                    Text(
                        "TAILNET / REMOTE BACKENDS",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                items(tailnetRoutes, key = { it.id }) { route ->
                    RouteListCard(
                        route = route,
                        status = statuses[route.id],
                        detail = details[route.id],
                        tunnel = tunnelStatuses["${route.host}:${route.port}"],
                        onClick = { nav.navigate(Destinations.route(route.id)) },
                        onDelete = if (!route.isBuiltIn) {
                            { scope.launch { AppGraph.db.routeDao().deleteCustom(route.id) } }
                        } else null,
                    )
                }
            }

            if (localAndMetaRoutes.isNotEmpty()) {
                item(key = "header_local") {
                    Text(
                        "ON-DEVICE & CONSENSUS ROUTERS",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp, bottom = 2.dp),
                    )
                }
                items(localAndMetaRoutes, key = { it.id }) { route ->
                    RouteListCard(
                        route = route,
                        status = statuses[route.id],
                        detail = details[route.id],
                        tunnel = null,
                        onClick = { if (route.backendType != "AUTO" && route.backendType != "SMART_AUTO") nav.navigate(Destinations.route(route.id)) },
                        onDelete = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun RouteListCard(
    route: com.chirasu.mimiai.data.RouteEntity,
    status: RouteMonitor.Status?,
    detail: com.chirasu.mimiai.network.HealthResult?,
    tunnel: com.chirasu.mimiai.network.TunnelRouteStatus?,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    val isMeta = route.backendType == "AUTO" || route.backendType == "SMART_AUTO"
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (!isMeta) Modifier.clickable(onClick = onClick) else Modifier),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 2.dp,
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            PulseDot(status ?: if (!route.isEnabled) RouteMonitor.Status.DISABLED else null)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(route.displayName, fontWeight = FontWeight.Bold)
                    detail?.latencyMs?.takeIf { route.isEnabled && status == RouteMonitor.Status.ONLINE && it > 0 }?.let { ms ->
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "${ms}ms",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF00E676),
                        )
                    }
                }
                if (route.isEnabled) {
                    val endpointLabel = when (route.backendType) {
                        "ONBOARD" -> "On-device ${DevicePlatform.npuShortName} (Android AICore)"
                        "LOCAL_GGUF" -> "On-device llama.cpp (127.0.0.1:${route.port})"
                        "SMART_AUTO" -> "Task-aware auto router: selects best online node per prompt"
                        "AUTO" -> "Queries active fast nodes & synthesizes best answer"
                        else -> "${route.host}:${route.port}"
                    }
                    Text(endpointLabel, style = MaterialTheme.typography.bodySmall)

                    val served = detail?.models?.firstOrNull() ?: route.model
                    val think = when (detail?.supportsThinking) {
                        true -> " • thinking ✓"
                        false -> " • instruct"
                        null -> ""
                    }
                    val pqcTag = tunnel?.let {
                        if (it.isPqcProtected) " • 🛡 ${it.shortBadge}" else " • ${it.shortBadge}"
                    }.orEmpty()
                    val backendLabel = when (route.backendType) {
                        "OLLAMA" -> "Ollama"
                        "ONBOARD" -> DevicePlatform.aicoreBackendLabel
                        "LOCAL_GGUF" -> DevicePlatform.localGgufBackendLabel
                        "SMART_AUTO" -> "Smart Auto"
                        "AUTO" -> "MoE Consensus"
                        else -> "llama.cpp"
                    }
                    Text(
                        "$backendLabel • $served$think$pqcTag",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (status == RouteMonitor.Status.OFFLINE && !detail?.detail.isNullOrBlank()) {
                        Text(
                            "✕ ${detail?.detail}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                } else {
                    Text("Disabled — tap to enable", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, "Delete")
                }
            }
            if (!isMeta) {
                Icon(Icons.Rounded.ChevronRight, null)
            }
        }
    }
}
