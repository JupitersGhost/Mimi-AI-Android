package com.chirasu.mimiai.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.CharacterEntity
import com.chirasu.mimiai.data.CharacterModeEntity
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.canText
import com.chirasu.mimiai.ui.components.CharacterAvatar
import com.chirasu.mimiai.ui.components.ColorPickerDialog
import com.chirasu.mimiai.ui.hexColor
import com.chirasu.mimiai.util.AvatarStore
import com.chirasu.mimiai.util.SpeechOutput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CharacterEditorScreen(nav: NavHostController, characterIdArg: String) {
    val isNew = characterIdArg == "new"
    val workingId = remember(characterIdArg) { if (isNew) "character_${UUID.randomUUID()}" else characterIdArg }
    val existing by AppGraph.db.characterDao().observeById(workingId).collectAsStateWithLifecycle(initialValue = null)
    val modes by AppGraph.db.characterDao().observeModes(workingId).collectAsStateWithLifecycle(initialValue = emptyList())
    val routes by AppGraph.db.routeDao().observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var name by remember { mutableStateOf(if (isNew) "New Character" else "") }
    var corePrompt by remember { mutableStateOf("") }
    var modifier by remember { mutableStateOf("") }
    var preferredRoute by remember { mutableStateOf(BuiltIns.ROUTE_ROG) }
    var modelOverride by remember { mutableStateOf("") }
    var temperature by remember { mutableStateOf(0.7f) }
    var topP by remember { mutableStateOf(0.9f) }
    var maxTokens by remember { mutableStateOf("1024") }
    var defaultEffort by remember { mutableStateOf(false) }
    var avatarRef by remember { mutableStateOf("res:mimi_avatar") }
    var primary by remember { mutableStateOf("#A87CFF") }
    var secondary by remember { mutableStateOf("#D7C4FF") }
    var accent by remember { mutableStateOf("#7BE7FF") }
    var background by remember { mutableStateOf("#100B1D") }
    var surface by remember { mutableStateOf("#211733") }
    var routeMenu by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var voiceName by remember { mutableStateOf<String?>(null) }
    var voiceMenu by remember { mutableStateOf(false) }
    val voices by SpeechOutput.voices.collectAsStateWithLifecycle()
    val ttsReady by SpeechOutput.ready.collectAsStateWithLifecycle()
    val promptOverride by AppGraph.preferences.promptOverride.collectAsStateWithLifecycle(initialValue = false)
    // The engine may not have been warmed yet if the app was restored straight into this screen.
    LaunchedEffect(Unit) { SpeechOutput.init(context, AppGraph.preferences.ttsEngine.first()) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(existing) {
        val c = existing ?: return@LaunchedEffect
        if (!loaded) {
            name = c.name
            corePrompt = c.corePrompt
            modifier = c.behaviorModifier
            preferredRoute = c.preferredRouteId
            modelOverride = c.modelOverride.orEmpty()
            temperature = c.temperature.toFloat()
            topP = c.topP.toFloat()
            maxTokens = c.maxTokens.toString()
            defaultEffort = c.defaultEffort
            avatarRef = c.avatarRef
            primary = c.primaryHex
            secondary = c.secondaryHex
            accent = c.accentHex
            background = c.backgroundHex
            surface = c.surfaceHex
            voiceName = c.voiceName
            loaded = true
        }
    }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) runCatching { avatarRef = AvatarStore.import(context, uri) }
    }

    fun saveCharacter() {
        scope.launch {
            val builtIn = existing?.isBuiltIn == true
            AppGraph.db.characterDao().upsert(
                CharacterEntity(
                    id = workingId,
                    name = name.trim().ifBlank { "Character" },
                    // Built-in prompts stay protected unless the override switch is on.
                    corePrompt = if (builtIn && !promptOverride) existing!!.corePrompt else corePrompt.trim(),
                    behaviorModifier = modifier.trim(),
                    preferredRouteId = preferredRoute,
                    modelOverride = modelOverride.trim().ifBlank { null },
                    temperature = temperature.toDouble(),
                    topP = topP.toDouble(),
                    maxTokens = maxTokens.toIntOrNull()?.coerceIn(64, 8192) ?: 1024,
                    defaultEffort = defaultEffort,
                    avatarRef = avatarRef,
                    primaryHex = primary,
                    secondaryHex = secondary,
                    accentHex = accent,
                    backgroundHex = background,
                    surfaceHex = surface,
                    isBuiltIn = builtIn,
                    sortOrder = existing?.sortOrder ?: 100,
                    voiceName = voiceName,
                )
            )
            // Saving the character is an explicit statement of intent, so drop any per-chat
            // overrides that would otherwise keep shadowing it.
            AppGraph.db.conversationDao().clearRouteOverrides(workingId)
            AppGraph.db.conversationDao().clearEffortOverrides(workingId)
            if (isNew) nav.navigateUp() else snackbar.showSnackbar("Saved")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isNew) "Create character" else "${existing?.name ?: name} settings") },
                navigationIcon = { IconButton(onClick = { nav.navigateUp() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { inner ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(inner).padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    CharacterAvatar(avatarRef, 78.dp)
                    Column(Modifier.padding(start = 14.dp)) {
                        Button(onClick = { avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                            Icon(Icons.Rounded.Image, null)
                            Text(" Avatar")
                        }
                        Text("Custom uploads are copied into Mimi-AI private storage.", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            item { OutlinedTextField(name, { name = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth(), enabled = existing?.isBuiltIn != true) }
            item {
                Text("Identity & prompt", fontWeight = FontWeight.Bold)
                val builtInLocked = existing?.isBuiltIn == true && !promptOverride
                if (builtInLocked) {
                    OutlinedTextField(
                        value = existing?.corePrompt.orEmpty(),
                        onValueChange = {},
                        label = { Text("Protected core prompt") },
                        readOnly = true,
                        modifier = Modifier.fillMaxWidth().height(180.dp),
                    )
                    Text(
                        "Enable Prompt override in Settings to edit this.",
                        style = MaterialTheme.typography.labelSmall,
                    )
                } else if (existing?.isBuiltIn == true) {
                    val default = BuiltIns.defaultCorePrompt(workingId)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (default != null && corePrompt.trim() != default.trim()) "Core prompt · MODIFIED"
                            else "Core prompt · default",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f),
                        )
                        if (default != null) {
                            TextButton(onClick = {
                                corePrompt = default
                                scope.launch { snackbar.showSnackbar("Reset to default — press Save to apply") }
                            }) { Text("Reset to default") }
                        }
                    }
                    OutlinedTextField(
                        value = corePrompt,
                        onValueChange = { corePrompt = it },
                        label = { Text("Core prompt (override active)") },
                        modifier = Modifier.fillMaxWidth().height(220.dp),
                    )
                } else {
                    OutlinedTextField(
                        value = corePrompt,
                        onValueChange = { corePrompt = it },
                        label = { Text("System / core prompt") },
                        modifier = Modifier.fillMaxWidth().height(220.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (workingId == BuiltIns.CHARACTER_TESSA && modifier.contains("[ACTIVE EMULATED CHARACTER CARD:")) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Card Emulation loaded in Behavior Tuning",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                modifier = ""
                                saveCharacter()
                            }) { Text("Restore Pure Tessa") }
                        }
                    }
                }
                OutlinedTextField(
                    value = modifier,
                    onValueChange = { modifier = it },
                    label = { Text(if (existing?.isBuiltIn == true) "Behavior tuning (editable)" else "Additional behavior instructions") },
                    modifier = Modifier.fillMaxWidth().height(130.dp),
                )
            }
            item {
                Text("Preferred backend (applies immediately)", fontWeight = FontWeight.Bold)
                Surface(shape = RoundedCornerShape(12.dp), tonalElevation = 2.dp) {
                    Column(Modifier.fillMaxWidth().padding(10.dp)) {
                        BoxWithMenu(
                            label = routes.firstOrNull { it.id == preferredRoute }?.displayName ?: "Choose backend",
                            expanded = routeMenu,
                            onExpanded = { routeMenu = it },
                        ) {
                            routes.filter { it.isEnabled && it.canText }.forEach { route ->
                                val bType = when (route.backendType) {
                                    "OLLAMA" -> "Ollama"
                                    "ONBOARD" -> "Onboard (Gemini Nano)"
                                    "LOCAL_GGUF" -> "On-Device GGUF"
                                    "SMART_AUTO" -> "Smart Auto Router"
                                    "AUTO" -> "MoE Consensus"
                                    else -> "llama.cpp"
                                }
                                DropdownMenuItem(text = { Text("${route.displayName} • $bType") }, onClick = {
                                    preferredRoute = route.id
                                    routeMenu = false
                                    // Persist immediately for existing characters. Requiring a
                                    // trip to the bottom "Save character" button made backend
                                    // switches look like they did nothing.
                                    if (!isNew) scope.launch {
                                        AppGraph.db.characterDao().getById(workingId)?.let { c ->
                                            AppGraph.db.characterDao().update(c.copy(preferredRouteId = route.id))
                                        }
                                        AppGraph.db.conversationDao().clearRouteOverrides(workingId)
                                        snackbar.showSnackbar("Backend set to ${route.displayName}")
                                    }
                                })
                            }
                        }
                        OutlinedTextField(
                            modelOverride,
                            { modelOverride = it },
                            label = { Text("Model override (Ollama; blank = route default)") },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            singleLine = true,
                        )
                    }
                }
            }
            item {
                Text("Generation", fontWeight = FontWeight.Bold)
                Text("Temperature ${"%.2f".format(temperature)}")
                Slider(temperature, { temperature = it }, valueRange = 0f..1.5f)
                Text("Top P ${"%.2f".format(topP)}")
                Slider(topP, { topP = it }, valueRange = 0.1f..1f)
                OutlinedTextField(maxTokens, { maxTokens = it.filter(Char::isDigit) }, label = { Text("Max output tokens") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(defaultEffort, { defaultEffort = it })
                    Text(" Default Effort / Think", Modifier.padding(start = 8.dp))
                }
            }
            item {
                Text("Voice", fontWeight = FontWeight.Bold)
                val selectedVoice = voices.firstOrNull { it.name == voiceName }
                Text(
                    when {
                        !ttsReady -> "Speech engine still starting…"
                        voices.isEmpty() -> "No installed voices for your language. Check Settings → Voice engine."
                        else -> "${voices.size} installed voices. Previewing also applies the voice."
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        Button(onClick = { voiceMenu = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(selectedVoice?.label ?: "Engine default", maxLines = 1)
                        }
                        DropdownMenu(expanded = voiceMenu, onDismissRequest = { voiceMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Engine default") },
                                onClick = {
                                    voiceName = null
                                    voiceMenu = false
                                    SpeechOutput.speakOnDevice("Engine default voice.", null, -1L, flush = true)
                                },
                            )
                            voices.forEach { v ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(v.label)
                                            Text(v.detail, style = MaterialTheme.typography.labelSmall)
                                        }
                                    },
                                    onClick = {
                                        voiceName = v.name
                                        voiceMenu = false
                                        // Speak on pick so you hear the difference immediately.
                                        SpeechOutput.speakOnDevice(
                                            "Hello. This is ${name.trim().ifBlank { "your character" }}.",
                                            v.name, -1L, flush = true,
                                        )
                                    },
                                )
                            }
                        }
                    }
                    Button(onClick = {
                        val spoke = SpeechOutput.speakOnDevice(
                            "Hello. This is ${name.trim().ifBlank { "your character" }}.",
                            voiceName, -1L, flush = true,
                        )
                        if (!spoke) scope.launch {
                            snackbar.showSnackbar("Speech engine not ready — check Settings → Voice")
                        }
                    }) { Text("Preview") }
                }
                Text(
                    "Remember to Save so this character keeps the voice.",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            item {
                Text("Theme", fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ColorField("Primary", primary, { primary = it }, Modifier.weight(1f))
                    ColorField("Accent", accent, { accent = it }, Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ColorField("Background", background, { background = it }, Modifier.weight(1f))
                    ColorField("Surface", surface, { surface = it }, Modifier.weight(1f))
                }
                ColorField("Secondary", secondary, { secondary = it }, Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    listOf(primary, secondary, accent, background, surface).forEach { hex ->
                        Spacer(Modifier.weight(1f).height(32.dp).background(hexColor(hex, Color.Gray), RoundedCornerShape(8.dp)))
                    }
                }
            }
            if (!isNew) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Modes", fontWeight = FontWeight.Bold)
                        if (existing?.isBuiltIn != true) {
                            TextButton(onClick = {
                                scope.launch {
                                    AppGraph.db.characterDao().upsertMode(
                                        CharacterModeEntity(
                                            id = "mode_${UUID.randomUUID()}",
                                            characterId = workingId,
                                            name = "New mode",
                                            promptOverlay = "",
                                            sortOrder = modes.size,
                                        )
                                    )
                                }
                            }) {
                                Icon(Icons.Rounded.Add, null)
                                Text(" Add mode")
                            }
                        }
                    }
                }
                items(modes, key = { it.id }) { m ->
                    ModeEditorCard(
                        mode = m,
                        isBuiltInCharacter = existing?.isBuiltIn == true,
                        promptLocked = existing?.isBuiltIn == true && !promptOverride,
                        snackbar = snackbar,
                        promptOverride = promptOverride,
                    )
                }
            }
            item {
                Button(onClick = { saveCharacter() }, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                    Text(if (isNew) "Create character" else "Save character")
                }
            }
        }
    }
}

@Composable
private fun BoxWithMenu(
    label: String,
    expanded: Boolean,
    onExpanded: (Boolean) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    androidx.compose.foundation.layout.Box {
        Button(onClick = { onExpanded(true) }) { Text(label) }
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpanded(false) }, content = content)
    }
}

@Composable
private fun ColorField(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier) {
    var pickerOpen by remember { mutableStateOf(false) }
    OutlinedTextField(
        value,
        onChange,
        label = { Text(label) },
        modifier = modifier,
        singleLine = true,
        // Tap the swatch to open the wheel; the hex field still works for typing exact values.
        trailingIcon = {
            Box(
                Modifier
                    .padding(end = 6.dp)
                    .size(26.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(hexColor(value, Color.Gray))
                    .border(1.dp, MaterialTheme.colorScheme.onSurfaceVariant, RoundedCornerShape(7.dp))
                    .clickable { pickerOpen = true }
            )
        },
    )
    if (pickerOpen) {
        ColorPickerDialog(
            title = label,
            initialHex = value,
            onDismiss = { pickerOpen = false },
            onConfirm = { picked -> onChange(picked); pickerOpen = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModeEditorCard(
    mode: CharacterModeEntity,
    isBuiltInCharacter: Boolean,
    promptLocked: Boolean,
    snackbar: SnackbarHostState,
    promptOverride: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var name by remember(mode.id, mode.name) { mutableStateOf(mode.name) }
    var prompt by remember(mode.id, mode.promptOverlay) { mutableStateOf(mode.promptOverlay) }
    var avatar by remember(mode.id, mode.avatarRef) { mutableStateOf(mode.avatarRef) }
    var temp by remember(mode.id, mode.temperatureOverride) { mutableStateOf((mode.temperatureOverride ?: 0.7).toFloat()) }
    var topP by remember(mode.id, mode.topPOverride) { mutableStateOf((mode.topPOverride ?: 0.9).toFloat()) }
    var maxTokens by remember(mode.id, mode.maxTokensOverride) { mutableStateOf((mode.maxTokensOverride ?: 1024).toString()) }
    // Nullable on purpose: null means "inherit the character's Default Effort". The old plain
    // Switch could only ever write true/false, which made the character-level setting dead.
    var effort by remember(mode.id, mode.effortOverride) { mutableStateOf(mode.effortOverride) }
    var primary by remember(mode.id, mode.primaryHex) { mutableStateOf(mode.primaryHex.orEmpty()) }
    var secondary by remember(mode.id, mode.secondaryHex) { mutableStateOf(mode.secondaryHex.orEmpty()) }
    var accent by remember(mode.id, mode.accentHex) { mutableStateOf(mode.accentHex.orEmpty()) }
    var background by remember(mode.id, mode.backgroundHex) { mutableStateOf(mode.backgroundHex.orEmpty()) }
    var surface by remember(mode.id, mode.surfaceHex) { mutableStateOf(mode.surfaceHex.orEmpty()) }
    var expanded by remember(mode.id) { mutableStateOf(false) }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) runCatching { avatar = AvatarStore.import(context, uri) }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CharacterAvatar(avatar, 48.dp)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(name, fontWeight = FontWeight.SemiBold)
                    Text(if (promptLocked) "Protected mode identity • parameters editable" else if (isBuiltInCharacter) "Built-in mode • override active" else "Custom mode", style = MaterialTheme.typography.labelSmall)
                }
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Close" else "Edit") }
            }
            if (expanded) {
                OutlinedTextField(name, { name = it }, label = { Text("Mode name") }, enabled = !isBuiltInCharacter, modifier = Modifier.fillMaxWidth())
                val defaultOverlay = BuiltIns.defaultOverlay(mode.id)
                if (promptOverride && defaultOverlay != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (prompt.trim() != defaultOverlay.trim()) "Overlay · MODIFIED" else "Overlay · default",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            prompt = defaultOverlay
                            scope.launch { snackbar.showSnackbar("Reset to default — press Save mode to apply") }
                        }) { Text("Reset to default") }
                    }
                }
                OutlinedTextField(
                    prompt,
                    { prompt = it },
                    label = { Text(if (promptOverride) "Mode prompt overlay (override active)" else "Mode prompt overlay") },
                    readOnly = promptLocked,
                    modifier = Modifier.fillMaxWidth().height(150.dp).padding(top = 8.dp),
                )
                TextButton(onClick = { avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                    Icon(Icons.Rounded.Image, null)
                    Text(" Mode avatar")
                }
                Text("Temperature ${"%.2f".format(temp)}")
                Slider(temp, { temp = it }, valueRange = 0f..1.5f)
                Text("Top P ${"%.2f".format(topP)}")
                Slider(topP, { topP = it }, valueRange = 0.1f..1f)
                OutlinedTextField(
                    maxTokens,
                    { maxTokens = it.filter(Char::isDigit) },
                    label = { Text("Max output tokens") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Text("Effort / Think", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = effort == null,
                        onClick = { effort = null },
                        label = { Text("Inherit") },
                    )
                    FilterChip(
                        selected = effort == false,
                        onClick = { effort = false },
                        label = { Text("Off") },
                    )
                    FilterChip(
                        selected = effort == true,
                        onClick = { effort = true },
                        label = { Text("On") },
                    )
                }
                Text("Mode theme overrides", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                Text("Leave a color blank to inherit the character theme.", style = MaterialTheme.typography.labelSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ColorField("Primary", primary, { primary = it }, Modifier.weight(1f))
                    ColorField("Accent", accent, { accent = it }, Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ColorField("Background", background, { background = it }, Modifier.weight(1f))
                    ColorField("Surface", surface, { surface = it }, Modifier.weight(1f))
                }
                ColorField("Secondary", secondary, { secondary = it }, Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    listOf(primary, secondary, accent, background, surface).forEach { hex ->
                        Spacer(Modifier.weight(1f).height(24.dp).background(hexColor(hex, Color.Transparent), RoundedCornerShape(7.dp)))
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (!isBuiltInCharacter) {
                        IconButton(onClick = { scope.launch { AppGraph.db.characterDao().deleteMode(mode.id) } }) {
                            Icon(Icons.Rounded.Delete, "Delete mode")
                        }
                    }
                    Button(onClick = {
                        scope.launch {
                            AppGraph.db.characterDao().upsertMode(
                                mode.copy(
                                    name = if (isBuiltInCharacter) mode.name else name.trim().ifBlank { "Mode" },
                                    promptOverlay = if (promptLocked) mode.promptOverlay else prompt,
                                    avatarRef = avatar,
                                    primaryHex = primary.trim().ifBlank { null },
                                    secondaryHex = secondary.trim().ifBlank { null },
                                    accentHex = accent.trim().ifBlank { null },
                                    backgroundHex = background.trim().ifBlank { null },
                                    surfaceHex = surface.trim().ifBlank { null },
                                    temperatureOverride = temp.toDouble(),
                                    topPOverride = topP.toDouble(),
                                    maxTokensOverride = maxTokens.toIntOrNull()?.coerceIn(64, 8192) ?: 1024,
                                    effortOverride = effort,
                                )
                            )
                            snackbar.showSnackbar("Mode saved")
                        }
                    }) { Text("Save mode") }
                }
            }
        }
    }
}
