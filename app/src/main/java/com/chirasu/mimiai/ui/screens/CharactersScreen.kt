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
import androidx.compose.material.icons.automirrored.rounded.Chat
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
    var activeFilter by remember { mutableStateOf("") }
    var activeGroup by remember { mutableStateOf("ALL") }
    var deckFilter by remember { mutableStateOf("") }
    var selectedFaction by remember { mutableStateOf("ALL") }
    var pasteCardDialog by remember { mutableStateOf(false) }
    var pasteCardText by remember { mutableStateOf("") }

    val universeRoster = remember { ChirasuCardDeck.loadUniverseRoster(context) }
    val rosterByEntityId = remember(universeRoster) { universeRoster.associateBy { it.characterEntityId } }
    val visibleCharacters = remember(characters, activeFilter, activeGroup, rosterByEntityId) {
        val q = activeFilter.trim().lowercase()
        characters.filter { c ->
            val card = rosterByEntityId[c.id]
            val groupOk = when (activeGroup) {
                "CORE" -> c.isBuiltIn
                "CHIRASU" -> c.isBuiltIn || card?.faction == "CHIRASU"
                "NULL_ORDER" -> card?.faction == "NULL_ORDER"
                "ISO" -> card?.faction == "ISO"
                else -> true
            }
            val queryOk = q.isBlank() ||
                c.name.lowercase().contains(q) ||
                c.id.lowercase().contains(q) ||
                (card?.designation?.lowercase()?.contains(q) == true) ||
                (card?.role?.lowercase()?.contains(q) == true) ||
                (card?.tagline?.lowercase()?.contains(q) == true)
            groupOk && queryOk
        }
    }
    val chirasuCount = remember(universeRoster) { universeRoster.count { it.faction == "CHIRASU" } }
    val nullOrderCount = remember(universeRoster) { universeRoster.count { it.faction == "NULL_ORDER" } }
    val isoCount = remember(universeRoster) { universeRoster.count { it.faction == "ISO" } }
    val filteredRoster = remember(universeRoster, deckFilter, selectedFaction) {
        val q = deckFilter.trim().lowercase()
        universeRoster.filter { card ->
            val factionOk = selectedFaction == "ALL" || card.faction == selectedFaction
            val queryOk = q.isBlank() ||
                card.name.lowercase().contains(q) ||
                card.fullName.lowercase().contains(q) ||
                card.hostname.lowercase().contains(q) ||
                card.role.lowercase().contains(q) ||
                card.designation.lowercase().contains(q) ||
                card.tagline.lowercase().contains(q)
            factionOk && queryOk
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

    fun summonRosterCard(card: ChirasuCardDeck.RosterCard, emulateOnTessa: Boolean) {
        scope.launch {
            val entity = ChirasuCardDeck.materializeRosterCard(card, BuiltIns.ROUTE_W5500_RX470)
            if (emulateOnTessa) {
                val tessa = AppGraph.db.characterDao().getById(BuiltIns.CHARACTER_TESSA)
                if (tessa != null) {
                    val parsed = ChirasuCardDeck.ParsedCharacterCard(
                        name = card.fullName,
                        subtitle = "${card.designation} • ${card.factionLabel}",
                        corePrompt = entity.corePrompt,
                    )
                    AppGraph.db.characterDao().upsert(
                        tessa.copy(behaviorModifier = ChirasuCardDeck.buildTessaEmulationModifier(parsed))
                    )
                    val repo = ChatRepository(context, AppGraph.db, AppGraph.preferences)
                    AppGraph.preferences.setSelectedCharacter(BuiltIns.CHARACTER_TESSA)
                    val conv = repo.createConversation(BuiltIns.CHARACTER_TESSA)
                    AppGraph.db.conversationDao().setMode(conv.id, BuiltIns.MODE_TESSA_CHAMELEON, System.currentTimeMillis())
                    AppGraph.db.conversationDao().rename(conv.id, "${card.name} (via Tessa 32B)", System.currentTimeMillis())
                    nav.navigate(Destinations.chat(conv.id))
                }
            } else {
                // Preserve any user behaviorModifier if already summoned; always ensure portrait & full canon prompt are fresh
                val existing = AppGraph.db.characterDao().getById(entity.id)
                AppGraph.db.characterDao().upsert(
                    if (existing != null) existing.copy(avatarRef = entity.avatarRef) else entity
                )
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
            if (characters.size > 6) {
                item(key = "active_roster_filter_bar") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = activeFilter,
                            onValueChange = { activeFilter = it },
                            label = { Text("Search ${characters.size} active characters (name, O1-029, A-008, role)…") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            androidx.compose.material3.FilterChip(
                                selected = activeGroup == "ALL",
                                onClick = { activeGroup = "ALL" },
                                label = { Text("All (${characters.size})") },
                            )
                            androidx.compose.material3.FilterChip(
                                selected = activeGroup == "CORE",
                                onClick = { activeGroup = "CORE" },
                                label = { Text("Core (4)") },
                            )
                            androidx.compose.material3.FilterChip(
                                selected = activeGroup == "CHIRASU",
                                onClick = { activeGroup = "CHIRASU" },
                                label = { Text("CHIRASU") },
                            )
                            androidx.compose.material3.FilterChip(
                                selected = activeGroup == "NULL_ORDER",
                                onClick = { activeGroup = "NULL_ORDER" },
                                label = { Text("Null Order") },
                            )
                            androidx.compose.material3.FilterChip(
                                selected = activeGroup == "ISO",
                                onClick = { activeGroup = "ISO" },
                                label = { Text("ISO & Cast") },
                            )
                        }
                    }
                }
            }
            items(visibleCharacters, key = { it.id }) { c ->
                val route = routes.firstOrNull { it.id == c.preferredRouteId }
                val cardMeta = rosterByEntityId[c.id]
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable { nav.navigate(Destinations.character(c.id)) },
                    shape = RoundedCornerShape(14.dp),
                    tonalElevation = 2.dp,
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CharacterAvatar(c.avatarRef, 56.dp)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(
                                if (cardMeta != null) "${c.name} (${cardMeta.designation})" else c.name,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                if (cardMeta != null) "${cardMeta.factionLabel} • ${cardMeta.role}"
                                else "Preferred backend: ${route?.displayName ?: "Not set"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (cardMeta != null) com.chirasu.mimiai.ui.hexColor(c.primaryHex, MaterialTheme.colorScheme.primary)
                                else MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                when {
                                    c.id == BuiltIns.CHARACTER_TESSA && c.behaviorModifier.contains("[ACTIVE EMULATED CHARACTER CARD:") ->
                                        "O1-030 Scientist • Card Emulation loaded"
                                    cardMeta != null -> cardMeta.tagline
                                    c.isBuiltIn -> "Protected core • behavior tuning enabled"
                                    c.id.startsWith("chirasu_") -> "CHIRASU Operative Card • full prompt editing"
                                    else -> "Custom • full prompt editing"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = {
                                scope.launch {
                                    val repo = ChatRepository(context, AppGraph.db, AppGraph.preferences)
                                    AppGraph.preferences.setSelectedCharacter(c.id)
                                    val conv = repo.latestOrCreate(c.id)
                                    nav.navigate(Destinations.chat(conv.id))
                                }
                            }
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Chat, "Open chat")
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
                                Text("CHIRASU & Null Order Universe Deck (${universeRoster.size} Ready)", fontWeight = FontWeight.Bold)
                                Text(
                                    "1-tap summon any CHIRASU operative, Null Order Artifact (A-001–A-008), or ISO cast member into your tabs, Bridge, or Tessa 32B",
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
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    androidx.compose.material3.FilterChip(
                                        selected = selectedFaction == "ALL",
                                        onClick = { selectedFaction = "ALL" },
                                        label = { Text("All (${universeRoster.size})") },
                                    )
                                    if (chirasuCount > 0) {
                                        androidx.compose.material3.FilterChip(
                                            selected = selectedFaction == "CHIRASU",
                                            onClick = { selectedFaction = "CHIRASU" },
                                            label = { Text("CHIRASU ($chirasuCount)") },
                                        )
                                    }
                                    if (nullOrderCount > 0) {
                                        androidx.compose.material3.FilterChip(
                                            selected = selectedFaction == "NULL_ORDER",
                                            onClick = { selectedFaction = "NULL_ORDER" },
                                            label = { Text("Null Order ($nullOrderCount)") },
                                        )
                                    }
                                    if (isoCount > 0) {
                                        androidx.compose.material3.FilterChip(
                                            selected = selectedFaction == "ISO",
                                            onClick = { selectedFaction = "ISO" },
                                            label = { Text("ISO & Cast ($isoCount)") },
                                        )
                                    }
                                }
                                OutlinedTextField(
                                    value = deckFilter,
                                    onValueChange = { deckFilter = it },
                                    label = { Text("Search name, designation (A-008, O1-029), or role…") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                filteredRoster.forEach { card ->
                                    val alreadyAdded = characters.any { it.id == card.characterEntityId }
                                    val cardAccent = com.chirasu.mimiai.ui.hexColor(card.primaryHex, MaterialTheme.colorScheme.primary)
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        tonalElevation = 3.dp,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                CharacterAvatar(card.avatarRef, 48.dp)
                                                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                                    Text(
                                                        "${card.fullName} (${card.designation})",
                                                        fontWeight = FontWeight.Bold,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                    )
                                                    Text(
                                                        "${card.factionLabel} • ${card.role}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = cardAccent,
                                                    )
                                                }
                                            }
                                            Text(
                                                card.tagline,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(
                                                    onClick = { summonRosterCard(card, emulateOnTessa = false) },
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text(if (alreadyAdded) "Open Tab" else "Summon & Chat")
                                                }
                                                OutlinedButton(
                                                    onClick = { summonRosterCard(card, emulateOnTessa = true) },
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text("Via Tessa 32B")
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
