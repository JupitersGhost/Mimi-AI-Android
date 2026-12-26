package com.chirasu.mimiai.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.MemoryDeduplicator
import com.chirasu.mimiai.data.MemoryEntity
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoriesScreen(nav: NavHostController, characterId: String) {
    val character by AppGraph.db.characterDao().observeById(characterId).collectAsStateWithLifecycle(initialValue = null)
    val charMemories by AppGraph.db.memoryDao().observeForCharacter(characterId).collectAsStateWithLifecycle(initialValue = emptyList())
    val sharedMemories by AppGraph.db.memoryDao().observeShared().collectAsStateWithLifecycle(initialValue = emptyList())
    var showSharedTab by remember { mutableStateOf(false) }
    var addText by remember { mutableStateOf("") }
    var addAsShared by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val displayed = remember(charMemories, sharedMemories, showSharedTab) {
        if (showSharedTab) sharedMemories else charMemories
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("${character?.name ?: "Character"} memories") },
                navigationIcon = { IconButton(onClick = { nav.navigateUp() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner).padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = addText,
                    onValueChange = { addText = it },
                    label = { Text(if (addAsShared) "Add shared crew memory" else "Add a memory") },
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val t = addText.trim()
                        if (t.isNotBlank()) {
                            addText = ""
                            scope.launch {
                                val existingPool = (charMemories + sharedMemories).map { it.text }
                                if (MemoryDeduplicator.isNearDuplicate(t, existingPool)) {
                                    snackbar.showSnackbar("Similar memory already exists (deduplicated)")
                                } else {
                                    AppGraph.db.memoryDao().insert(
                                        MemoryEntity(
                                            characterId = characterId,
                                            text = t,
                                            createdAt = System.currentTimeMillis(),
                                            isShared = addAsShared,
                                        )
                                    )
                                    snackbar.showSnackbar(if (addAsShared) "Shared crew memory added" else "Memory added")
                                }
                            }
                        }
                    },
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text("Add") }
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = !showSharedTab,
                    onClick = { showSharedTab = false },
                    label = { Text("${character?.name ?: "Character"} (${charMemories.size})") },
                )
                FilterChip(
                    selected = showSharedTab,
                    onClick = { showSharedTab = true },
                    leadingIcon = { Icon(Icons.Rounded.Groups, null) },
                    label = { Text("Shared Crew (${sharedMemories.size})") },
                )
                Spacer(Modifier.weight(1f))
                FilterChip(
                    selected = addAsShared,
                    onClick = { addAsShared = !addAsShared },
                    label = { Text("New = Shared") },
                )
            }
            Text(
                if (showSharedTab) "Shared Crew memories (homelab facts, global preferences) are accessible to Mimi, Yui, Aoi, and all characters."
                else "Isolated to ${character?.name ?: "this character"} unless toggled to Shared Crew. Auto-deduplication keeps memories clean.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(displayed, key = { it.id }) { m ->
                    var edit by remember(m.id, m.text) { mutableStateOf(m.text) }
                    Surface(tonalElevation = 2.dp) {
                        Column(Modifier.fillMaxWidth().padding(10.dp)) {
                            OutlinedTextField(edit, { edit = it }, modifier = Modifier.fillMaxWidth(), minLines = 2)
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = m.enabled,
                                    onCheckedChange = { checked -> scope.launch { AppGraph.db.memoryDao().update(m.copy(enabled = checked)) } },
                                )
                                Text("On", style = MaterialTheme.typography.labelMedium)
                                FilterChip(
                                    selected = m.isShared,
                                    onClick = { scope.launch { AppGraph.db.memoryDao().update(m.copy(isShared = !m.isShared)) } },
                                    label = { Text(if (m.isShared) "Shared" else "Private", style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                                IconButton(onClick = { scope.launch { AppGraph.db.memoryDao().update(m.copy(pinned = !m.pinned)) } }) {
                                    Icon(
                                        Icons.Rounded.PushPin,
                                        if (m.pinned) "Unpin" else "Pin",
                                        tint = if (m.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { scope.launch { AppGraph.db.memoryDao().delete(m.id) } }) {
                                    Icon(Icons.Rounded.Delete, "Delete")
                                }
                                Spacer(Modifier.weight(1f))
                                Button(onClick = {
                                    scope.launch {
                                        AppGraph.db.memoryDao().update(m.copy(text = edit.trim()))
                                        snackbar.showSnackbar("Memory saved")
                                    }
                                }) { Text("Save") }
                            }
                        }
                    }
                }
            }
        }
    }
}
