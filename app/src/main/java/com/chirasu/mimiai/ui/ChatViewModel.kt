package com.chirasu.mimiai.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.MimiAiApp
import com.chirasu.mimiai.data.CharacterEntity
import com.chirasu.mimiai.data.CharacterModeEntity
import com.chirasu.mimiai.data.ChatRepository
import com.chirasu.mimiai.data.ConversationEntity
import com.chirasu.mimiai.data.MessageEntity
import com.chirasu.mimiai.data.RouteEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val conversationId: String,
    private val app: MimiAiApp,
) : ViewModel() {
    private val repo = ChatRepository(app, AppGraph.db, AppGraph.preferences)
    private val conversationDao = AppGraph.db.conversationDao()
    private val characterDao = AppGraph.db.characterDao()
    private val routeDao = AppGraph.db.routeDao()

    private val _rollCallSweeping = MutableStateFlow(false)
    val rollCallSweeping: StateFlow<Boolean> = _rollCallSweeping

    val conversation: StateFlow<ConversationEntity?> = conversationDao.observeById(conversationId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val bridgeRoom: StateFlow<ConversationEntity?> = conversationDao.observeBridgeRoom()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // Windowed so a very long chat doesn't load entirely into memory on open.
    private val visibleLimit = MutableStateFlow(PAGE_SIZE)

    val totalMessages: StateFlow<Int> = AppGraph.db.messageDao().observeCount(conversationId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val messages: StateFlow<List<MessageEntity>> = visibleLimit
        .flatMapLatest { limit -> AppGraph.db.messageDao().observeRecent(conversationId, limit) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hasOlderMessages: StateFlow<Boolean> = combine(totalMessages, visibleLimit) { total, limit ->
        total > limit
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun loadOlder() {
        visibleLimit.value += PAGE_SIZE
    }

    val characters = characterDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val routes = routeDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val character: StateFlow<CharacterEntity?> = conversation
        .flatMapLatest { c -> if (c == null) flowOf(null) else characterDao.observeById(c.characterId) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val modes: StateFlow<List<CharacterModeEntity>> = conversation
        .flatMapLatest { c -> if (c == null) flowOf(emptyList()) else characterDao.observeModes(c.characterId) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Active enabled memories (character + shared) so the bottom context meter accounts for them accurately. */
    val activeMemories: StateFlow<List<com.chirasu.mimiai.data.MemoryEntity>> = conversation
        .flatMapLatest { c ->
            if (c == null) {
                flowOf(emptyList())
            } else {
                combine(
                    AppGraph.db.memoryDao().observeForCharacter(c.characterId),
                    AppGraph.db.memoryDao().observeShared(),
                ) { charMems, sharedMems ->
                    (charMems + sharedMems)
                        .distinctBy { it.id }
                        .filter { it.enabled }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val mode: StateFlow<CharacterModeEntity?> = combine(conversation, modes) { c, ms ->
        ms.firstOrNull { it.id == c?.currentModeId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val effectiveRoute: StateFlow<RouteEntity?> = combine(conversation, character, routes) { c, ch, rs ->
        val id = c?.routeOverrideId ?: ch?.preferredRouteId
        rs.firstOrNull { it.id == id }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val routeStatuses = AppGraph.routeMonitor.statuses
    val routeDetails = AppGraph.routeMonitor.details

    init {
        AppGraph.routeMonitor.start(viewModelScope)
        viewModelScope.launch { AppGraph.preferences.setLastConversation(conversationId) }
    }

    fun send(text: String, imageRefs: List<String> = emptyList()) =
        viewModelScope.launch { repo.send(conversationId, text, imageRefs) }

    fun redescribe(userMessageId: Long) = viewModelScope.launch {
        repo.redescribe(conversationId, userMessageId)
    }
    fun regenerate(messageId: Long) = viewModelScope.launch { repo.regenerate(conversationId, messageId) }
    fun deleteMessage(messageId: Long) = viewModelScope.launch { repo.deleteMessage(messageId) }
    fun stop(messageId: Long) = repo.cancelGeneration(messageId)
    fun editAndRegenerate(messageId: Long, text: String) = viewModelScope.launch {
        repo.editUserAndRegenerate(conversationId, messageId, text)
    }

    fun setMode(modeId: String?) = viewModelScope.launch {
        conversationDao.setMode(conversationId, modeId, System.currentTimeMillis())
    }

    fun setRouteOverride(routeId: String?) = viewModelScope.launch {
        conversationDao.setRouteOverride(conversationId, routeId, System.currentTimeMillis())
    }

    /** Updates a concrete route's context window cap (null = Auto) right from the chat context gauge. */
    fun setRouteContextWindow(routeId: String, contextWindow: Int?) = viewModelScope.launch {
        val existing = routeDao.getById(routeId) ?: return@launch
        routeDao.upsert(existing.copy(contextWindow = contextWindow))
        AppGraph.routeMonitor.checkOne(routeId)
    }

    fun setEffort(enabled: Boolean) = viewModelScope.launch {
        conversationDao.setEffortOverride(conversationId, enabled, System.currentTimeMillis())
    }

    fun rename(title: String) = viewModelScope.launch {
        conversationDao.rename(conversationId, title.trim().ifBlank { "Chat" }, System.currentTimeMillis())
    }

    fun createOrOpenForCharacter(characterId: String, callback: (String) -> Unit) = viewModelScope.launch {
        AppGraph.preferences.setSelectedCharacter(characterId)
        val c = repo.latestOrCreate(characterId)
        callback(c.id)
    }

    fun openBridgeRoom(callback: (String) -> Unit) = viewModelScope.launch {
        val bridge = repo.getOrCreateBridgeRoom()
        callback(bridge.id)
    }

    fun toggleBridgeParticipant(characterId: String) = viewModelScope.launch {
        val conv = conversationDao.getById(conversationId) ?: return@launch
        if (!conv.isBridgeRoom) return@launch
        val current = com.chirasu.mimiai.network.OverseerBridgeEngine.parseParticipantIds(
            conv.participantIds,
            conv.characterId,
        ).toMutableList()
        if (characterId == conv.characterId) return@launch // Lead (Mimi) stays at the helm
        if (characterId in current) {
            current.remove(characterId)
        } else {
            current.add(characterId)
        }
        conversationDao.setParticipantIds(conversationId, current.joinToString(","), System.currentTimeMillis())
    }

    /**
     * 1-tap summon from the full 52-character CHIRASU & Null Order Universe Deck directly onto
     * the live Overseer Bridge: materializes the CharacterEntity (if not already present) and adds
     * them to the Bridge's active participant roster immediately.
     */
    fun summonRosterCardToBridge(card: com.chirasu.mimiai.data.ChirasuCardDeck.RosterCard) = viewModelScope.launch {
        val conv = conversationDao.getById(conversationId) ?: return@launch
        if (!conv.isBridgeRoom) return@launch
        val entityId = card.characterEntityId
        if (characterDao.getById(entityId) == null) {
            val entity = com.chirasu.mimiai.data.ChirasuCardDeck.materializeRosterCard(
                card = card,
                preferredRouteId = com.chirasu.mimiai.data.BuiltIns.ROUTE_W5500_RX470,
            )
            characterDao.upsert(entity)
        }
        val current = com.chirasu.mimiai.network.OverseerBridgeEngine.parseParticipantIds(
            conv.participantIds,
            conv.characterId,
        ).toMutableList()
        if (entityId !in current) {
            current.add(entityId)
            conversationDao.setParticipantIds(conversationId, current.joinToString(","), System.currentTimeMillis())
        }
    }

    fun cycleBridgeBanterLimit() = viewModelScope.launch {
        val conv = conversationDao.getById(conversationId) ?: return@launch
        if (!conv.isBridgeRoom) return@launch
        val next = (conv.banterLimit + 1) % (com.chirasu.mimiai.network.OverseerBridgeEngine.MAX_BANTER_LIMIT + 1)
        conversationDao.setBanterLimit(conversationId, next, System.currentTimeMillis())
    }

    fun setBridgeAware(enabled: Boolean) = viewModelScope.launch {
        conversationDao.setBridgeAware(conversationId, enabled, System.currentTimeMillis())
    }

    fun nudgeBridgeSpeaker(speakerCharacterId: String) = viewModelScope.launch {
        repo.nudgeBridgeSpeaker(conversationId, speakerCharacterId)
    }

    /** 1-tap Overseer Bridge Roll Call: read-only mesh sweep + multi-operative check-in. */
    fun triggerBridgeRollCall(onStatus: (String) -> Unit = {}) = viewModelScope.launch {
        if (_rollCallSweeping.value) return@launch
        val conv = conversationDao.getById(conversationId) ?: return@launch
        if (!conv.isBridgeRoom) return@launch
        _rollCallSweeping.value = true
        try {
            val presentIds = com.chirasu.mimiai.network.OverseerBridgeEngine.parseParticipantIds(
                conv.participantIds,
                conv.characterId,
            )
            val prepared = com.chirasu.mimiai.network.OverseerRollCallEngine.prepareLiveRollCall(
                context = app,
                presentCharacterIds = presentIds,
            )
            repo.launchBridgeRollCall(conversationId, prepared)
            if (prepared.spotlightProfiles.isNotEmpty()) {
                val names = prepared.spotlightProfiles.joinToString(" & ") { "${it.name} (${it.designation})" }
                onStatus("Roll Call live — spotlighting $names")
            }
        } catch (e: Exception) {
            onStatus("Roll Call sweep failed: ${e.message ?: "unknown error"}")
        } finally {
            _rollCallSweeping.value = false
        }
    }

    fun rememberMessage(characterId: String, text: String, isShared: Boolean = false) = viewModelScope.launch {
        val clean = text.trim()
        if (clean.isBlank()) return@launch
        val existing = AppGraph.db.memoryDao().activeForCharacter(characterId, 120).map { it.text }
        if (com.chirasu.mimiai.data.MemoryDeduplicator.isNearDuplicate(clean, existing)) return@launch
        AppGraph.db.memoryDao().insert(
            com.chirasu.mimiai.data.MemoryEntity(
                characterId = characterId,
                text = clean.take(500),
                createdAt = System.currentTimeMillis(),
                pinned = true,
                isShared = isShared,
            )
        )
    }

    fun setPinnedDocIds(docIds: List<String>) = viewModelScope.launch {
        val joined = docIds.distinct().joinToString(",")
        conversationDao.setPinnedDocIds(conversationId, joined, System.currentTimeMillis())
    }

    /**
     * Forks/branches the current conversation up to and including [messageId] into a new
     * independent chat so the user can explore alternate prompts/models without losing history.
     */
    fun forkConversationAt(messageId: Long, onForked: (String) -> Unit) = viewModelScope.launch {
        val current = conversationDao.getById(conversationId) ?: return@launch
        val allMsgs = AppGraph.db.messageDao().getAllForConversation(conversationId)
            .filter { it.id <= messageId && !it.isStreaming }
        val now = System.currentTimeMillis()
        val newId = java.util.UUID.randomUUID().toString()
        val baseTitle = current.title.removeSuffix(" (Branch)").trim().ifBlank { "Chat" }
        val forked = current.copy(
            id = newId,
            title = "$baseTitle (Branch)",
            createdAt = now,
            updatedAt = now,
            summary = "",
            summaryUpToMessageId = null,
            pinned = false,
        )
        conversationDao.upsert(forked)
        if (allMsgs.isNotEmpty()) {
            AppGraph.db.messageDao().insertAll(
                allMsgs.map { m -> m.copy(id = 0, conversationId = newId, isStreaming = false) }
            )
        }
        onForked(newId)
    }

    fun saveSnippetToVault(title: String, code: String, language: String, onDone: (String) -> Unit) = viewModelScope.launch {
        val res = runCatching {
            val langTag = language.ifBlank { "code" }
            val content = "```$langTag\n$code\n```"
            AppGraph.knowledgeVault.ingestText(
                title = title.ifBlank { "Code Snippet ($langTag)" },
                text = content,
                mimeType = "text/markdown",
                sourceUri = "chat-snippet",
                tags = "snippet,$langTag",
            )
        }
        onDone(
            res.fold(
                onSuccess = { "Saved '${it.title}' to encrypted Knowledge Vault." },
                onFailure = { "Vault save failed: ${it.message}" },
            )
        )
    }

    fun regenerateWithSearch(assistantMessageId: Long) = viewModelScope.launch {
        repo.regenerateWithSearch(conversationId, assistantMessageId)
    }

    fun deleteConversation(onDeleted: () -> Unit) = viewModelScope.launch {
        // Messages are removed by the ON DELETE CASCADE foreign key.
        conversationDao.delete(conversationId)
        onDeleted()
    }

    fun newChat(callback: (String) -> Unit) = viewModelScope.launch {
        val charId = conversation.value?.characterId ?: return@launch
        val c = repo.createConversation(charId)
        callback(c.id)
    }

    companion object {
        const val PAGE_SIZE = 150

        fun factory(conversationId: String, app: MimiAiApp) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ChatViewModel(conversationId, app) as T
        }
    }
}
