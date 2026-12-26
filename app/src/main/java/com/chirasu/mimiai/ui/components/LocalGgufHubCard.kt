package com.chirasu.mimiai.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.network.LocalGgufManager
import com.chirasu.mimiai.util.DevicePlatform
import kotlinx.coroutines.launch

@Composable
fun LocalGgufHubCard(
    selectedModelName: String? = null,
    onModelSelected: ((String) -> Unit)? = null,
) {
    val manager = AppGraph.localGguf
    val installed by manager.installedModels.collectAsStateWithLifecycle()
    val progress by manager.downloadProgress.collectAsStateWithLifecycle()
    val engine by manager.engineStatus.collectAsStateWithLifecycle()
    val routes by AppGraph.db.routeDao().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val localRoute = routes.firstOrNull { it.id == BuiltIns.ROUTE_LOCAL_GGUF }
    val activeConfiguredModel = selectedModelName ?: localRoute?.model ?: LocalGgufManager.DEFAULT_GGUF_FILENAME
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        manager.refreshInstalledModels()
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            manager.importFromUri(uri) { res ->
                res.getOrNull()?.let { file ->
                    scope.launch {
                        localRoute?.let { r ->
                            AppGraph.db.routeDao().upsert(r.copy(model = file.name, isEnabled = true))
                        }
                        onModelSelected?.invoke(file.name)
                    }
                }
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Memory, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.padding(start = 8.dp).weight(1f)) {
                    Text("Local GGUF Models (Outside NPU)", fontWeight = FontWeight.Bold)
                    Text(
                        "Embedded llama.cpp • ${DevicePlatform.localGgufArchLabel}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                IconButton(onClick = { manager.refreshInstalledModels() }) {
                    Icon(Icons.Rounded.Refresh, "Rescan models")
                }
            }

            Text(
                "Runs full downloaded .gguf weights on your ${DevicePlatform.deviceShortName} (${DevicePlatform.nominalRamGb}GB LPDDR5X + UFS 4.0 mmap) — zero 256-token cap, dynamic 8K–16K+ RAM-aware context window, and UFS KV prefix caching.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                manager.memoryTelemetrySummary(localRoute?.contextWindow, manager.resolveModelFile(activeConfiguredModel)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )

            // Engine Status Banner
            Surface(
                tonalElevation = 3.dp,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = when (engine.state) {
                                    LocalGgufManager.EngineState.RUNNING -> "● Engine Active in RAM"
                                    LocalGgufManager.EngineState.STARTING -> "◌ Loading Model Weights..."
                                    LocalGgufManager.EngineState.ERROR -> "✕ Engine Error"
                                    LocalGgufManager.EngineState.STOPPED -> "○ Engine Idle (On-Demand)"
                                },
                                fontWeight = FontWeight.SemiBold,
                                color = when (engine.state) {
                                    LocalGgufManager.EngineState.RUNNING -> MaterialTheme.colorScheme.primary
                                    LocalGgufManager.EngineState.ERROR -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text(engine.detail, style = MaterialTheme.typography.labelSmall)
                        }

                        if (engine.state == LocalGgufManager.EngineState.RUNNING || engine.state == LocalGgufManager.EngineState.STARTING) {
                            OutlinedButton(
                                onClick = { scope.launch { manager.stopServer() } },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Icon(Icons.Rounded.Stop, null)
                                Text(" Free RAM", style = MaterialTheme.typography.labelSmall)
                            }
                        } else if (installed.isNotEmpty()) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        val file = manager.resolveModelFile(activeConfiguredModel) ?: return@launch
                                        manager.ensureServerRunning(file, localRoute?.contextWindow)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Icon(Icons.Rounded.PlayArrow, null)
                                Text(" Warm Up", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            // Live Download / Import Progress Bar
            progress?.let { dl ->
                Surface(
                    tonalElevation = 2.dp,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text(
                            dl.statusText,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (dl.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        )
                        if (dl.isDownloading) {
                            Spacer(Modifier.height(6.dp))
                            if (dl.totalBytes > 0L) {
                                LinearProgressIndicator(
                                    progress = { dl.fraction },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            Spacer(Modifier.height(6.dp))
                            OutlinedButton(
                                onClick = { manager.cancelDownload() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            ) {
                                Text("Pause / Cancel", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            // Installed Models Section
            Text("Installed on ${DevicePlatform.deviceShortName} (${installed.size})", fontWeight = FontWeight.SemiBold)
            if (installed.isEmpty()) {
                Text(
                    "No .gguf files detected yet. Download Qwen3-4B-Instruct-2507 below or import a .gguf file.",
                    style = MaterialTheme.typography.labelSmall,
                )
            } else {
                installed.forEach { file ->
                    val isSelected = file.name.equals(activeConfiguredModel, ignoreCase = true)
                    val sizeGb = "%.2f GB".format(file.length() / (1024.0 * 1024.0 * 1024.0))
                    Surface(
                        tonalElevation = if (isSelected) 4.dp else 1.dp,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = {
                                    scope.launch {
                                        localRoute?.let { r ->
                                            AppGraph.db.routeDao().upsert(r.copy(model = file.name, isEnabled = true))
                                        }
                                        onModelSelected?.invoke(file.name)
                                    }
                                },
                            )
                            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                                Text(file.name, fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "$sizeGb • ${if (isSelected) "Active model for Local GGUF route" else "Tap to activate"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { manager.deleteModel(file.name) }) {
                                Icon(Icons.Rounded.Delete, "Delete model")
                            }
                        }
                    }
                }
            }

            // Curated Model Hub
            Text("Curated Model Hub (HuggingFace Direct)", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
            LocalGgufManager.CURATED_CATALOG.forEach { item ->
                val isDownloaded = installed.any { it.name.equals(item.fileName, ignoreCase = true) }
                Surface(
                    tonalElevation = 1.dp,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text(item.badge, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text("${item.title} • ${item.approxSizeGb}", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                        Text(item.description, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(vertical = 4.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (isDownloaded) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            localRoute?.let { r ->
                                                AppGraph.db.routeDao().upsert(r.copy(model = item.fileName, isEnabled = true))
                                            }
                                            onModelSelected?.invoke(item.fileName)
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                                    Text(" Installed • Activate", style = MaterialTheme.typography.labelSmall)
                                }
                            } else {
                                Button(
                                    enabled = progress?.isDownloading != true,
                                    onClick = { manager.startDownload(item) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Icon(Icons.Rounded.CloudDownload, null)
                                    Text(" Download (${item.approxSizeGb})", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = { importLauncher.launch(arrayOf("*/*")) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.FolderOpen, null)
                Text(" Import .gguf File from Phone Storage")
            }
        }
    }
}
