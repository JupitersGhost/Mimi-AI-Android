package com.chirasu.mimiai.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chirasu.mimiai.crypto.BiometricGate
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.network.UniversalNodeController
import kotlinx.coroutines.launch

/**
 * Full-screen PQC Interactive Terminal (PTY -> Stateful Exec fallback), SFTP File/Config Editor
 * (SFTP -> Base64 Exec fallback), and Container Stack Manager (Docker -> Podman -> systemd fallback).
 */
@Composable
fun NodeTerminalSftpDialog(
    node: FleetNode,
    initialTab: Int = 0, // 0 = PTY Terminal, 1 = SFTP Files, 2 = Containers
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(initialTab) }

    val termSession = remember(node.hostname) {
        UniversalNodeController.InteractiveTerminalSession(context, node)
    }
    val transcript by termSession.transcript.collectAsStateWithLifecycle()
    val termMode by termSession.mode.collectAsStateWithLifecycle()
    val termConnected by termSession.connected.collectAsStateWithLifecycle()
    var cmdInput by remember { mutableStateOf("") }

    var currentPath by remember { mutableStateOf(".") }
    var listing by remember { mutableStateOf<UniversalNodeController.RemoteDirListing?>(null) }
    var editingFilePath by remember { mutableStateOf<String?>(null) }
    var editingContent by remember { mutableStateOf("") }
    var fileStatus by remember { mutableStateOf("") }

    var containers by remember { mutableStateOf<UniversalNodeController.ContainerSummary?>(null) }
    var containerBusy by remember { mutableStateOf(false) }

    DisposableEffect(node.hostname) {
        onDispose { termSession.disconnect() }
    }

    LaunchedEffect(tab, node.hostname) {
        when (tab) {
            0 -> if (!termConnected) termSession.connect()
            1 -> if (listing == null) listing = UniversalNodeController.listRemoteDirectory(context, node, currentPath)
            2 -> if (containers == null) {
                containerBusy = true
                containers = UniversalNodeController.inspectContainersWithFallback(context, node)
                containerBusy = false
            }
        }
    }

    Dialog(
        onDismissRequest = {
            termSession.disconnect()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.90f),
            shape = RoundedCornerShape(18.dp),
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${node.hostname} (${node.ip})", fontWeight = FontWeight.Bold)
                        Text(
                            when (tab) {
                                0 -> termMode.badge
                                1 -> listing?.mode?.badge ?: "SFTP / POSIX File Manager"
                                else -> containers?.note ?: "Container & Service Stack"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF00E5FF),
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    IconButton(onClick = { termSession.disconnect(); onDismiss() }) {
                        Icon(Icons.Rounded.Close, "Close")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = tab == 0, onClick = { tab = 0 }, label = { Text("PTY Terminal") })
                    FilterChip(selected = tab == 1, onClick = { tab = 1 }, label = { Text("SFTP / Configs") })
                    FilterChip(selected = tab == 2, onClick = { tab = 2 }, label = { Text("Containers") })
                }

                when (tab) {
                    0 -> {
                        val scroll = rememberScrollState()
                        LaunchedEffect(transcript.length) { scroll.scrollTo(scroll.maxValue) }
                        Surface(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFF070B10),
                        ) {
                            Text(
                                text = transcript.ifBlank { "Connecting PQC SSH session to ${node.hostname}…" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = Color(0xFFE0F7FA),
                                modifier = Modifier.verticalScroll(scroll).padding(10.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                "Ctrl+C" to { scope.launch { termSession.sendCtrlC() } },
                                "top -b -n 1 | head -n 18" to { scope.launch { termSession.sendCommand("top -b -n 1 | head -n 18") } },
                                "df -h" to { scope.launch { termSession.sendCommand("df -h") } },
                                "ss -tlnp" to { scope.launch { termSession.sendCommand("ss -tlnp") } },
                                "nvidia-smi" to { scope.launch { termSession.sendCommand("nvidia-smi || rocm-smi") } },
                                "Reconnect" to { scope.launch { termSession.connect() } },
                            ).forEach { (lbl, act) ->
                                OutlinedButton(onClick = { act() }) {
                                    Text(lbl, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = cmdInput,
                                onValueChange = { cmdInput = it },
                                placeholder = { Text("Enter shell command…", fontFamily = FontFamily.Monospace) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                enabled = cmdInput.isNotBlank(),
                                onClick = {
                                    val c = cmdInput
                                    cmdInput = ""
                                    scope.launch { termSession.sendCommand(c) }
                                },
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.Send, "Send")
                            }
                        }
                    }

                    1 -> {
                        if (editingFilePath != null) {
                            Text("Editing: $editingFilePath", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                            OutlinedTextField(
                                value = editingContent,
                                onValueChange = { editingContent = it },
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { editingFilePath = null }, modifier = Modifier.weight(1f)) {
                                    Text("Back to directory")
                                }
                                Button(
                                    onClick = {
                                        val target = editingFilePath ?: return@Button
                                        BiometricGate.authenticate(
                                            context = context,
                                            title = "Save Remote Config",
                                            subtitle = "${node.hostname}:$target",
                                            onSuccess = {
                                                scope.launch {
                                                    UniversalNodeController.writeRemoteTextFile(context, node, target, editingContent)
                                                        .onSuccess { mode ->
                                                            fileStatus = "✓ Saved via ${mode.badge}"
                                                            editingFilePath = null
                                                            listing = UniversalNodeController.listRemoteDirectory(context, node, currentPath)
                                                        }
                                                        .onFailure { e -> fileStatus = "✕ ${e.message}" }
                                                }
                                            },
                                        )
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Save (Biometric)")
                                }
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(
                                    value = listing?.path ?: currentPath,
                                    onValueChange = { currentPath = it },
                                    label = { Text("Remote Path") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(onClick = {
                                    val parent = (listing?.path ?: currentPath).trimEnd('/').substringBeforeLast('/', "/").ifBlank { "/" }
                                    currentPath = parent
                                    scope.launch { listing = UniversalNodeController.listRemoteDirectory(context, node, parent) }
                                }) { Text("Up") }
                                IconButton(onClick = {
                                    scope.launch { listing = UniversalNodeController.listRemoteDirectory(context, node, currentPath) }
                                }) { Icon(Icons.Rounded.Refresh, "Go") }
                            }
                            if (fileStatus.isNotBlank()) {
                                Text(fileStatus, style = MaterialTheme.typography.labelSmall, color = Color(0xFF00E676))
                            }
                            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                val entries = listing?.entries.orEmpty()
                                items(entries, key = { it.fullPath }) { item ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        tonalElevation = 2.dp,
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            if (item.isDirectory) {
                                                currentPath = item.fullPath
                                                scope.launch { listing = UniversalNodeController.listRemoteDirectory(context, node, item.fullPath) }
                                            } else {
                                                scope.launch {
                                                    UniversalNodeController.readRemoteTextFile(context, node, item.fullPath)
                                                        .onSuccess { (txt, mode) ->
                                                            editingContent = txt
                                                            editingFilePath = item.fullPath
                                                            fileStatus = "Loaded via ${mode.badge}"
                                                        }
                                                        .onFailure { e -> fileStatus = "✕ ${e.message}" }
                                                }
                                            }
                                        },
                                    ) {
                                        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                if (item.isDirectory) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                                                null,
                                                tint = if (item.isDirectory) Color(0xFFFFB300) else Color(0xFF00E5FF),
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text(item.name, Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                            Text(
                                                if (item.isDirectory) "DIR" else "${item.sizeBytes} B",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(containers?.note ?: "Probing runtime…", style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(
                                enabled = !containerBusy,
                                onClick = {
                                    containerBusy = true
                                    scope.launch {
                                        containers = UniversalNodeController.inspectContainersWithFallback(context, node)
                                        containerBusy = false
                                    }
                                },
                            ) { Text("Refresh") }
                        }
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val list = containers?.items.orEmpty()
                            items(list, key = { it.name + it.id }) { c ->
                                Surface(shape = RoundedCornerShape(10.dp), tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(c.name, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                            Text("${c.image} • ${c.status}", style = MaterialTheme.typography.labelSmall, color = if (c.healthy) Color(0xFF00E676) else Color(0xFFFFB300))
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                val rt = containers?.runtime ?: "systemd-fallback"
                                                BiometricGate.authenticate(
                                                    context = context,
                                                    title = "Restart ${c.name}",
                                                    subtitle = "${node.hostname} ($rt)",
                                                    onSuccess = {
                                                        scope.launch {
                                                            UniversalNodeController.restartContainerOrService(context, node, rt, c.name)
                                                            containers = UniversalNodeController.inspectContainersWithFallback(context, node)
                                                        }
                                                    },
                                                )
                                            },
                                        ) { Text("Restart") }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                    }
                }
            }
        }
    }
}
