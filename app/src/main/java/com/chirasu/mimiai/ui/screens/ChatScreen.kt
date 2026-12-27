package com.chirasu.mimiai.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.chirasu.mimiai.MimiAiApp
import com.chirasu.mimiai.data.MessageEntity
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.TokenBudget
import com.chirasu.mimiai.ui.CharacterTheme
import com.chirasu.mimiai.ui.ChatViewModel
import com.chirasu.mimiai.ui.Destinations
import com.chirasu.mimiai.ui.components.CharacterAvatar
import com.chirasu.mimiai.ui.components.MainBottomBar
import com.chirasu.mimiai.ui.components.MarkdownMessage
import com.chirasu.mimiai.ui.components.PulseDot
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import com.chirasu.mimiai.ui.components.SearchCard
import com.chirasu.mimiai.ui.components.VisionCard
import com.chirasu.mimiai.ui.components.FleetStatusCard
import com.chirasu.mimiai.ui.components.MoeConsensusCard
import com.chirasu.mimiai.ui.components.parseMoeInfo
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.canText
import com.chirasu.mimiai.util.ImageRefs
import com.chirasu.mimiai.util.ImageStore
import com.chirasu.mimiai.util.SpeechInput
import com.chirasu.mimiai.util.SpeechOutput
import com.chirasu.mimiai.util.StreamingTtsBuffer
import kotlinx.coroutines.flow.first
import androidx.core.content.ContextCompat
import androidx.compose.runtime.DisposableEffect
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/**
 * Moves each run of fleet rows to just after the assistant reply that consumed them.
 * Returns the reordered list plus the ids of fleet cards to keep hidden because that reply is
 * still streaming. Hidden rows stay in the list (rendered empty) so scroll indices don't jump.
 */
internal fun placeFleetAfterReply(messages: List<MessageEntity>): Pair<List<MessageEntity>, Set<Long>> {
    if (messages.none { it.role == "fleet" }) return messages to emptySet()
    val out = ArrayList<MessageEntity>(messages.size)
    val hidden = HashSet<Long>()
    val buffer = ArrayList<MessageEntity>()
    for (m in messages) {
        when {
            m.role == "fleet" -> buffer += m
            m.role == "assistant" && buffer.isNotEmpty() -> {
                out += m
                if (m.isStreaming) buffer.forEach { hidden += it.id }
                out += buffer
                buffer.clear()
            }
            m.role == "user" && buffer.isNotEmpty() -> {
                // Orphaned results (reply deleted): keep them where they were.
                out += buffer
                buffer.clear()
                out += m
            }
            else -> out += m
        }
    }
    // Reply row not created/loaded yet: hold the cards back until it is.
    buffer.forEach { hidden += it.id }
    out += buffer
    return out to hidden
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(app: MimiAiApp, conversationId: String, nav: NavHostController) {
    val vm: ChatViewModel = viewModel(
        key = "chat_$conversationId",
        factory = ChatViewModel.factory(conversationId, app),
    )
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val bridgeRoom by vm.bridgeRoom.collectAsStateWithLifecycle()
    val messages by vm.messages.collectAsStateWithLifecycle()
    val character by vm.character.collectAsStateWithLifecycle()
    val mode by vm.mode.collectAsStateWithLifecycle()
    val modes by vm.modes.collectAsStateWithLifecycle()
    val characters by vm.characters.collectAsStateWithLifecycle()
    val routes by vm.routes.collectAsStateWithLifecycle()
    val effectiveRoute by vm.effectiveRoute.collectAsStateWithLifecycle()
    val statuses by vm.routeStatuses.collectAsStateWithLifecycle()
    val routeDetails by vm.routeDetails.collectAsStateWithLifecycle()
    val activeMemories by vm.activeMemories.collectAsStateWithLifecycle()
    val hasOlder by vm.hasOlderMessages.collectAsStateWithLifecycle()
    val totalMessages by vm.totalMessages.collectAsStateWithLifecycle()
    val rollCallSweeping by vm.rollCallSweeping.collectAsStateWithLifecycle()

    val ch = character ?: return
    CharacterTheme(ch, mode) {
        var input by remember { mutableStateOf("") }
        var characterMenu by remember { mutableStateOf(false) }
        var modeMenu by remember { mutableStateOf(false) }
        var routeMenu by remember { mutableStateOf(false) }
        var moreMenu by remember { mutableStateOf(false) }
        var renameOpen by remember { mutableStateOf(false) }
        var deleteOpen by remember { mutableStateOf(false) }
        var findOpen by remember { mutableStateOf(false) }
        var findQuery by remember { mutableStateOf("") }
        var searchSetupOpen by remember { mutableStateOf(false) }
        var pinDocsOpen by remember { mutableStateOf(false) }
        var contextBreakdownOpen by remember { mutableStateOf(false) }
        var bridgeRosterOpen by remember { mutableStateOf(false) }
        var tabJumpOpen by remember { mutableStateOf(false) }
        val isBridgeRoom = conversation?.isBridgeRoom == true
        val charactersById = remember(characters) { characters.associateBy { it.id } }
        val bridgeParticipants = remember(conversation, characters) {
            val conv = conversation
            if (conv != null && conv.isBridgeRoom) {
                com.chirasu.mimiai.network.OverseerBridgeEngine.resolveParticipants(conv, characters)
            } else {
                emptyList()
            }
        }
        val bridgeBadgeCount = remember(bridgeRoom, characters) {
            val br = bridgeRoom
            if (br == null) 1
            else com.chirasu.mimiai.network.OverseerBridgeEngine.resolveParticipants(br, characters).size
        }
        var inspectTelemetryMsg by remember { mutableStateOf<MessageEntity?>(null) }
        var runCodeSnippet by remember { mutableStateOf<Pair<String, String>?>(null) } // code to language
        val vaultDocs by AppGraph.db.knowledgeDao().observeDocs().collectAsStateWithLifecycle(initialValue = emptyList())
        val pinnedDocIds = remember(conversation?.pinnedDocIds) {
            conversation?.pinnedDocIds.orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }
        var pendingImages by remember { mutableStateOf<List<String>>(emptyList()) }
        var attachError by remember { mutableStateOf<String?>(null) }
        var attachMenu by remember { mutableStateOf(false) }
        var cameraTarget by remember { mutableStateOf<android.net.Uri?>(null) }
        // Read here as well as in the service: failing an attachment after the fact, with an
        // error card in the thread, is a worse answer than not offering the paperclip.
        val visionOn by AppGraph.preferences.visionEnabled
            .collectAsStateWithLifecycle(initialValue = true)
        var renameText by remember(conversation?.title) { mutableStateOf(conversation?.title.orEmpty()) }
        val listState = rememberLazyListState()
        val streaming = messages.any { it.isStreaming }
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val snackbar = remember { SnackbarHostState() }


        // Downscaling and copying happen here, on pick, rather than at send time — a 12MP photo
        // would otherwise land on a CPU-only vision node whole.
        fun attach(uris: List<android.net.Uri>) {
            val room = ImageRefs.MAX_PER_MESSAGE - pendingImages.size
            if (room <= 0) {
                attachError = "Up to ${ImageRefs.MAX_PER_MESSAGE} images per message."
                return
            }
            val added = mutableListOf<String>()
            var failure: String? = null
            uris.take(room).forEach { uri ->
                runCatching { ImageStore.import(context, uri) }
                    .onSuccess { added += it }
                    .onFailure { e -> failure = e.message ?: "Couldn't read that image" }
            }
            if (added.isNotEmpty()) pendingImages = pendingImages + added
            attachError = failure
        }

        val imagePicker = rememberLauncherForActivityResult(
            ActivityResultContracts.PickMultipleVisualMedia(ImageRefs.MAX_PER_MESSAGE)
        ) { uris -> if (uris.isNotEmpty()) attach(uris) }

        val cameraLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.TakePicture()
        ) { captured ->
            val uri = cameraTarget
            cameraTarget = null
            // A cancelled capture still returns here, just with captured = false.
            if (captured && uri != null) attach(listOf(uri))
        }

        // "At bottom" = the last (or second-to-last) item is visible. Auto-follow streaming only
        // while the user is already at the bottom; if they've scrolled up to read, don't yank.
        val atBottom by remember {
            derivedStateOf {
                val info = listState.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull()
                last == null || last.index >= info.totalItemsCount - 2
            }
        }

        // A "load earlier" header shifts every index by one.
        val headerOffset = if (hasOlder && findQuery.isBlank()) 1 else 0
        LaunchedEffect(messages.size, messages.lastOrNull()?.content?.length, streaming) {
            if (messages.isNotEmpty() && atBottom && findQuery.isBlank()) {
                listState.animateScrollToItem(messages.lastIndex + headerOffset)
            }
        }

        // ---- Voice ----------------------------------------------------------------
        // Full transcript for export/share, independent of the paged view.
        fun buildTranscript(markdown: Boolean): String = buildString {
            val title = conversation?.title ?: "Chat"
            if (markdown) append("# ").append(title).append("\n\n") else append(title).append('\n')
            append(if (markdown) "*with " else "with ").append(ch.name)
            conversation?.createdAt?.let {
                append(" · ").append(
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
                )
            }
            append(if (markdown) "*\n\n" else "\n\n")
            messages
                .filter { it.role == "user" || it.role == "assistant" }
                .filter { it.error == null && !it.isStreaming && it.content.isNotBlank() }
                .forEach { m ->
                    val who = if (m.role == "user") "You"
                    else m.speakerCharacterId?.let { charactersById[it]?.name } ?: ch.name
                    if (markdown) append("**").append(who).append("**\n\n") else append(who).append(":\n")
                    append(m.content).append("\n\n")
                }
        }

        val exportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/markdown")
        ) { uri ->
            if (uri != null) scope.launch {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(buildTranscript(markdown = true).toByteArray())
                    }
                }
            }
        }

        val speechInput = remember { SpeechInput(context) }
        var listening by remember { mutableStateOf(false) }
        var conversationMode by remember { mutableStateOf(false) }
        var voiceError by remember { mutableStateOf<String?>(null) }
        val autoSpeak by AppGraph.preferences.autoSpeak.collectAsStateWithLifecycle(initialValue = false)
        val sttOnDevice by AppGraph.preferences.sttOnDevice.collectAsStateWithLifecycle(initialValue = true)
        val speakingId by SpeechOutput.speakingMessageId.collectAsStateWithLifecycle()
        val searchUrlPref by AppGraph.preferences.searchUrl.collectAsStateWithLifecycle(initialValue = "")
        val searchConfiguredForMenu = searchUrlPref.isNotBlank()
        val searchArmed by AppGraph.preferences.searchArmed.collectAsStateWithLifecycle(initialValue = true)

        DisposableEffect(Unit) {
            onDispose { speechInput.release(); SpeechOutput.stop() }
        }

        fun beginListening() {
            voiceError = null
            SpeechOutput.stop()
            listening = true
            speechInput.start(
                preferOnDevice = sttOnDevice,
                silenceMillis = if (conversationMode) 1_800L else 2_500L,
                onPartial = { input = it },
                onFinal = { text ->
                    listening = false
                    if (text.isNotBlank()) {
                        input = text
                        // Only conversation mode sends automatically; otherwise you review first.
                        if (conversationMode) { val t = input; input = ""; vm.send(t) }
                    }
                },
                onError = { listening = false; voiceError = it },
            )
        }

        val micPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) beginListening() else voiceError = "Microphone permission is required"
        }

        fun toggleMic() {
            if (listening) { speechInput.stop(); listening = false; return }
            SpeechOutput.stop()
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) beginListening() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        // Speak the reply as it streams, starting immediately on the first completed sentence.
        val lastMessage = messages.lastOrNull()
        var spokenUpTo by remember(lastMessage?.id) { mutableStateOf(0) }

        // Only messages that arrive AFTER this screen opened (or after voice was switched on)
        // get read aloud. Without this, enabling conversation mode immediately re-read whatever
        // was already on screen.
        var speechBaselineId by remember(conversationId) { mutableStateOf<Long?>(null) }
        LaunchedEffect(messages.isNotEmpty()) {
            if (speechBaselineId == null && messages.isNotEmpty()) {
                speechBaselineId = messages.last().id
            }
        }

        LaunchedEffect(lastMessage?.id, lastMessage?.content, lastMessage?.isStreaming, autoSpeak, conversationMode) {
            if (!autoSpeak && !conversationMode) return@LaunchedEffect
            val m = lastMessage ?: return@LaunchedEffect
            if (m.role != "assistant" || m.error != null) return@LaunchedEffect
            speechBaselineId?.let { if (m.id <= it) return@LaunchedEffect }
            val clean = StreamingTtsBuffer.sanitizeForSpeech(m.content, isStreaming = m.isStreaming)
            if (clean.length <= spokenUpTo) return@LaunchedEffect

            val speakerCharId = m.speakerCharacterId ?: ch.id
            val speakerVoice = m.speakerCharacterId?.let { charactersById[it]?.voiceName } ?: ch.voiceName
            while (spokenUpTo < clean.length) {
                val next = StreamingTtsBuffer.extractNextChunk(clean, spokenUpTo, isStreaming = m.isStreaming)
                    ?: break
                val spoke = SpeechOutput.speak(
                    text = next.spokenChunk,
                    voiceName = speakerVoice,
                    messageId = m.id,
                    flush = spokenUpTo == 0,
                    characterId = speakerCharId,
                )
                if (!spoke) break
                spokenUpTo = next.nextOffset
            }
        }

        // Conversation mode loop: reply finished + finished speaking -> listen again.
        var autoListenedFor by remember { mutableStateOf<Long?>(null) }
        LaunchedEffect(conversationMode, lastMessage?.id, lastMessage?.isStreaming, speakingId) {
            if (!conversationMode) return@LaunchedEffect
            val m = lastMessage ?: return@LaunchedEffect
            if (m.role != "assistant" || m.isStreaming || m.error != null) return@LaunchedEffect
            if (speakingId != null || listening) return@LaunchedEffect
            if (autoListenedFor == m.id) return@LaunchedEffect
            // Don't re-open the mic for a reply that predates conversation mode.
            speechBaselineId?.let { if (m.id <= it) return@LaunchedEffect }
            autoListenedFor = m.id
            // Persistent recognizer and USAGE_ASSISTANT audio routing settle fast.
            kotlinx.coroutines.delay(120)
            if (conversationMode && !listening) beginListening()
        }

        Scaffold(
            // Lift the whole scaffold (including the bottom nav bar) above the soft keyboard.
            // Applying imePadding to the inner content instead leaves the input floating a
            // nav-bar's height too high under edge-to-edge.
            modifier = Modifier.imePadding(),
            topBar = {
                TopAppBar(

                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                    title = {
                        Box {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.combinedClickable(onClick = { characterMenu = true }, onLongClick = { characterMenu = true })
                            ) {
                                CharacterAvatar(mode?.avatarRef ?: ch.avatarRef, 40.dp)
                                Column(Modifier.padding(start = 10.dp)) {
                                    Text(
                                        if (isBridgeRoom) "Overseer Bridge" else ch.name,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        PulseDot(statuses[effectiveRoute?.id])
                                        val subtitle = if (isBridgeRoom) {
                                            val names = bridgeParticipants.joinToString(" · ") {
                                                com.chirasu.mimiai.network.OverseerBridgeEngine.shortName(it)
                                            }
                                            if (bridgeParticipants.size <= 1) "$names • tap + Invite"
                                            else "$names (${bridgeParticipants.size})"
                                        } else {
                                            effectiveRoute?.displayName ?: "No backend"
                                        }
                                        Text(
                                            subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            modifier = Modifier.padding(start = 6.dp),
                                        )
                                    }
                                }
                            }
                            DropdownMenu(expanded = characterMenu, onDismissRequest = { characterMenu = false }) {
                                characters.forEach { c ->
                                    DropdownMenuItem(
                                        text = { Text(c.name) },
                                        leadingIcon = { CharacterAvatar(c.avatarRef, 30.dp) },
                                        onClick = {
                                            characterMenu = false
                                            vm.createOrOpenForCharacter(c.id) { id -> nav.navigate(Destinations.chat(id)) }
                                        },
                                    )
                                }
                            }
                        }
                    },
                    actions = {
                        if (modes.isNotEmpty()) {
                            Box {
                                TextButton(onClick = { modeMenu = true }) { Text(mode?.name ?: "Mode") }
                                DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                                    modes.forEach { m ->
                                        DropdownMenuItem(text = { Text(m.name) }, onClick = {
                                            modeMenu = false
                                            vm.setMode(m.id)
                                        })
                                    }
                                }
                            }
                        }
                        Box {
                            IconButton(onClick = { moreMenu = true }) { Icon(Icons.Rounded.MoreVert, null) }
                            DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("New chat") },
                                    leadingIcon = { Icon(Icons.Rounded.Add, null) },
                                    onClick = {
                                        moreMenu = false
                                        vm.newChat { nav.navigate(Destinations.chat(it)) }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Rename chat") },
                                    leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                                    onClick = { moreMenu = false; renameOpen = true },
                                )
                                DropdownMenuItem(
                                    text = { Text("${ch.name} memories") },
                                    leadingIcon = { Icon(Icons.Rounded.Memory, null) },
                                    onClick = { moreMenu = false; nav.navigate(Destinations.memories(ch.id)) },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (pinnedDocIds.isEmpty()) "Pin Vault docs to chat"
                                            else "Pinned Vault docs (${pinnedDocIds.size})"
                                        )
                                    },
                                    leadingIcon = { Icon(Icons.Rounded.FolderOpen, null) },
                                    onClick = { moreMenu = false; pinDocsOpen = true },
                                )
                                DropdownMenuItem(
                                    text = { Text("Character settings") },
                                    leadingIcon = { Icon(Icons.Rounded.Tune, null) },
                                    onClick = { moreMenu = false; nav.navigate(Destinations.character(ch.id)) },
                                )
                                if (!isBridgeRoom) {
                                    val aware = conversation?.bridgeAware == true
                                    DropdownMenuItem(
                                        text = {
                                            Text(if (aware) "Bridge awareness: ON" else "Bridge awareness: OFF")
                                        },
                                        leadingIcon = { Icon(Icons.Rounded.AccountTree, null) },
                                        onClick = {
                                            moreMenu = false
                                            vm.setBridgeAware(!aware)
                                            scope.launch {
                                                snackbar.showSnackbar(
                                                    if (!aware) "${ch.name} can now see recent Overseer Bridge highlights"
                                                    else "${ch.name}'s personal chat is isolated from the Bridge"
                                                )
                                            }
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Find in chat") },
                                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                                    onClick = { moreMenu = false; findOpen = true },
                                )
                                DropdownMenuItem(
                                    text = { Text("Share chat") },
                                    leadingIcon = { Icon(Icons.Rounded.Share, null) },
                                    onClick = {
                                        moreMenu = false
                                        val send = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, conversation?.title ?: "Mimi-AI chat")
                                            putExtra(Intent.EXTRA_TEXT, buildTranscript(markdown = false))
                                        }
                                        context.startActivity(Intent.createChooser(send, "Share chat"))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Export as Markdown") },
                                    leadingIcon = { Icon(Icons.Rounded.Download, null) },
                                    onClick = {
                                        moreMenu = false
                                        val safe = (conversation?.title ?: "chat")
                                            .replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifBlank { "chat" }
                                        exportLauncher.launch("$safe.md")
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Delete chat") },
                                    leadingIcon = { Icon(Icons.Rounded.Delete, null) },
                                    onClick = { moreMenu = false; deleteOpen = true },
                                )
                            }
                        }
                    },
                )
            },
            bottomBar = { MainBottomBar(nav, "chat", conversationId) },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { inner ->

            Column(
                Modifier.fillMaxSize().padding(inner)
            ) {
                // Shared Overseer Bridge + Personal 1:1 Character Tabs (120 FPS LazyRow + instant Search Jumper)
                val orderedTabCharacters = remember(characters, ch.id, isBridgeRoom) {
                    if (isBridgeRoom || characters.isEmpty()) characters
                    else {
                        val active = characters.firstOrNull { it.id == ch.id }
                        if (active != null && characters.indexOf(active) > 4) {
                            // Pin currently open character right after the core 4 so its selected chip is immediately visible!
                            val core = characters.take(4)
                            val rest = characters.drop(4).filter { it.id != active.id }
                            core + active + rest
                        } else {
                            characters
                        }
                    }
                }
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    item(key = "tab_bridge") {
                        FilterChip(
                            selected = isBridgeRoom,
                            onClick = {
                                if (!isBridgeRoom) {
                                    vm.openBridgeRoom { id ->
                                        nav.navigate(Destinations.chat(id)) { launchSingleTop = true }
                                    }
                                }
                            },
                            label = {
                                Text(
                                    if (bridgeBadgeCount > 1) "✦ Bridge · $bridgeBadgeCount"
                                    else "✦ Bridge"
                                )
                            },
                        )
                    }
                    if (characters.size > 6) {
                        item(key = "tab_jump_search") {
                            FilterChip(
                                selected = false,
                                onClick = { tabJumpOpen = true },
                                leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(16.dp)) },
                                label = { Text("${characters.size}") },
                            )
                        }
                    }
                    items(orderedTabCharacters, key = { "tab_${it.id}" }) { tabChar ->
                        val tabSelected = !isBridgeRoom && ch.id == tabChar.id
                        FilterChip(
                            selected = tabSelected,
                            onClick = {
                                if (!tabSelected) {
                                    vm.createOrOpenForCharacter(tabChar.id) { id ->
                                        nav.navigate(Destinations.chat(id)) { launchSingleTop = true }
                                    }
                                }
                            },
                            leadingIcon = { CharacterAvatar(tabChar.avatarRef, 20.dp) },
                            label = {
                                Text(com.chirasu.mimiai.network.OverseerBridgeEngine.shortName(tabChar))
                            },
                        )
                    }
                }

                // Overseer Bridge Roster, @Mention Shortcuts & Banter Cap Strip
                if (isBridgeRoom) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        bridgeParticipants.forEach { participant ->
                            val short = com.chirasu.mimiai.network.OverseerBridgeEngine.shortName(participant)
                            Surface(
                                color = com.chirasu.mimiai.ui.hexColor(participant.primaryHex, MaterialTheme.colorScheme.primary)
                                    .copy(alpha = 0.16f),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.clickable {
                                    val mention = "@$short "
                                    if (!input.startsWith(mention, ignoreCase = true)) {
                                        input = mention + input
                                    }
                                },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    CharacterAvatar(participant.avatarRef, 18.dp)
                                    Text(
                                        "@$short",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = com.chirasu.mimiai.ui.hexColor(participant.primaryHex, MaterialTheme.colorScheme.primary),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = if (rollCallSweeping || streaming) 0.35f else 0.72f),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.clickable(enabled = !rollCallSweeping && !streaming) {
                                vm.triggerBridgeRollCall { msg ->
                                    if (msg.isNotBlank()) scope.launch { snackbar.showSnackbar(msg) }
                                }
                            },
                        ) {
                            Text(
                                if (rollCallSweeping) "📡 Sweeping…" else "📡 Roll Call",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.clickable { bridgeRosterOpen = true },
                        ) {
                            Text(
                                "+ Invite",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.clickable { vm.cycleBridgeBanterLimit() },
                        ) {
                            Text(
                                com.chirasu.mimiai.network.OverseerBridgeEngine.banterLabel(conversation?.banterLimit ?: 2),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }

                // FlowRow, not a horizontally scrolling Row: with four controls the Search chip
                // ended up off the right edge of the screen — present but undiscoverable.
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box {
                        // Show when this chat is pinned to a backend that differs from the
                        // character's preferred one — otherwise editing the character looks broken.
                        val routeOverridden = conversation?.routeOverrideId != null
                        TextButton(onClick = {
                            routeMenu = true
                            scope.launch { runCatching { AppGraph.routeMonitor.checkAll() } }
                        }) {
                            Text(
                                (effectiveRoute?.displayName ?: "Backend") +
                                    if (routeOverridden) " • this chat" else ""
                            )
                        }
                        DropdownMenu(expanded = routeMenu, onDismissRequest = { routeMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Use preferred (${routes.firstOrNull { it.id == ch.preferredRouteId }?.displayName ?: "route"})") },
                                onClick = { routeMenu = false; vm.setRouteOverride(null) },
                            )
                            routes.filter { it.isEnabled && it.canText }.forEach { r ->
                                DropdownMenuItem(
                                    text = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            PulseDot(statuses[r.id])
                                            Text(r.displayName, Modifier.padding(start = 8.dp))
                                        }
                                    },
                                    onClick = { routeMenu = false; vm.setRouteOverride(r.id) },
                                )
                            }
                        }
                    }
                    val defaultEffort = mode?.effortOverride ?: ch.defaultEffort
                    val effort = conversation?.effortOverride ?: defaultEffort
                    // Live capability from the health check: llama.cpp /props template, Ollama
                    // /api/show capabilities. false = model can't think, gray the chip out.
                    // Route override beats detection, matching what generation will actually do.
                    val thinkingSupport = when (effectiveRoute?.thinkingSupport) {
                        "on" -> true
                        "off" -> false
                        else -> routeDetails[effectiveRoute?.id]?.supportsThinking
                    }
                    // Arms search; SearchIntent still decides per message whether one is warranted.
                    FilterChip(
                        selected = searchArmed && searchConfiguredForMenu,
                        // Never a dead control: unconfigured, it opens setup right here rather
                        // than greying out with no hint that Settings is where you'd fix it.
                        onClick = {
                            if (searchConfiguredForMenu) {
                                scope.launch { AppGraph.preferences.setSearchArmed(!searchArmed) }
                            } else searchSetupOpen = true
                        },
                        label = {
                            Text(
                                when {
                                    !searchConfiguredForMenu -> "🔍 Set up search"
                                    searchArmed -> "🔍 Search ON"
                                    else -> "🔍 Search OFF"
                                }
                            )
                        },
                    )
                    FilterChip(
                        selected = conversationMode,
                        onClick = {
                            conversationMode = !conversationMode
                            if (conversationMode) {
                                autoListenedFor = null
                                if (!listening) toggleMic()
                            } else {
                                speechInput.stop(); listening = false; SpeechOutput.stop()
                            }
                        },
                        label = { Text(if (conversationMode) "🎙 Conversation ON" else "🎙 Conversation") },
                    )
                    FilterChip(
                        selected = effort && thinkingSupport != false,
                        enabled = thinkingSupport != false,
                        onClick = { vm.setEffort(!effort) },
                        label = {
                            Text(
                                when {
                                    thinkingSupport == false -> "✦ Think N/A"
                                    effort -> "✦ Effort ON"
                                    else -> "✦ Effort OFF"
                                }
                            )
                        },
                    )
                }

                if (findOpen) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = findQuery,
                            onValueChange = { findQuery = it },
                            placeholder = { Text("Find in this chat") },
                            leadingIcon = { Icon(Icons.Rounded.Search, null) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { findOpen = false; findQuery = "" }) {
                            Icon(Icons.Rounded.Close, "Close find")
                        }
                    }
                }

                val shown = remember(messages, findQuery) {
                    if (findQuery.isBlank()) messages
                    else messages.filter {
                        it.role != "search" && it.role != "sre_plan" && it.content.contains(findQuery, ignoreCase = true)
                    }
                }
                if (findQuery.isNotBlank()) {
                    Text(
                        "${shown.size} of $totalMessages messages match",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
                // Fleet cards are stored before the reply (they're prompt material) but are
                // shown after it, and only once she's finished — like an assistant that went
                // and checked, then handed over the details.
                val (ordered, hiddenFleet) = remember(shown) { placeFleetAfterReply(shown) }

                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        if (hasOlder && findQuery.isBlank()) {
                            item(key = "load_older") {
                                TextButton(
                                    onClick = { vm.loadOlder() },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("Load earlier messages ($totalMessages total)") }
                            }
                        }
                        // Re-describing rebuilds the tail of the thread, so it is only offered
                        // on the newest user message.
                        val newestUserId = shown.lastOrNull { it.role == "user" }?.id
                        items(ordered, key = { it.id }) { msg ->
                            if (msg.role == "search") {
                                SearchCard(msg.content)
                                return@items
                            }
                            if (msg.role == "vision") {
                                VisionCard(msg.content)
                                return@items
                            }
                            if (msg.role == "sre_plan") {
                                com.chirasu.mimiai.ui.components.SrePlanCard(msg.content, messageId = msg.id)
                                return@items
                            }
                            if (msg.role == "fleet") {
                                androidx.compose.animation.AnimatedVisibility(
                                    visible = msg.id !in hiddenFleet,
                                    enter = androidx.compose.animation.fadeIn() + androidx.compose.animation.expandVertically(),
                                ) {
                                    FleetStatusCard(msg.content, messageId = msg.id)
                                }
                                return@items
                            }
                            val bubbleSpeaker = msg.speakerCharacterId?.let { charactersById[it] } ?: ch
                            val bubbleAvatarRef = if (bubbleSpeaker.id == ch.id && msg.modeId != null) {
                                modes.firstOrNull { it.id == msg.modeId }?.avatarRef ?: bubbleSpeaker.avatarRef
                            } else {
                                bubbleSpeaker.avatarRef
                            }
                            val bubbleAccentColor = if (isBridgeRoom && bubbleSpeaker.id != ch.id) {
                                com.chirasu.mimiai.ui.hexColor(bubbleSpeaker.primaryHex, MaterialTheme.colorScheme.primary)
                            } else {
                                null
                            }
                            MessageBubble(
                                msg = msg,
                                characterName = bubbleSpeaker.name,
                                avatarRef = bubbleAvatarRef,
                                speakerAccentColor = bubbleAccentColor,
                                onRegenerate = { vm.regenerate(msg.id) },
                                onDelete = {
                                    vm.deleteMessage(msg.id)
                                    scope.launch { snackbar.showSnackbar("Message deleted from logs & memory") }
                                },
                                onEdit = { updated -> vm.editAndRegenerate(msg.id, updated) },
                                onRemember = {
                                    val clean = parseMoeInfo(msg.content).cleanContent.ifBlank { msg.content }
                                    vm.rememberMessage(bubbleSpeaker.id, clean)
                                    scope.launch { snackbar.showSnackbar("Pinned to ${bubbleSpeaker.name}'s memories! (◕‿◕)✨") }
                                },
                                onRegenerateWithSearch = { vm.regenerateWithSearch(msg.id) },
                                onRedescribe = { vm.redescribe(msg.id) },
                                canRedescribe = msg.id == newestUserId &&
                                    ImageRefs.decode(msg.imageRef).isNotEmpty(),
                                searchAvailable = searchConfiguredForMenu,
                                routeName = msg.routeId?.let { id -> routes.firstOrNull { it.id == id }?.displayName },
                                preferredRouteId = conversation?.routeOverrideId ?: bubbleSpeaker.preferredRouteId,
                                isSpeaking = speakingId == msg.id,
                                onSpeak = {
                                    if (speakingId == msg.id) SpeechOutput.stop()
                                    else {
                                        val clean = parseMoeInfo(msg.content).cleanContent.ifBlank { msg.content }
                                        SpeechOutput.speak(
                                            text = SpeechOutput.speakable(clean),
                                            voiceName = bubbleSpeaker.voiceName,
                                            messageId = msg.id,
                                            flush = true,
                                            characterId = bubbleSpeaker.id,
                                        )
                                    }
                                },
                                onInspectTelemetry = { inspectTelemetryMsg = msg },
                                onForkFromHere = {
                                    vm.forkConversationAt(msg.id) { forkedId ->
                                        nav.navigate(Destinations.chat(forkedId))
                                    }
                                },
                                onSaveCodeToVault = { code, lang ->
                                    vm.saveSnippetToVault("${bubbleSpeaker.name} ${lang.ifBlank { "code" }} snippet", code, lang) { statusMsg ->
                                        scope.launch { snackbar.showSnackbar(statusMsg) }
                                    }
                                },
                                onRunCodeOnFleet = { code, lang ->
                                    runCodeSnippet = code to lang
                                },
                            )

                        }
                        if (isBridgeRoom && bridgeParticipants.size > 1 && ordered.isNotEmpty() && !streaming) {
                            item(key = "bridge_nudge_row") {
                                val lastSpeakerId = ordered.lastOrNull { it.role == "assistant" }?.speakerCharacterId
                                    ?: conversation?.characterId
                                val nudgeCandidates = bridgeParticipants.filter { it.id != lastSpeakerId }
                                    .ifEmpty { bridgeParticipants }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(top = 2.dp, bottom = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    nudgeCandidates.forEach { candidate ->
                                        val short = com.chirasu.mimiai.network.OverseerBridgeEngine.shortName(candidate)
                                        Surface(
                                            color = com.chirasu.mimiai.ui.hexColor(candidate.primaryHex, MaterialTheme.colorScheme.primary)
                                                .copy(alpha = 0.14f),
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.clickable {
                                                vm.nudgeBridgeSpeaker(candidate.id)
                                            },
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                            ) {
                                                CharacterAvatar(candidate.avatarRef, 16.dp)
                                                Text(
                                                    "Let $short reply",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = com.chirasu.mimiai.ui.hexColor(candidate.primaryHex, MaterialTheme.colorScheme.primary),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = !atBottom && ordered.isNotEmpty(),
                        modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp),
                    ) {
                        FloatingActionButton(
                            onClick = { scope.launch { listState.animateScrollToItem((ordered.lastIndex + headerOffset).coerceAtLeast(0)) } },
                            modifier = Modifier.size(44.dp),
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        ) { Icon(Icons.Rounded.ArrowDownward, "Scroll to latest") }
                    }
                }

                // Live per-device context window accounting — resolves each device's actual window
                // (manual override, server /props|/slots|/v1/models|/api/show, Local GGUF RAM budget,
                // NPU window, Smart Auto concrete target, or MoE active range) and anchors against
                // exact server usage tokens when reported.
                val autoFailover by AppGraph.preferences.autoFailover.collectAsStateWithLifecycle(initialValue = true)
                val lastAssistantTelemetry = remember(messages) {
                    messages.lastOrNull { it.role == "assistant" && !it.isStreaming && it.error == null && !it.telemetryJson.isNullOrBlank() }
                        ?.let { msg ->
                            runCatching {
                                val obj = JSONObject(msg.telemetryJson!!)
                                object {
                                    val msgId = msg.id
                                    val routeId = obj.optString("routeId").takeIf { it.isNotBlank() } ?: msg.routeId
                                    val window = obj.optInt("contextWindow", 0).takeIf { it > 0 }
                                    val exact = obj.optBoolean("usageExact", false)
                                    val promptTokens = obj.optInt("promptTokens", 0).takeIf { it > 0 }
                                    val completionTokens = obj.optInt("completionTokens", 0).takeIf { it > 0 }
                                }
                            }.getOrNull()
                        }
                }
                val hasLocalGgufModel = remember(routes, statuses) {
                    AppGraph.localGguf.resolveModelFile(null) != null
                }
                val requestedEffortForMeter = conversation?.effortOverride ?: mode?.effortOverride ?: ch.defaultEffort
                val resolvedDeviceWindow = remember(
                    effectiveRoute,
                    routes,
                    statuses,
                    routeDetails,
                    autoFailover,
                    input,
                    requestedEffortForMeter,
                    pinnedDocIds,
                    hasLocalGgufModel,
                    lastAssistantTelemetry,
                ) {
                    TokenBudget.resolveDeviceWindow(
                        preferredRoute = effectiveRoute,
                        routes = routes,
                        statuses = statuses,
                        details = routeDetails,
                        autoFailover = autoFailover,
                        draftPrompt = input.ifBlank { messages.lastOrNull { it.role == "user" }?.content.orEmpty() },
                        effortRequested = requestedEffortForMeter,
                        hasPinnedDocs = pinnedDocIds.isNotEmpty(),
                        hasLocalGgufModel = hasLocalGgufModel,
                        localGgufWindowProvider = { r ->
                            AppGraph.localGguf.resolveEffectiveContextWindow(
                                r.contextWindow,
                                AppGraph.localGguf.resolveModelFile(r.model),
                            )
                        },
                        onboardDefaultWindow = if (com.chirasu.mimiai.util.DevicePlatform.isPixel) 4096 else 2048,
                        lastReplyRouteId = lastAssistantTelemetry?.routeId,
                        lastReplyWindow = lastAssistantTelemetry?.window,
                    )
                }
                val identityTokens = remember(ch.corePrompt, ch.behaviorModifier, mode?.promptOverlay) {
                    TokenBudget.estimate(ch.corePrompt) +
                        TokenBudget.estimate(ch.behaviorModifier) +
                        TokenBudget.estimate(mode?.promptOverlay ?: "")
                }
                val memoriesTokens = remember(activeMemories) {
                    val used = activeMemories.take(16)
                    if (used.isEmpty()) 0 else 40 + used.sumOf { TokenBudget.estimate(it.text) + 3 }
                }
                val vaultDocsTokens = remember(pinnedDocIds, vaultDocs) {
                    if (pinnedDocIds.isEmpty()) 0
                    else vaultDocs.filter { it.id in pinnedDocIds }.sumOf { (it.chunkCount * 160).coerceAtMost(1200) }
                }
                val summaryTokens = TokenBudget.estimate(conversation?.summary ?: "")
                val activeThinking = when (resolvedDeviceWindow.concreteRoute?.thinkingSupport) {
                    "on" -> true
                    "off" -> false
                    else -> routeDetails[resolvedDeviceWindow.concreteRoute?.id]?.supportsThinking
                }
                val activeEffort = requestedEffortForMeter && activeThinking != false
                val chatTurnCosts = remember(messages) {
                    messages.filter {
                        (it.role == "user" || it.role == "assistant") &&
                            it.error == null &&
                            it.content.isNotBlank()
                    }.map { m ->
                        val cleanText = parseMoeInfo(m.content).cleanContent.ifBlank { m.content }
                        m.id to (TokenBudget.estimate(cleanText) + 4)
                    }
                }
                val contextMeter = remember(
                    resolvedDeviceWindow,
                    identityTokens,
                    memoriesTokens,
                    activeMemories.size,
                    vaultDocsTokens,
                    pinnedDocIds.size,
                    summaryTokens,
                    chatTurnCosts,
                    input,
                    mode?.maxTokensOverride,
                    ch.maxTokens,
                    activeEffort,
                    lastAssistantTelemetry,
                ) {
                    TokenBudget.computeMeterSnapshot(
                        resolved = resolvedDeviceWindow,
                        identityTokens = identityTokens,
                        memoriesTokens = memoriesTokens,
                        memoriesCount = activeMemories.size.coerceAtMost(16),
                        vaultDocsTokens = vaultDocsTokens,
                        pinnedDocsCount = pinnedDocIds.size,
                        summaryTokens = summaryTokens,
                        chatTurnTokenCosts = chatTurnCosts,
                        draftTokens = TokenBudget.estimate(input),
                        configuredOutput = mode?.maxTokensOverride ?: ch.maxTokens,
                        effort = activeEffort,
                        lastExactAssistantId = if (lastAssistantTelemetry?.exact == true) lastAssistantTelemetry.msgId else null,
                        lastExactRouteId = lastAssistantTelemetry?.routeId,
                        lastExactPromptTokens = if (lastAssistantTelemetry?.exact == true) lastAssistantTelemetry.promptTokens else null,
                        lastExactCompletionTokens = if (lastAssistantTelemetry?.exact == true) lastAssistantTelemetry.completionTokens else null,
                    )
                }

                // Compact, always-visible, tappable per-device context gauge right above the composer
                val meterColor = when {
                    contextMeter.pressureHigh || contextMeter.percentUsed >= 85 -> MaterialTheme.colorScheme.error
                    contextMeter.percentUsed >= 65 -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.32f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .clickable { contextBreakdownOpen = true },
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        val prefix = if (contextMeter.isExactUsage) "" else "~"
                        val winText = TokenBudget.formatCompact(contextMeter.windowTokens) +
                            if (!contextMeter.windowKnown) "?" else ""
                        val failoverTag = if (contextMeter.isFailover) " (failover)" else ""
                        Text(
                            text = "${contextMeter.deviceLabel}$failoverTag",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                            maxLines = 1,
                            modifier = Modifier.weight(1f),
                        )
                        LinearProgressIndicator(
                            progress = { (contextMeter.percentUsed / 100f).coerceIn(0f, 1f) },
                            color = if (contextMeter.percentUsed >= 65 || contextMeter.pressureHigh) meterColor else MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                            modifier = Modifier
                                .width(46.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(4.dp)),
                        )
                        val trimmedSuffix = if (contextMeter.trimmedTurns > 0) " · ${contextMeter.trimmedTurns} trim" else ""
                        Text(
                            text = "$prefix${TokenBudget.formatCompact(contextMeter.totalUsedTokens)} / $winText (${contextMeter.percentUsed}%)$trimmedSuffix",
                            style = MaterialTheme.typography.labelSmall,
                            color = meterColor,
                            maxLines = 1,
                        )
                    }
                }

                if (contextBreakdownOpen) {
                    val targetRoute = contextMeter.concreteRouteId?.let { id -> routes.firstOrNull { it.id == id } }
                    val canOverrideWindow = targetRoute != null &&
                        targetRoute.backendType != "AUTO" &&
                        targetRoute.backendType != "SMART_AUTO" &&
                        targetRoute.backendType != "ONBOARD"
                    AlertDialog(
                        onDismissRequest = { contextBreakdownOpen = false },
                        title = { Text("Context Window & Memory Gauge") },
                        text = {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            ) {
                                Text(
                                    contextMeter.deviceLabel + if (contextMeter.isFailover) " (Active Failover)" else "",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "Window: ${contextMeter.windowTokens} tokens • ${contextMeter.sourceLabel}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    if (contextMeter.isExactUsage) "Accounting: Anchored to exact server token usage"
                                    else "Accounting: Live estimate (chars/4 heuristic)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                LinearProgressIndicator(
                                    progress = { (contextMeter.percentUsed / 100f).coerceIn(0f, 1f) },
                                    color = if (contextMeter.percentUsed >= 65 || contextMeter.pressureHigh) meterColor else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(4.dp)),
                                )
                                Text(
                                    "Used: ${if (contextMeter.isExactUsage) "" else "~"}${contextMeter.totalUsedTokens} / ${contextMeter.windowTokens} (${contextMeter.percentUsed}%)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = meterColor,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text("• Character & Mode prompt: ~${contextMeter.identityTokens} tok", style = MaterialTheme.typography.bodySmall)
                                if (contextMeter.memoriesCount > 0) {
                                    Text("• Active Memories (${contextMeter.memoriesCount}): ~${contextMeter.memoriesTokens} tok", style = MaterialTheme.typography.bodySmall)
                                }
                                if (contextMeter.pinnedDocsCount > 0) {
                                    Text("• Pinned Vault Docs (${contextMeter.pinnedDocsCount}): ~${contextMeter.vaultDocsTokens} tok", style = MaterialTheme.typography.bodySmall)
                                }
                                if (contextMeter.summaryTokens > 0) {
                                    Text("• Rolling Summary: ~${contextMeter.summaryTokens} tok", style = MaterialTheme.typography.bodySmall)
                                }
                                Text(
                                    "• Chat History (${contextMeter.keptTurns} active" +
                                        (if (contextMeter.trimmedTurns > 0) ", ${contextMeter.trimmedTurns} trimmed" else "") +
                                        "): ~${contextMeter.historyTokens} tok",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (contextMeter.draftTokens > 0) {
                                    Text("• Current Draft: ~${contextMeter.draftTokens} tok", style = MaterialTheme.typography.bodySmall)
                                }
                                Text("• Reserved for Reply: ${contextMeter.outputReserveTokens} tok", style = MaterialTheme.typography.bodySmall)

                                if (canOverrideWindow) {
                                    val overrideTarget = targetRoute!!
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        "Set Context Cap for ${overrideTarget.displayName}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    val presets = if (overrideTarget.backendType == "LOCAL_GGUF") {
                                        listOf(null to "Auto", 4096 to "4K", 8192 to "8K", 12288 to "12K", 16384 to "16K", 32768 to "32K")
                                    } else {
                                        listOf(null to "Auto", 4096 to "4K", 8192 to "8K", 16384 to "16K", 32768 to "32K", 65536 to "64K", 131072 to "128K")
                                    }
                                    Row(
                                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        presets.forEach { (cap, label) ->
                                            FilterChip(
                                                selected = overrideTarget.contextWindow == cap,
                                                onClick = {
                                                    vm.setRouteContextWindow(overrideTarget.id, cap)
                                                    scope.launch {
                                                        snackbar.showSnackbar(
                                                            "${overrideTarget.displayName} context set to $label"
                                                        )
                                                    }
                                                },
                                                label = { Text(label) },
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            Button(onClick = { contextBreakdownOpen = false }) { Text("Done") }
                        },
                    )
                }

                // Live indicator while a search request is in flight (the pending row exists
                // until SearXNG answers or times out).
                val searchingNow = messages.any { m ->
                    m.role == "search" && runCatching {
                        JSONObject(m.content).optBoolean("pending", false)
                    }.getOrDefault(false)
                }
                AnimatedVisibility(searchingNow) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
                    ) {
                        PulseDot(RouteMonitor.Status.CHECKING)
                        Text(
                            "${ch.name} is searching the web…",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }

                // Same idea as the search indicator: the pending row lives until the vision node
                // answers, and on CPU that can be a long, silent minute.
                val lookingNow = messages.any { m ->
                    m.role == "vision" && runCatching {
                        JSONObject(m.content).optBoolean("pending", false)
                    }.getOrDefault(false)
                }
                AnimatedVisibility(lookingNow) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
                    ) {
                        PulseDot(RouteMonitor.Status.CHECKING)
                        Text(
                            "${ch.name} is looking at the image…",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }

                val probingCount = messages.count { m ->
                    m.role == "fleet" && runCatching {
                        JSONObject(m.content).optBoolean("pending", false)
                    }.getOrDefault(false)
                }
                val probingNow = probingCount > 0
                AnimatedVisibility(probingNow) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
                    ) {
                        PulseDot(RouteMonitor.Status.CHECKING)
                        Text(
                            if (probingCount > 1) "Mimi is checking $probingCount Constellation nodes…"
                            else "Mimi is checking the Constellation…",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }

                attachError?.let { err ->
                    Text(
                        err,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
                    )
                }

                if (pendingImages.isNotEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
                        Text(
                            if (pendingImages.size == 1) "${ch.name} will look at this"
                            else "${ch.name} will look at these ${pendingImages.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        ) {
                            pendingImages.forEach { ref ->
                                Box {
                                    AsyncImage(
                                        model = ImageStore.file(context, ref),
                                        contentDescription = "Attached image",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)),
                                    )
                                    IconButton(
                                        onClick = {
                                            ImageStore.delete(context, ref)
                                            pendingImages = pendingImages - ref
                                        },
                                        modifier = Modifier.align(Alignment.TopEnd).size(22.dp),
                                    ) { Icon(Icons.Rounded.Close, "Remove attachment") }
                                }
                            }
                        }
                    }
                }

                voiceError?.let { err ->
                    Text(
                        err,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
                    )
                }

                AnimatedVisibility(conversationMode) {
                    val companionLabel = when {
                        listening -> "Listening… tap to pause"
                        speakingId != null -> "${ch.name} speaking… tap to barge-in"
                        streaming -> "${ch.name} thinking & streaming voice…"
                        else -> "Voice Companion active • tap to speak"
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                            .clickable {
                                // Low-latency barge-in: interrupt TTS immediately and start listening
                                if (speakingId != null) {
                                    SpeechOutput.stop()
                                    toggleMic()
                                } else {
                                    toggleMic()
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(
                                    if (listening || speakingId != null) Icons.Rounded.GraphicEq else Icons.Rounded.Mic,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    companionLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                            TextButton(
                                onClick = {
                                    conversationMode = false
                                    if (listening) { speechInput.stop(); listening = false }
                                    SpeechOutput.stop()
                                }
                            ) {
                                Text("End", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }

                AnimatedVisibility(streaming) {
                    Text(
                        "${ch.name} is typing…",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 3.dp),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text(if (listening) "Listening…" else "Message ${ch.name}…") },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(22.dp),
                        maxLines = 7,
                    )
                    if (visionOn) {
                        Spacer(Modifier.size(4.dp))
                        Box {
                            IconButton(
                                onClick = { attachError = null; attachMenu = true },
                                enabled = pendingImages.size < ImageRefs.MAX_PER_MESSAGE,
                            ) {
                                Icon(
                                    Icons.Rounded.AttachFile,
                                    "Attach an image",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Choose photos") },
                                    leadingIcon = { Icon(Icons.Rounded.PhotoLibrary, null) },
                                    onClick = {
                                        attachMenu = false
                                        imagePicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Take a photo") },
                                    leadingIcon = { Icon(Icons.Rounded.PhotoCamera, null) },
                                    onClick = {
                                        attachMenu = false
                                        runCatching {
                                            val (uri, _) = ImageStore.newCameraTarget(context)
                                            cameraTarget = uri
                                            cameraLauncher.launch(uri)
                                        }.onFailure { e ->
                                            attachError = e.message ?: "No camera available"
                                        }
                                    },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.size(4.dp))
                    IconButton(onClick = { toggleMic() }) {
                        Icon(
                            if (listening) Icons.Rounded.GraphicEq else Icons.Rounded.Mic,
                            if (listening) "Stop listening" else "Speak",
                            tint = if (listening) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.size(4.dp))
                    IconButton(
                        onClick = {
                            if (streaming) {
                                messages.lastOrNull { it.isStreaming }?.let { vm.stop(it.id) }
                            } else {
                                val toSend = input
                                val toAttach = pendingImages
                                input = ""
                                pendingImages = emptyList()
                                vm.send(toSend, toAttach)
                            }
                        },
                        enabled = streaming || input.isNotBlank() || pendingImages.isNotEmpty(),
                    ) {
                        Icon(if (streaming) Icons.Rounded.StopCircle else Icons.AutoMirrored.Rounded.Send, null)
                    }
                }
            }
        }

        if (renameOpen) {
            AlertDialog(
                onDismissRequest = { renameOpen = false },
                title = { Text("Rename conversation") },
                text = { OutlinedTextField(renameText, { renameText = it }, singleLine = true) },
                confirmButton = { Button(onClick = { vm.rename(renameText); renameOpen = false }) { Text("Save") } },
                dismissButton = { TextButton(onClick = { renameOpen = false }) { Text("Cancel") } },
            )
        }

        if (searchSetupOpen) {
            var url by remember { mutableStateOf(searchUrlPref) }
            var diag by remember { mutableStateOf("") }
            var testing by remember { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { searchSetupOpen = false },
                title = { Text("Web search") },
                text = {
                    Column {
                        Text(
                            "Point this at your self-hosted SearXNG. Once set, the 🔍 chip arms " +
                                "search for this chat and ${ch.name} looks things up only when a " +
                                "message actually calls for it.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedTextField(
                            value = url,
                            onValueChange = { url = it },
                            label = { Text("SearXNG URL") },
                            placeholder = { Text("http://100.64.99.27:8888") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                        )
                        if (diag.isNotBlank()) {
                            Text(
                                diag,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                        TextButton(
                            enabled = !testing && url.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    testing = true
                                    diag = "Testing…"
                                    diag = AppGraph.search.test(url)
                                    testing = false
                                }
                            },
                        ) { Text("Test connection") }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = url.isNotBlank(),
                        onClick = {
                            scope.launch {
                                AppGraph.preferences.setSearchUrl(url)
                                AppGraph.preferences.setSearchArmed(true)
                            }
                            searchSetupOpen = false
                        },
                    ) { Text("Save & arm") }
                },
                dismissButton = { TextButton(onClick = { searchSetupOpen = false }) { Text("Cancel") } },
            )
        }

        if (deleteOpen) {
            AlertDialog(
                onDismissRequest = { deleteOpen = false },
                title = { Text("Delete this chat?") },
                text = { Text("\"${conversation?.title ?: "This conversation"}\" and its entire message history will be permanently deleted. ${ch.name}'s memories are kept.") },
                confirmButton = {
                    Button(onClick = {
                        deleteOpen = false
                        vm.deleteConversation {
                            nav.navigate(Destinations.START) { popUpTo(0) { inclusive = true } }
                        }
                    }) { Text("Delete") }
                },
                dismissButton = { TextButton(onClick = { deleteOpen = false }) { Text("Cancel") } },
            )
        }

        // Pin Knowledge Vault documents to this conversation (always injected into prompt)
        if (pinDocsOpen) {
            var draftPinned by remember(pinnedDocIds) { mutableStateOf(pinnedDocIds) }
            AlertDialog(
                onDismissRequest = { pinDocsOpen = false },
                title = { Text("Pin Knowledge Vault Docs") },
                text = {
                    if (vaultDocs.isEmpty()) {
                        Text(
                            "Your Knowledge Vault is empty. Import markdown, PDF, code, or .zip configs in the Vault tab first.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Column(
                            modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "Pinned documents are automatically injected into every reply in this chat.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            vaultDocs.forEach { doc ->
                                val checked = doc.id in draftPinned
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            draftPinned = if (checked) draftPinned - doc.id else draftPinned + doc.id
                                        }
                                        .padding(vertical = 4.dp),
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { c ->
                                            draftPinned = if (c) draftPinned + doc.id else draftPinned - doc.id
                                        },
                                    )
                                    Column(Modifier.padding(start = 6.dp)) {
                                        Text(doc.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${doc.chunkCount} chunks • ${doc.mimeType}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            vm.setPinnedDocIds(draftPinned.toList())
                            pinDocsOpen = false
                            scope.launch {
                                snackbar.showSnackbar(
                                    if (draftPinned.isEmpty()) "Cleared pinned Vault docs for this chat"
                                    else "Pinned ${draftPinned.size} Vault doc(s) to this chat"
                                )
                            }
                        }
                    ) { Text("Save") }
                },
                dismissButton = { TextButton(onClick = { pinDocsOpen = false }) { Text("Cancel") } },
            )
        }

        if (tabJumpOpen) {
            var jumpQuery by remember { mutableStateOf("") }
            val matches = remember(characters, jumpQuery) {
                val q = jumpQuery.trim().lowercase()
                if (q.isBlank()) characters
                else characters.filter {
                    it.name.lowercase().contains(q) ||
                        it.id.lowercase().contains(q) ||
                        it.corePrompt.lineSequence().firstOrNull().orEmpty().lowercase().contains(q)
                }
            }
            AlertDialog(
                onDismissRequest = { tabJumpOpen = false },
                title = { Text("Jump to Character Tab (${characters.size})") },
                text = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.heightIn(max = 420.dp),
                    ) {
                        OutlinedTextField(
                            value = jumpQuery,
                            onValueChange = { jumpQuery = it },
                            placeholder = { Text("Search Mimi, Tessa, Neptonius, Ilya, Maya, Raven…") },
                            leadingIcon = { Icon(Icons.Rounded.Search, null) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f, fill = false),
                        ) {
                            items(matches, key = { "jump_${it.id}" }) { target ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            tabJumpOpen = false
                                            vm.createOrOpenForCharacter(target.id) { id ->
                                                nav.navigate(Destinations.chat(id)) { launchSingleTop = true }
                                            }
                                        }
                                        .padding(vertical = 5.dp, horizontal = 4.dp),
                                ) {
                                    CharacterAvatar(target.avatarRef, 36.dp)
                                    Column(Modifier.padding(start = 10.dp).weight(1f)) {
                                        Text(target.name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                        val firstHeader = target.corePrompt.lineSequence().firstOrNull().orEmpty()
                                        val desig = firstHeader.substringAfterLast("//", "").trim()
                                        if (desig.isNotBlank()) {
                                            Text(
                                                desig,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = com.chirasu.mimiai.ui.hexColor(target.primaryHex, MaterialTheme.colorScheme.primary),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { tabJumpOpen = false }) { Text("Close") }
                },
            )
        }

        if (bridgeRosterOpen && isBridgeRoom) {
            val leadId = conversation?.characterId ?: ch.id
            val presentIds = remember(conversation?.participantIds, leadId) {
                com.chirasu.mimiai.network.OverseerBridgeEngine.parseParticipantIds(
                    conversation?.participantIds.orEmpty(),
                    leadId,
                ).toSet()
            }
            var rosterSearch by remember { mutableStateOf("") }
            val universeRoster = remember { com.chirasu.mimiai.data.ChirasuCardDeck.loadUniverseRoster(context) }
            val activeIds = remember(characters) { characters.map { it.id }.toSet() }
            val summonableFromDeck = remember(universeRoster, activeIds, rosterSearch) {
                val q = rosterSearch.trim().lowercase()
                universeRoster.filter { card ->
                    card.characterEntityId !in activeIds && (
                        q.isBlank() ||
                            card.name.lowercase().contains(q) ||
                            card.fullName.lowercase().contains(q) ||
                            card.designation.lowercase().contains(q) ||
                            card.factionLabel.lowercase().contains(q) ||
                            card.role.lowercase().contains(q)
                        )
                }
            }
            val filteredActive = remember(characters, rosterSearch) {
                val q = rosterSearch.trim().lowercase()
                if (q.isBlank()) characters
                else characters.filter { it.name.lowercase().contains(q) || it.id.lowercase().contains(q) }
            }
            AlertDialog(
                onDismissRequest = { bridgeRosterOpen = false },
                title = { Text("Overseer Bridge Roster") },
                text = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            "Invite active characters OR 1-tap summon anyone from the CHIRASU & Null Order Universe Deck directly onto the Bridge.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = rosterSearch,
                            onValueChange = { rosterSearch = it },
                            placeholder = { Text("Search Mimi, Tessa, Neptonius, Ilya, Maya…") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        filteredActive.forEach { candidate ->
                            val isLead = candidate.id == leadId
                            val checked = candidate.id in presentIds
                            val routeLabel = routes.firstOrNull { it.id == candidate.preferredRouteId }?.displayName ?: "Default route"
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !isLead) { vm.toggleBridgeParticipant(candidate.id) }
                                    .padding(vertical = 3.dp),
                            ) {
                                Checkbox(
                                    checked = checked,
                                    enabled = !isLead,
                                    onCheckedChange = { if (!isLead) vm.toggleBridgeParticipant(candidate.id) },
                                )
                                CharacterAvatar(candidate.avatarRef, 32.dp)
                                Column(Modifier.padding(start = 10.dp).weight(1f)) {
                                    Text(
                                        candidate.name + if (isLead) " (Helm)" else "",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        routeLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (summonableFromDeck.isNotEmpty()) {
                            Text(
                                "Summon & Invite from Universe Deck (${summonableFromDeck.size})",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            summonableFromDeck.take(24).forEach { card ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            vm.summonRosterCardToBridge(card)
                                            scope.launch {
                                                snackbar.showSnackbar("Summoned ${card.name} (${card.designation}) onto the Bridge!")
                                            }
                                        }
                                        .padding(vertical = 4.dp),
                                ) {
                                    CharacterAvatar(card.avatarRef, 32.dp)
                                    Column(Modifier.padding(start = 10.dp).weight(1f)) {
                                        Text(
                                            "${card.fullName} (${card.designation})",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            "${card.factionLabel} • ${card.role}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Text(
                                        "+ Join",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = { bridgeRosterOpen = false }) { Text("Done") }
                },
            )
        }

        // Long-press Telemetry Inspector (never clutters the chat bubbles!)
        inspectTelemetryMsg?.let { tMsg ->
            val tJson = remember(tMsg.telemetryJson) {
                tMsg.telemetryJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            }
            val rName = tJson?.optString("routeName")?.takeIf { it.isNotBlank() }
                ?: tMsg.routeId?.let { id -> routes.firstOrNull { it.id == id }?.displayName }
                ?: "Unknown"
            val modelLabel = tJson?.optString("model")?.takeIf { it.isNotBlank() } ?: tMsg.model.orEmpty().ifBlank { "Unknown" }
            val ttftMs = tJson?.optLong("ttftMs", -1L)?.takeIf { it >= 0L }
            val durMs = tJson?.optLong("durationMs", tMsg.durationMs ?: 0L) ?: (tMsg.durationMs ?: 0L)
            val tokSec = tJson?.optDouble("tokPerSec", 0.0) ?: 0.0
            val pTok = tJson?.optInt("promptTokens", 0) ?: 0
            val cTok = tJson?.optInt("completionTokens", (tMsg.content.length / 4).coerceAtLeast(1)) ?: 0
            val ctxWin = tJson?.optInt("contextWindow", 0) ?: 0
            val transport = tJson?.optString("transport").orEmpty().ifBlank { "Tailnet / Local" }
            val autoTier = tJson?.optString("autoTier").orEmpty()
            val autoReason = tJson?.optString("autoReason").orEmpty()
            val failedOver = tJson?.optBoolean("failedOver", false) ?: false
            val pinnedCount = tJson?.optInt("pinnedDocsCount", 0) ?: 0
            val usageExact = tJson?.optBoolean("usageExact", false) ?: false

            AlertDialog(
                onDismissRequest = { inspectTelemetryMsg = null },
                title = { Text("Inference Telemetry") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Node / Route: $rName", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text("Model: $modelLabel", style = MaterialTheme.typography.bodySmall)
                        Text("Transport: $transport", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        if (ttftMs != null) {
                            Text("Time to First Token (TTFT): ${ttftMs} ms", style = MaterialTheme.typography.bodySmall)
                        }
                        Text(
                            "Total Duration: ${"%.2f".format(durMs / 1000.0)} s" +
                                if (tokSec > 0.0) " • ${"%.1f".format(tokSec)} tok/s" else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        val tokPrefix = if (usageExact) "" else "~"
                        val tokSuffix = if (usageExact) " (server exact)" else ""
                        Text("Tokens: $tokPrefix$pTok prompt / $tokPrefix$cTok output$tokSuffix", style = MaterialTheme.typography.bodySmall)
                        if (ctxWin > 0) {
                            val usedPct = ((pTok + cTok) * 100 / ctxWin).coerceIn(0, 100)
                            Text("Context Budget: ${pTok + cTok} / $ctxWin ($usedPct%)", style = MaterialTheme.typography.bodySmall)
                        }
                        if (autoTier.isNotBlank() || autoReason.isNotBlank()) {
                            Text(
                                "Smart Auto ($autoTier): $autoReason",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        if (failedOver) {
                            Text("Failover: Automatically routed to backup node", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                        }
                        if (pinnedCount > 0) {
                            Text("Pinned Knowledge Vault Docs: $pinnedCount injected", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = { Button(onClick = { inspectTelemetryMsg = null }) { Text("Close") } },
            )
        }

        // Run code snippet directly on a selected Fleet node via FleetControlPlane
        runCodeSnippet?.let { (snippetCode, snippetLang) ->
            var selectedNode by remember { mutableStateOf(com.chirasu.mimiai.data.FleetRegistry.ALL_NODES.firstOrNull()) }
            var running by remember { mutableStateOf(false) }
            var outputText by remember { mutableStateOf<String?>(null) }
            val nodes = com.chirasu.mimiai.data.FleetRegistry.ALL_NODES
            AlertDialog(
                onDismissRequest = { if (!running) runCodeSnippet = null },
                title = { Text("Run on Fleet Node") },
                text = {
                    Column(
                        modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Pick a Constellation Linux node to run this ${snippetLang.ifBlank { "shell" }} snippet:",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            snippetCode.take(260),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            nodes.forEach { node ->
                                FilterChip(
                                    selected = selectedNode?.hostname == node.hostname,
                                    onClick = { selectedNode = node },
                                    label = { Text(node.hostname, style = MaterialTheme.typography.labelSmall) },
                                )
                            }
                        }
                        if (running) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Text("Executing over Tailnet SSH…", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        outputText?.let { out ->
                            Text(
                                out,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !running && selectedNode != null,
                        onClick = {
                            val target = selectedNode ?: return@Button
                            running = true
                            outputText = null
                            scope.launch {
                                val prefs = AppGraph.preferences
                                val port = prefs.fleetSshPort.first()
                                val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
                                val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
                                val pass = com.chirasu.mimiai.network.FleetControlPlane.resolveSudoPassword(target.hostname, fallbackPass)
                                val acct = prefs.fleetAccountFor(target).first().ifBlank { target.defaultUser }
                                val res = com.chirasu.mimiai.network.FleetControlPlane.executeCommand(
                                    context = context,
                                    node = target,
                                    command = snippetCode,
                                    username = acct,
                                    password = pass,
                                    privateKey = key,
                                    port = port,
                                )
                                outputText = buildString {
                                    appendLine("Host: ${target.hostname} • exit=${res.exitCode} • ${res.durationMs}ms")
                                    if (!res.error.isNullOrBlank()) appendLine("Error: ${res.error}")
                                    if (!res.blockedReason.isNullOrBlank()) appendLine("Blocked: ${res.blockedReason}")
                                    if (res.stdout.isNotBlank()) appendLine(res.stdout.take(1500))
                                    if (res.stderr.isNotBlank()) appendLine("[stderr]\n${res.stderr.take(600)}")
                                }.trim()
                                running = false
                            }
                        },
                    ) { Text("Run") }
                },
                dismissButton = {
                    TextButton(enabled = !running, onClick = { runCodeSnippet = null }) { Text("Close") }
                },
            )
        }
    }
}

// ExperimentalLayoutApi is for the FlowRow that lays out multi-image attachments; ChatScreen
// opts in separately and that annotation does not reach a sibling composable.
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun MessageBubble(
    msg: MessageEntity,
    characterName: String,
    avatarRef: String?,
    speakerAccentColor: androidx.compose.ui.graphics.Color? = null,
    onRegenerate: () -> Unit,
    onDelete: () -> Unit,
    onEdit: (String) -> Unit,
    onRemember: () -> Unit = {},
    onRegenerateWithSearch: () -> Unit = {},
    onRedescribe: () -> Unit = {},
    canRedescribe: Boolean = false,
    searchAvailable: Boolean = false,
    routeName: String? = null,
    preferredRouteId: String? = null,
    isSpeaking: Boolean = false,
    onSpeak: () -> Unit = {},
    onInspectTelemetry: () -> Unit = {},
    onForkFromHere: () -> Unit = {},
    onSaveCodeToVault: ((code: String, language: String) -> Unit)? = null,
    onRunCodeOnFleet: ((code: String, language: String) -> Unit)? = null,
) {
    val clipboard = LocalClipboardManager.current
    var menu by remember { mutableStateOf(false) }
    var editOpen by remember { mutableStateOf(false) }
    var editText by remember(msg.content) { mutableStateOf(msg.content) }
    val isUser = msg.role == "user"
    val moeInfo = remember(msg.content) { parseMoeInfo(msg.content) }
    val textToRender = remember(moeInfo, msg.content) { if (moeInfo.isMoe) moeInfo.cleanContent else msg.content }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!isUser) {
            CharacterAvatar(avatarRef, 34.dp)
            Spacer(Modifier.size(7.dp))
        }
        Box {
            val resolvedAccent = speakerAccentColor ?: MaterialTheme.colorScheme.primary
            Surface(
                shape = RoundedCornerShape(if (isUser) 18.dp else 14.dp),
                color = when {
                    isUser -> MaterialTheme.colorScheme.primary.copy(alpha = 0.19f)
                    speakerAccentColor != null -> speakerAccentColor.copy(alpha = 0.11f)
                    else -> MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier
                    .fillMaxWidth(if (isUser) 0.82f else 0.90f)
                    .combinedClickable(onClick = {}, onLongClick = { menu = true }),
            ) {
                Column(Modifier.padding(12.dp)) {
                    if (!isUser) Text(characterName, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = resolvedAccent)
                    val bubbleContext = LocalContext.current
                    val attachments = remember(msg.imageRef) { ImageRefs.decode(msg.imageRef) }
                        .mapNotNull { ImageStore.file(bubbleContext, it) }
                    if (attachments.size == 1) {
                        AsyncImage(
                            model = attachments.first(),
                            contentDescription = "Attached image",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 240.dp)
                                .padding(bottom = if (msg.content.isBlank()) 0.dp else 8.dp)
                                .clip(RoundedCornerShape(10.dp)),
                        )
                    } else if (attachments.size > 1) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = if (msg.content.isBlank()) 0.dp else 8.dp),
                        ) {
                            attachments.forEach { file ->
                                AsyncImage(
                                    model = file,
                                    contentDescription = "Attached image",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(104.dp).clip(RoundedCornerShape(8.dp)),
                                )
                            }
                        }
                    }
                    if (moeInfo.isMoe) {
                        MoeConsensusCard(
                            state = moeInfo.state,
                            nodeCount = moeInfo.nodeCount,
                            nodes = moeInfo.nodes,
                            isStreaming = msg.isStreaming,
                        )
                    }

                    when {
                        msg.error != null -> {
                            Text("Backend error: ${msg.error}", color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = onRegenerate) { Text("Retry") }
                        }
                        msg.isStreaming && textToRender.isBlank() && !moeInfo.isMoe -> Text("•••", color = MaterialTheme.colorScheme.primary)
                        textToRender.isNotBlank() -> MarkdownMessage(
                            text = textToRender,
                            onSaveCodeToVault = onSaveCodeToVault,
                            onRunCodeOnFleet = onRunCodeOnFleet,
                        )
                    }

                    if (!isUser && msg.durationMs != null && !msg.isStreaming) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val seconds = msg.durationMs / 1000.0
                            val approxTokens = (textToRender.length / 4).coerceAtLeast(1)
                            // Naming the route makes a silent failover visible.
                            val failedOver = msg.routeId != null && preferredRouteId != null &&
                                msg.routeId != preferredRouteId
                            Text(
                                buildString {
                                    append("%.1f".format(seconds)).append("s • ~").append(approxTokens)
                                    append(" tokens • ").append(msg.model.orEmpty())
                                    routeName?.let { append(" • ").append(it) }
                                    if (failedOver) append(" ⇄ failover")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (failedOver) MaterialTheme.colorScheme.tertiary
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                modifier = Modifier.padding(top = 6.dp).weight(1f, fill = false),
                            )
                            IconButton(onClick = onSpeak, modifier = Modifier.size(30.dp)) {
                                Icon(
                                    if (isSpeaking) Icons.Rounded.StopCircle else Icons.AutoMirrored.Rounded.VolumeUp,
                                    if (isSpeaking) "Stop reading" else "Read aloud",
                                    tint = if (isSpeaking) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                )
                            }
                        }
                    }
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Copy") },
                    leadingIcon = { Icon(Icons.Rounded.ContentCopy, null) },
                    onClick = { clipboard.setText(AnnotatedString(textToRender.ifBlank { msg.content })); menu = false },
                )

                if (isUser) {
                    DropdownMenuItem(
                        text = { Text("Edit & regenerate") },
                        leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                        onClick = { menu = false; editOpen = true },
                    )
                    if (canRedescribe) {
                        DropdownMenuItem(
                            text = { Text("Look again") },
                            leadingIcon = { Icon(Icons.Rounded.Visibility, null) },
                            onClick = { menu = false; onRedescribe() },
                        )
                    }
                } else {
                    DropdownMenuItem(
                        text = { Text("Regenerate") },
                        leadingIcon = { Icon(Icons.Rounded.Refresh, null) },
                        onClick = { menu = false; onRegenerate() },
                    )
                    if (searchAvailable) {
                        DropdownMenuItem(
                            text = { Text("Regenerate with search") },
                            leadingIcon = { Icon(Icons.Rounded.TravelExplore, null) },
                            onClick = { menu = false; onRegenerateWithSearch() },
                        )
                    }
                    if (!msg.isStreaming && (msg.telemetryJson != null || msg.durationMs != null)) {
                        DropdownMenuItem(
                            text = { Text("Inspect telemetry") },
                            leadingIcon = { Icon(Icons.Rounded.Analytics, null) },
                            onClick = { menu = false; onInspectTelemetry() },
                        )
                    }
                }
                if (!msg.isStreaming) {
                    DropdownMenuItem(
                        text = { Text("Fork chat from here") },
                        leadingIcon = { Icon(Icons.Rounded.AccountTree, null) },
                        onClick = { menu = false; onForkFromHere() },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Remember this") },
                    leadingIcon = { Icon(Icons.Rounded.Bookmark, null) },
                    onClick = { menu = false; onRemember() },
                )
                DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; onDelete() })
            }
        }
    }

    if (editOpen) {
        AlertDialog(
            onDismissRequest = { editOpen = false },
            title = { Text("Edit message") },
            text = { OutlinedTextField(editText, { editText = it }, minLines = 3, maxLines = 10) },
            confirmButton = { Button(onClick = { editOpen = false; onEdit(editText) }) { Text("Regenerate") } },
            dismissButton = { TextButton(onClick = { editOpen = false }) { Text("Cancel") } },
        )
    }
}
