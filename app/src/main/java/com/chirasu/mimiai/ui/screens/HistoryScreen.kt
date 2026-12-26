package com.chirasu.mimiai.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.ChatRepository
import com.chirasu.mimiai.data.ConversationEntity
import com.chirasu.mimiai.ui.Destinations
import com.chirasu.mimiai.ui.components.CharacterAvatar
import com.chirasu.mimiai.ui.components.MainBottomBar
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(nav: NavHostController) {
    var query by remember { mutableStateOf("") }
    var selectedCharacterId by remember { mutableStateOf<String?>(null) }
    val flow = remember(query) {
        if (query.isBlank()) AppGraph.db.conversationDao().observeAll()
        else AppGraph.db.conversationDao().search(query)
    }
    val conversations by flow.collectAsStateWithLifecycle(initialValue = emptyList())
    val characters by AppGraph.db.characterDao().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var pendingDelete by remember { mutableStateOf<ConversationEntity?>(null) }
    var newChatOpen by remember { mutableStateOf(false) }
    var matchedSnippets by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.length < 2) {
            matchedSnippets = emptyMap()
        } else {
            val hits = runCatching { AppGraph.db.messageDao().searchGlobal(q, 80) }.getOrDefault(emptyList())
            val map = LinkedHashMap<String, String>()
            for (m in hits) {
                if (m.conversationId !in map) {
                    val idx = m.content.indexOf(q, ignoreCase = true)
                    val snippet = if (idx >= 0) {
                        val start = (idx - 28).coerceAtLeast(0)
                        val end = (idx + q.length + 72).coerceAtMost(m.content.length)
                        (if (start > 0) "…" else "") + m.content.substring(start, end).replace('\n', ' ') + (if (end < m.content.length) "…" else "")
                    } else {
                        m.content.take(100).replace('\n', ' ')
                    }
                    map[m.conversationId] = snippet
                }
            }
            matchedSnippets = map
        }
    }

    val filteredConversations = remember(conversations, selectedCharacterId) {
        if (selectedCharacterId == null) conversations
        else conversations.filter { it.characterId == selectedCharacterId }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Conversations") }) },
        bottomBar = { MainBottomBar(nav, "history") },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    if (selectedCharacterId != null) {
                        scope.launch {
                            val repo = ChatRepository(context.applicationContext, AppGraph.db, AppGraph.preferences)
                            val convo = repo.createConversation(selectedCharacterId!!)
                            nav.navigate(Destinations.chat(convo.id))
                        }
                    } else {
                        newChatOpen = true
                    }
                },
                icon = { Icon(Icons.Rounded.Add, null) },
                text = {
                    val targetName = characters.firstOrNull { it.id == selectedCharacterId }?.name
                    Text(if (targetName != null) "New $targetName chat" else "New chat")
                },
            )
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner).padding(horizontal = 12.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                placeholder = { Text("Search titles and messages") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp),
                singleLine = true,
            )

            // Character isolation tabs
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = selectedCharacterId == null,
                    onClick = { selectedCharacterId = null },
                    label = { Text("All") },
                )
                characters.forEach { ch ->
                    FilterChip(
                        selected = selectedCharacterId == ch.id,
                        onClick = {
                            selectedCharacterId = if (selectedCharacterId == ch.id) null else ch.id
                        },
                        leadingIcon = { CharacterAvatar(ch.avatarRef, 20.dp) },
                        label = { Text(ch.name) },
                    )
                }
            }

            if (newChatOpen) {
                AlertDialog(
                    onDismissRequest = { newChatOpen = false },
                    title = { Text("New chat with…") },
                    text = {
                        Column {
                            characters.forEach { c ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            newChatOpen = false
                                            scope.launch {
                                                val repo = ChatRepository(context.applicationContext, AppGraph.db, AppGraph.preferences)
                                                val convo = repo.createConversation(c.id)
                                                nav.navigate(Destinations.chat(convo.id))
                                            }
                                        }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CharacterAvatar(c.avatarRef, 40.dp)
                                    Text(c.name, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 12.dp))
                                }
                            }
                        }
                    },
                    confirmButton = {},
                    dismissButton = { TextButton(onClick = { newChatOpen = false }) { Text("Cancel") } },
                )
            }
            pendingDelete?.let { target ->
                AlertDialog(
                    onDismissRequest = { pendingDelete = null },
                    title = { Text("Delete this chat?") },
                    text = { Text("\"${target.title}\" and its entire message history will be permanently deleted.") },
                    confirmButton = {
                        Button(onClick = {
                            pendingDelete = null
                            scope.launch { AppGraph.db.conversationDao().delete(target.id) }
                        }) { Text("Delete") }
                    },
                    dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
                )
            }
            if (filteredConversations.isEmpty()) {
                val selectedName = characters.firstOrNull { it.id == selectedCharacterId }?.name
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        if (selectedName != null) "No conversations with $selectedName yet."
                        else "No conversations found.",
                        style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(filteredConversations, key = { it.id }) { c ->
                        val character = characters.firstOrNull { it.id == c.characterId }

                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable { nav.navigate(Destinations.chat(c.id)) },
                        tonalElevation = 2.dp,
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CharacterAvatar(character?.avatarRef, 44.dp)
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(c.title, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${character?.name ?: "Character"} • ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(c.updatedAt))}",
                                    style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                                )
                                matchedSnippets[c.id]?.let { snippet ->
                                    Text(
                                        "Match: $snippet",
                                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                        color = androidx.compose.material3.MaterialTheme.colorScheme.primary,
                                        maxLines = 2,
                                        modifier = Modifier.padding(top = 3.dp),
                                    )
                                }
                            }
                            IconButton(onClick = {
                                scope.launch { AppGraph.db.conversationDao().setPinned(c.id, !c.pinned, System.currentTimeMillis()) }
                            }) { Icon(Icons.Rounded.PushPin, if (c.pinned) "Unpin" else "Pin") }
                            IconButton(onClick = { pendingDelete = c }) {
                                Icon(Icons.Rounded.Delete, "Delete")
                            }
                        }
                    }
                }
            }
        }
    }
}
}


