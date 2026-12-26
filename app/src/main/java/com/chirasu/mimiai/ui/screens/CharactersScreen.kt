package com.chirasu.mimiai.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.ChatRepository
import com.chirasu.mimiai.data.ChirasuCardDeck
import com.chirasu.mimiai.data.ResidentProfile
import com.chirasu.mimiai.ui.Destinations
import com.chirasu.mimiai.ui.components.CharacterAvatar
import com.chirasu.mimiai.ui.components.MainBottomBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CharactersScreen(nav: NavHostController) {
    val context = LocalContext.current
    val characters by AppGraph.db.characterDao().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val routes by AppGraph.db.routeDao().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var expandChirasuDeck by remember { mutableStateOf(false) }
    var deckFilter by remember { mutableStateOf("") }
    var pasteCardDialog by remember { mutableStateOf(false) }
    var pasteCardText by remember { mutableStateOf("") }

    val operatives = remember { ChirasuCardDeck.summonableOperatives() }
    val filteredOperatives = remember(operatives, deckFilter) {
        val q = deckFilter.trim().lowercase()
        if (q.isBlank()) operatives
        else operatives.filter {
            it.name.lowercase().contains(q) ||
                it.fullName.lowercase().contains(q) ||
                it.hostname.lowercase().contains(q) ||
                it.role.lowercase().contains(q) ||
                it.designation.lowercase().contains(q)
        }
    }

    fun importCardText(raw: String, fileName: String, emulateOnTessa: Boolean) {
        if (raw.isBlank()) return
        scope.launch {
            val parsed = withContext(Dispatchers.Default) {
                ChirasuCardDeck.parseCard(raw, fallbackName = fileName.ifBlank { "Imported Persona" })
            }
            if (emulateOnTessa) {
                val tessa = AppGraph.db.characterDao().getById(BuiltIns.CHARACTER_TESSA)
                if (tessa != null) {
                    AppGraph.db.characterDao().upsert(
                        tessa.copy(behaviorModifier = ChirasuCardDeck.buildTessaEmulationModifier(parsed))
                    )
                    val repo = ChatRepository(context, AppGraph.db, AppGraph.preferences)
                    AppGraph.preferences.setSelectedCharacter(BuiltIns.CHARACTER_TESSA)
                    val conv = repo.createConversation(BuiltIns.CHARACTER_TESSA)
                    AppGraph.db.conversationDao().setMode(conv.id, BuiltIns.MODE_TESSA_CHAMELEON, System.currentTimeMillis())
                    AppGraph.db.conversationDao().rename(conv.id, "Tessa ⇄ ${parsed.name}", System.currentTimeMillis())
                    nav.navigate(Destinations.chat(conv.id))
                }
            } else {
                val entity = ChirasuCardDeck.toCharacterEntity(parsed, BuiltIns.ROUTE_W5500_RX470)
                AppGraph.db.characterDao().upsert(entity)
                snackbar.showSnackbar("Imported character card: ${parsed.name}")
            }
        }
    }

    val cardFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    }.getOrDefault("")
                }
                if (text.isNotBlank()) {
                    pasteCardText = text
                    pasteCardDialog = true
                } else {
                    snackbar.showSnackbar("Could not read character card file")
                }
            }
        }
    }

    fun summonOperative(profile: ResidentProfile, emulateOnTessa: Boolean) {
        scope.launch {
            val entity = ChirasuCardDeck.materializeOperative(profile, BuiltIns.ROUTE_W5500_RX470)
            if (emulateOnTessa) {
                val tessa = AppGraph.db.characterDao().getById(BuiltIns.CHARACTER_TESSA)
                if (tessa != null) {
                    val card = ChirasuCardDeck.ParsedCharacterCard(
                        name = profile.fullName,
                        subtitle = "${profile.designation} • ${profile.hostname}",
                        corePrompt = entity.corePrompt,
                    )
                    AppGraph.db.characterDao().upsert(
                        tessa.copy(behaviorModifier = ChirasuCardDeck.buildTessaEmulationModifier(card))
                    )
                    val repo = ChatRepository(context, AppGraph.db, AppGraph.preferences)
                    AppGraph.preferences.setSelectedCharacter(BuiltIns.CHARACTER_TESSA)
                    val conv = repo.createConversation(BuiltIns.CHARACTER_TESSA)
                    AppGraph.db.conversationDao().setMode(conv.id, BuiltIns.MODE_TESSA_CHAMELEON, System.currentTimeMillis())
                    AppGraph.db.conversationDao().rename(conv.id, "${profile.name} (via Tessa 32B)", System.currentTimeMillis())
                    nav.navigate(Destinations.chat(conv.id))
                }
            } else {
                AppGraph.db.characterDao().upsert(entity)
                val repo = ChatRepository(context, AppGraph.db, AppGraph.preferences)
                AppGraph.preferences.setSelectedCharacter(entity.id)
                val conv = repo.latestOrCreate(entity.id)
                nav.navigate(Destinations.chat(conv.id))
            }
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Characters & CHIRASU Deck") }) },
        bottomBar = { MainBottomBar(nav, "characters") },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { nav.navigate(Destinations.character("new")) },
                icon = { Icon(Icons.Rounded.Add, null) },
                text = { Text("Custom character") },
            )
        },
    ) { inner ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(inner).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            items(characters, key = { it.id }) { c ->
                val route = routes.firstOrNull { it.id == c.preferredRouteId }
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable { nav.navigate(Destinations.character(c.id)) },
                    shape = RoundedCornerShape(14.dp),
                    tonalElevation = 2.dp,
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CharacterAvatar(c.avatarRef, 56.dp)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(c.name, fontWeight = FontWeight.Bold)
                            Text("Preferred backend: ${route?.displayName ?: "Not set"}", style = MaterialTheme.typography.bodySmall)
                            Text(
                                when {
                                    c.id == BuiltIns.CHARACTER_TESSA && c.behaviorModifier.contains("[ACTIVE EMULATED CHARACTER CARD:") ->
                                        "O1-030 Scientist • Card Emulation loaded"
                                    c.isBuiltIn -> "Protected core • behavior tuning enabled"
                                    c.id.startsWith("chirasu_") -> "CHIRASU Operative Card • full prompt editing"
                                    else -> "Custom • full prompt editing"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { nav.navigate(Destinations.memories(c.id)) }) {
                            Icon(Icons.Rounded.Memory, "Memories")
                        }
                        if (!c.isBuiltIn) {
                            IconButton(onClick = { scope.launch { AppGraph.db.characterDao().deleteCustom(c.id) } }) {
                                Icon(Icons.Rounded.Delete, "Delete")
                            }
                        }
                        Icon(Icons.Rounded.ChevronRight, null)
                    }
                }
            }

            // ─── CHIRASU Character Card Deck & Universal Card Emulation ───
            item(key = "chirasu_card_deck_header") {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            Modifier.fillMaxWidth().clickable { expandChirasuDeck = !expandChirasuDeck },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Groups, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text("CHIRASU Character Card Deck (${operatives.size} Operatives)", fontWeight = FontWeight.Bold)
                                Text(
                                    "Spawn any CHIRASU operative card or load .md / .json cards onto Tessa (Qwen 3.6 32B)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(if (expandChirasuDeck) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                        }

                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = { cardFilePicker.launch(arrayOf("*/*")) }) {
                                Icon(Icons.Rounded.FileOpen, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Import .md / .json Card")
                            }
                            OutlinedButton(onClick = { pasteCardText = ""; pasteCardDialog = true }) {
                                Icon(Icons.Rounded.AutoAwesome, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Paste Character Card")
                            }
                        }

                        AnimatedVisibility(visible = expandChirasuDeck) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = deckFilter,
                                    onValueChange = { deckFilter = it },
                                    label = { Text("Search CHIRASU operatives (Ayatoki, Mashu, Kagura, Mirai, Shiori…)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                filteredOperatives.forEach { op ->
                                    val alreadyAdded = characters.any { it.id == "chirasu_${op.id}" }
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        tonalElevation = 3.dp,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                CharacterAvatar("resident:${op.id}", 44.dp)
                                                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                                    Text(
                                                        "${op.fullName} (${op.designation})",
                                                        fontWeight = FontWeight.Bold,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                    )
                                                    Text(
                                                        "${op.hostname} • ${op.role}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MaterialTheme.colorScheme.primary,
                                                    )
                                                }
                                            }
                                            Text(
                                                op.voiceBrief,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(
                                                    onClick = { summonOperative(op, emulateOnTessa = false) },
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text(if (alreadyAdded) "Open Chat" else "Add & Chat")
                                                }
                                                OutlinedButton(
                                                    onClick = { summonOperative(op, emulateOnTessa = true) },
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text("Emulate on Tessa")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(72.dp))
            }
        }
    }

    if (pasteCardDialog) {
        AlertDialog(
            onDismissRequest = { pasteCardDialog = false },
            title = { Text("Load Character Card") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Paste any CHIRASU Markdown character sheet or SillyTavern JSON card. Create a new standalone character or run it through Tessa's Card Emulation slot on Qwen 3.6 32B.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = pasteCardText,
                        onValueChange = { pasteCardText = it },
                        label = { Text("Markdown or JSON Character Card") },
                        minLines = 6,
                        maxLines = 12,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        enabled = pasteCardText.isNotBlank(),
                        onClick = {
                            val raw = pasteCardText
                            pasteCardDialog = false
                            importCardText(raw, "Emulated Card", emulateOnTessa = true)
                        },
                    ) { Text("Emulate on Tessa") }
                    Button(
                        enabled = pasteCardText.isNotBlank(),
                        onClick = {
                            val raw = pasteCardText
                            pasteCardDialog = false
                            importCardText(raw, "Imported Card", emulateOnTessa = false)
                        },
                    ) { Text("Add Character") }
                }
            },
            dismissButton = {
                TextButton(onClick = { pasteCardDialog = false }) { Text("Cancel") }
            },
        )
    }
}
