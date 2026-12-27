package com.chirasu.mimiai.data

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.network.SearchIntent
import com.chirasu.mimiai.util.ImageRefs
import com.chirasu.mimiai.service.ChatGenerationService
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.util.UUID

class ChatRepository(
    private val context: Context,
    private val db: AppDatabase,
    private val preferences: AppPreferences,
) {
    fun observeConversation(id: String) = db.conversationDao().observeById(id)
    fun observeMessages(id: String) = db.messageDao().observeForConversation(id)

    suspend fun latestOrCreate(characterId: String): ConversationEntity {
        val latest = db.conversationDao().latestForCharacter(characterId)
        if (latest != null) return latest
        return createConversation(characterId)
    }

    /**
     * Opens or creates the persistent shared CHIRASU Overseer Bridge room.
     * Starts with Mimi at the helm by default; additional characters (Tessa, Yui, or any
     * character uploaded later) can be invited/dismissed at any time from the Bridge bar.
     */
    suspend fun getOrCreateBridgeRoom(): ConversationEntity {
        val existing = db.conversationDao().getBridgeRoom()
        if (existing != null) return existing
        val leadId = BuiltIns.CHARACTER_MIMI
        val modes = db.characterDao().getModes(leadId)
        val defaultMode = modes.firstOrNull()?.id
        val now = System.currentTimeMillis()
        val bridge = ConversationEntity(
            id = com.chirasu.mimiai.network.OverseerBridgeEngine.BRIDGE_CONVERSATION_ID,
            characterId = leadId,
            title = com.chirasu.mimiai.network.OverseerBridgeEngine.BRIDGE_DEFAULT_TITLE,
            createdAt = now,
            updatedAt = now,
            currentModeId = defaultMode,
            pinned = true,
            isBridgeRoom = true,
            participantIds = leadId,
            banterLimit = 2,
            bridgeAware = false,
        )
        db.conversationDao().upsert(bridge)
        preferences.setLastConversation(bridge.id)
        return bridge
    }

    /** Invites a specific present Bridge character to jump in and reply next without a new user message. */
    suspend fun nudgeBridgeSpeaker(conversationId: String, speakerCharacterId: String): Long? {
        val conversation = db.conversationDao().getById(conversationId) ?: return null
        if (!conversation.isBridgeRoom) return null
        val all = db.messageDao().getAllForConversation(conversationId)
        val anchorUserId = all.lastOrNull { it.role == "user" }?.id ?: 0L
        val assistantId = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "assistant",
                content = "",
                createdAt = System.currentTimeMillis(),
                modeId = if (speakerCharacterId == conversation.characterId) conversation.currentModeId else null,
                isStreaming = true,
                speakerCharacterId = speakerCharacterId,
            )
        )
        db.conversationDao().touch(conversationId, System.currentTimeMillis())
        startGeneration(conversationId, anchorUserId, assistantId)
        return assistantId
    }

    /**
     * Launches a 1-tap Overseer Bridge Roll Call:
     * Ensures spotlighted operatives are present on the Bridge, ensures banterLimit covers the chain,
     * inserts the clean user request + pre-resolved `role = "fleet"` HUD telemetry card, and starts
     * Mimi (`O1-000`) at the helm so she summarizes the mesh and hands the mic down the chain.
     */
    suspend fun launchBridgeRollCall(
        conversationId: String,
        prepared: com.chirasu.mimiai.network.OverseerRollCallEngine.PreparedRollCall,
    ): Long? {
        val conversation = db.conversationDao().getById(conversationId) ?: return null
        if (!conversation.isBridgeRoom) return null
        val now = System.currentTimeMillis()

        val participants = com.chirasu.mimiai.network.OverseerBridgeEngine.parseParticipantIds(
            conversation.participantIds,
            conversation.characterId,
        ).toMutableList()
        var rosterChanged = false
        prepared.spotlightCharacterIds.forEach { cid ->
            if (cid !in participants) {
                participants.add(cid)
                rosterChanged = true
            }
        }
        if (rosterChanged) {
            db.conversationDao().setParticipantIds(conversationId, participants.joinToString(","), now)
        }
        val neededBanter = prepared.spotlightCharacterIds.size.coerceIn(1, com.chirasu.mimiai.network.OverseerBridgeEngine.MAX_BANTER_LIMIT)
        if (conversation.banterLimit < neededBanter) {
            db.conversationDao().setBanterLimit(conversationId, neededBanter, now)
        }

        val userId = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "user",
                content = prepared.visibleUserPrompt,
                createdAt = now,
                modeId = conversation.currentModeId,
            )
        )
        db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "fleet",
                content = prepared.fleetSitrepJson,
                createdAt = now + 1,
            )
        )
        val assistantId = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "assistant",
                content = "",
                createdAt = now + 2,
                modeId = conversation.currentModeId,
                isStreaming = true,
                speakerCharacterId = conversation.characterId, // Mimi (O1-000) opens the Roll Call
            )
        )
        db.conversationDao().touch(conversationId, now + 2)
        preferences.setLastConversation(conversationId)
        startGeneration(conversationId, userId, assistantId)
        return assistantId
    }

    suspend fun createConversation(characterId: String): ConversationEntity {
        val modes = db.characterDao().getModes(characterId)
        val defaultMode = modes.firstOrNull()?.id
        val now = System.currentTimeMillis()
        val conversation = ConversationEntity(
            id = UUID.randomUUID().toString(),
            characterId = characterId,
            title = "New chat",
            createdAt = now,
            updatedAt = now,
            currentModeId = defaultMode,
        )
        db.conversationDao().upsert(conversation)
        preferences.setSelectedCharacter(characterId)
        preferences.setLastConversation(conversation.id)
        return conversation
    }

    suspend fun send(
        conversationId: String,
        text: String,
        imageRefs: List<String> = emptyList(),
    ): Long? {
        val trimmed = text.trim()
        if (trimmed.isBlank() && imageRefs.isEmpty()) return null
        val imageRef = ImageRefs.encode(imageRefs)
        val conversation = db.conversationDao().getById(conversationId) ?: return null
        val now = System.currentTimeMillis()

        // Mimi's /deploy-keys command: store it redacted and keep the password in memory only.
        val deploy = if (conversation.characterId == BuiltIns.CHARACTER_MIMI) FleetDeployCommand.parse(trimmed) else null
        val userId = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "user",
                content = deploy?.redacted ?: trimmed,
                createdAt = now,
                modeId = conversation.currentModeId,
                imageRef = imageRef,
            )
        )
        if (deploy != null) FleetDeployCommand.stash(userId, deploy.password)

        // Markers only — the service resolves both once the route is known. Vision is marked
        // first so the thread reads user -> looked at the image -> searched -> reply.
        // A deploy command is an action, not a question: no search, fleet probe or memory.
        if (deploy == null) {
            if (imageRefs.isNotEmpty()) markPendingVision(conversation, imageRefs, trimmed, now)
            val fleetMarked = if (conversation.characterId == BuiltIns.CHARACTER_MIMI) {
                markPendingFleet(conversation, trimmed, now)
            } else {
                FleetRegistry.isFleetQuery(trimmed, conversation.characterId)
            }
            // Do not trigger web search on Constellation fleet/SitRep queries unless the user
            // explicitly commanded a web search ("search online...", "google...").
            if (!fleetMarked || SearchIntent.decide(trimmed).certainty == SearchIntent.Certainty.DEFINITE) {
                markPendingSearch(conversation, trimmed, now)
            }
        }

        val initialSpeakerId = if (conversation.isBridgeRoom) {
            val allChars = db.characterDao().getAll()
            val lead = allChars.firstOrNull { it.id == conversation.characterId } ?: allChars.firstOrNull()
            if (lead != null) {
                val participants = com.chirasu.mimiai.network.OverseerBridgeEngine.resolveParticipants(conversation, allChars)
                com.chirasu.mimiai.network.OverseerBridgeEngine.resolveInitialSpeaker(trimmed, participants, lead).id
            } else {
                conversation.characterId
            }
        } else {
            null
        }

        val assistantId = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "assistant",
                content = "",
                createdAt = System.currentTimeMillis(),
                modeId = if (initialSpeakerId == null || initialSpeakerId == conversation.characterId) conversation.currentModeId else null,
                isStreaming = true,
                speakerCharacterId = initialSpeakerId,
            )
        )
        val visibleText = deploy?.redacted ?: trimmed
        if (conversation.title == "New chat" && !conversation.isBridgeRoom) {
            db.conversationDao().rename(conversationId, makeTitle(visibleText.ifBlank { "Image" }), now)
        } else {
            db.conversationDao().touch(conversationId, now)
        }
        preferences.setLastConversation(conversationId)
        if (deploy == null) maybeRemember(initialSpeakerId ?: conversation.characterId, trimmed)
        startGeneration(conversationId, userId, assistantId)
        return assistantId
    }

    suspend fun regenerate(conversationId: String, assistantMessageId: Long) {
        val msg = db.messageDao().getById(assistantMessageId) ?: return
        if (msg.role != "assistant") return
        val all = db.messageDao().getAllForConversation(conversationId)
        val previousUser = all.lastOrNull { it.id < assistantMessageId && it.role == "user" } ?: return
        db.messageDao().updateStreaming(assistantMessageId, "", true, null)
        // Reset any fleet/SitRep/PQC-audit rows belonging to this turn back to pending so Retry re-probes live telemetry.
        all.filter { it.role == "fleet" && it.id > previousUser.id && it.id < assistantMessageId }
            .forEach { fleetRow ->
                val obj = runCatching { JSONObject(fleetRow.content) }.getOrNull() ?: return@forEach
                when {
                    obj.optBoolean("sitrep", false) -> {
                        val reset = JSONObject()
                            .put("sitrep", true)
                            .put("pending", true)
                            .put("totalNodes", obj.optInt("totalNodes", FleetRegistry.ALL_NODES.size))
                            .toString()
                        db.messageDao().updateContent(fleetRow.id, reset)
                    }
                    obj.optBoolean("pqcAudit", false) -> {
                        val reset = JSONObject()
                            .put("pqcAudit", true)
                            .put("pending", true)
                            .put("totalNodes", obj.optInt("totalNodes", FleetRegistry.ALL_NODES.size))
                            .toString()
                        db.messageDao().updateContent(fleetRow.id, reset)
                    }
                    obj.optBoolean("updateSweep", false) -> {
                        val reset = JSONObject()
                            .put("updateSweep", true)
                            .put("pending", true)
                            .put("totalNodes", obj.optInt("totalNodes", FleetRegistry.ALL_NODES.size))
                            .toString()
                        db.messageDao().updateContent(fleetRow.id, reset)
                    }
                    else -> {
                        val reset = JSONObject()
                            .put("node", obj.optString("node"))
                            .put("ip", obj.optString("ip"))
                            .put("persona", obj.optString("persona"))
                            .put("isExitNode", obj.optBoolean("isExitNode", false))
                            .put("action", obj.optString("action", "probe"))
                            .put("command", obj.optString("command", ""))
                            .put("inspectArg", obj.optString("inspectArg", ""))
                            .put("residentName", obj.optString("residentName", ""))
                            .put("residentDesignation", obj.optString("residentDesignation", ""))
                            .put("directResident", obj.optBoolean("directResident", false))
                            .put("force", obj.optBoolean("force", false))
                            .put("pending", true)
                            .toString()
                        db.messageDao().updateContent(fleetRow.id, reset)
                    }
                }
            }
        startGeneration(conversationId, previousUser.id, assistantMessageId)
    }

    suspend fun editUserAndRegenerate(conversationId: String, userMessageId: Long, newText: String) {
        val trimmed = newText.trim()
        if (trimmed.isBlank()) return
        val user = db.messageDao().getById(userMessageId) ?: return
        if (user.role != "user") return
        val conversation0 = db.conversationDao().getById(conversationId) ?: return
        // Same rule as send(): an edited /deploy-keys message is stored redacted.
        val deploy = if (conversation0.characterId == BuiltIns.CHARACTER_MIMI) FleetDeployCommand.parse(trimmed) else null
        db.messageDao().updateContent(userMessageId, deploy?.redacted ?: trimmed)
        if (deploy != null) FleetDeployCommand.stash(userMessageId, deploy.password)
        // Takes the vision row with it, since that row sits after the user message.
        db.messageDao().deleteAfter(conversationId, userMessageId)
        val conversation = db.conversationDao().getById(conversationId) ?: return
        // So re-mark it: without this, editing the caption on a photo left the character insisting
        // she couldn't see a picture still sitting directly above her reply.
        val refs = ImageRefs.decode(user.imageRef)
        if (refs.isNotEmpty()) {
            markPendingVision(conversation, refs, trimmed, System.currentTimeMillis())
        }
        if (deploy == null) {
            val now = System.currentTimeMillis()
            val fleetMarked = if (conversation.characterId == BuiltIns.CHARACTER_MIMI) {
                markPendingFleet(conversation, trimmed, now)
            } else {
                FleetRegistry.isFleetQuery(trimmed, conversation.characterId)
            }
            if (!fleetMarked || SearchIntent.decide(trimmed).certainty == SearchIntent.Certainty.DEFINITE) {
                markPendingSearch(conversation, trimmed, now)
            }
        }
        val assistantId = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "assistant",
                content = "",
                createdAt = System.currentTimeMillis(),
                modeId = conversation.currentModeId,
                isStreaming = true,
            )
        )
        startGeneration(conversationId, userMessageId, assistantId)
    }

    suspend fun deleteMessage(id: Long) = db.messageDao().delete(id)

    fun cancelGeneration(assistantMessageId: Long) {
        val intent = Intent(context, ChatGenerationService::class.java).apply {
            action = ChatGenerationService.ACTION_CANCEL
            putExtra(ChatGenerationService.EXTRA_ASSISTANT_MESSAGE_ID, assistantMessageId)
        }
        // A plain startService throws if the process happens to be in the background by the
        // time the tap is delivered; the stop is best-effort either way.
        runCatching { context.startService(intent) }
    }

    private suspend fun startGeneration(conversationId: String, userMessageId: Long, assistantMessageId: Long) {
        val intent = Intent(context, ChatGenerationService::class.java).apply {
            action = ChatGenerationService.ACTION_GENERATE
            putExtra(ChatGenerationService.EXTRA_CONVERSATION_ID, conversationId)
            putExtra(ChatGenerationService.EXTRA_USER_MESSAGE_ID, userMessageId)
            putExtra(ChatGenerationService.EXTRA_ASSISTANT_MESSAGE_ID, assistantMessageId)
        }
        // Android 12+ throws ForegroundServiceStartNotAllowedException if the process has
        // slipped into the background. Surface it on the message instead of leaving a
        // placeholder bubble spinning forever.
        runCatching { ContextCompat.startForegroundService(context, intent) }
            .onFailure { e ->
                db.messageDao().finalizeAssistant(
                    id = assistantMessageId,
                    content = "",
                    error = e.message ?: "Could not start the generation service",
                    routeId = null,
                    model = null,
                    modeId = null,
                    durationMs = null,
                )
            }
    }

    /**
     * Marks that an image needs describing. Same shape as [markPendingSearch] and for the same
     * reason: the vision node and model are resolved inside the generation service, and the row
     * has to exist before the assistant message so PromptBuilder can find it.
     */
    private suspend fun markPendingVision(
        conversation: ConversationEntity,
        imageRefs: List<String>,
        caption: String,
        now: Long,
    ) {
        if (imageRefs.isEmpty()) return
        db.messageDao().insert(
            MessageEntity(
                conversationId = conversation.id,
                role = "vision",
                content = JSONObject()
                    .put("imageRef", ImageRefs.encode(imageRefs))
                    .put("pending", true)
                    .apply { if (caption.isNotBlank()) put("caption", caption) }
                    .toString(),
                createdAt = now,
            )
        )
    }

    /**
     * Re-runs the describe step for a message's images and regenerates the reply.
     *
     * Only offered on the newest user message. New rows always get the highest ids, so anything
     * re-inserted lands at the end of the thread — doing this mid-conversation would reorder it.
     */
    suspend fun redescribe(conversationId: String, userMessageId: Long) {
        val user = db.messageDao().getById(userMessageId) ?: return
        if (user.role != "user") return
        val refs = ImageRefs.decode(user.imageRef)
        if (refs.isEmpty()) return
        val conversation = db.conversationDao().getById(conversationId) ?: return

        // Drops the stale vision row and the reply built on it.
        db.messageDao().deleteAfter(conversationId, userMessageId)
        markPendingVision(conversation, refs, user.content, System.currentTimeMillis())

        val assistantId = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "assistant",
                content = "",
                createdAt = System.currentTimeMillis(),
                modeId = conversation.currentModeId,
                isStreaming = true,
            )
        )
        startGeneration(conversationId, userMessageId, assistantId)
    }

    /**
     * Only *marks* that a search may be wanted. The decision and the query are made by
     * [com.chirasu.mimiai.network.SearchPlanner] inside the generation service, which is where the
     * route and model are resolved. The row is created here so it lands before the assistant
     * message and the thread reads user -> search -> reply.
     */
    private suspend fun markPendingSearch(
        conversation: ConversationEntity,
        text: String,
        now: Long,
        forced: Boolean = false,
    ) {
        if (!forced && !preferences.searchArmed.first()) return
        if (preferences.searchUrl.first().isBlank()) return
        val decision = SearchIntent.decide(text)
        if (!forced && decision.certainty == SearchIntent.Certainty.NO) return

        db.messageDao().insert(
            MessageEntity(
                conversationId = conversation.id,
                role = "search",
                content = JSONObject()
                    .put("query", decision.query.ifBlank { text })
                    .put("pending", true)
                    .put("forced", forced || decision.certainty == SearchIntent.Certainty.DEFINITE)
                    .toString(),
                createdAt = now,
            )
        )
    }


    /**
     * Re-runs a reply with a forced search. The assistant row is deleted and re-created so the
     * search row lands *before* it — PromptBuilder only considers search rows with a lower id
     * than the assistant message it's building for.
     */
    suspend fun regenerateWithSearch(conversationId: String, assistantMessageId: Long) {
        val conversation = db.conversationDao().getById(conversationId) ?: return
        if (preferences.searchUrl.first().isBlank()) return
        val all = db.messageDao().getAllForConversation(conversationId)
        val previousUser = all.lastOrNull { it.id < assistantMessageId && it.role == "user" } ?: return

        db.messageDao().delete(assistantMessageId)
        markPendingSearch(conversation, previousUser.content, System.currentTimeMillis(), forced = true)

        val assistantId = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = "assistant",
                content = "",
                createdAt = System.currentTimeMillis(),
                modeId = conversation.currentModeId,
                isStreaming = true,
            )
        )
        startGeneration(conversationId, previousUser.id, assistantId)
    }

    /** One pending fleet row per node mentioned, or a single all-hands row for SitRep sweeps. Returns true if any row was inserted. */
    private suspend fun markPendingFleet(
        conversation: ConversationEntity,
        text: String,
        now: Long,
    ): Boolean {
        if (FleetRegistry.isSitRepQuery(text)) {
            db.messageDao().insert(
                MessageEntity(
                    conversationId = conversation.id,
                    role = "fleet",
                    content = JSONObject()
                        .put("sitrep", true)
                        .put("pending", true)
                        .put("totalNodes", FleetRegistry.ALL_NODES.size)
                        .toString(),
                    createdAt = now,
                )
            )
            return true
        }

        val controlIntent = com.chirasu.mimiai.network.FleetControlPlane.parseIntent(text, conversation.characterId)
        if (controlIntent != null && controlIntent.targets.isNotEmpty()) {
            if (controlIntent is com.chirasu.mimiai.network.FleetControlIntent.PqcAudit && controlIntent.allFleet) {
                db.messageDao().insert(
                    MessageEntity(
                        conversationId = conversation.id,
                        role = "fleet",
                        content = JSONObject()
                            .put("pqcAudit", true)
                            .put("pending", true)
                            .put("totalNodes", FleetRegistry.ALL_NODES.size)
                            .toString(),
                        createdAt = now,
                    )
                )
                return true
            }
            if (controlIntent is com.chirasu.mimiai.network.FleetControlIntent.CheckUpdates && controlIntent.allFleet) {
                db.messageDao().insert(
                    MessageEntity(
                        conversationId = conversation.id,
                        role = "fleet",
                        content = JSONObject()
                            .put("updateSweep", true)
                            .put("pending", true)
                            .put("totalNodes", FleetRegistry.ALL_NODES.size)
                            .toString(),
                        createdAt = now,
                    )
                )
                return true
            }
            val cmdText = when (controlIntent) {
                is com.chirasu.mimiai.network.FleetControlIntent.ExecCommand -> controlIntent.command
                is com.chirasu.mimiai.network.FleetControlIntent.InstallPackage -> controlIntent.packages
                is com.chirasu.mimiai.network.FleetControlIntent.InspectNode -> controlIntent.targetArg
                is com.chirasu.mimiai.network.FleetControlIntent.InvestigateNode -> controlIntent.query
                is com.chirasu.mimiai.network.FleetControlIntent.ResidentDispatch -> controlIntent.query
                else -> ""
            }
            val inspectArg = when (controlIntent) {
                is com.chirasu.mimiai.network.FleetControlIntent.InspectNode -> controlIntent.targetArg
                is com.chirasu.mimiai.network.FleetControlIntent.InvestigateNode -> controlIntent.serviceHint
                is com.chirasu.mimiai.network.FleetControlIntent.ResidentDispatch -> controlIntent.serviceHint
                else -> ""
            }
            val forceFlag = when (controlIntent) {
                is com.chirasu.mimiai.network.FleetControlIntent.RebootNode -> controlIntent.force
                is com.chirasu.mimiai.network.FleetControlIntent.ShutdownNode -> controlIntent.force
                is com.chirasu.mimiai.network.FleetControlIntent.ApplyUpdates -> controlIntent.force
                else -> false
            }
            val directResFlag = (controlIntent as? com.chirasu.mimiai.network.FleetControlIntent.ResidentDispatch)?.directMode ?: false
            controlIntent.targets.forEach { target ->
                val resProfile = if (controlIntent is com.chirasu.mimiai.network.FleetControlIntent.ResidentDispatch) {
                    val resId = controlIntent.residentByHost[target.hostname]
                    resId?.let { ResidentRegistry.byNameOrAlias(it) } ?: ResidentRegistry.resolveForQuery(text, target)
                } else null
                val perHostArg = if (controlIntent is com.chirasu.mimiai.network.FleetControlIntent.ResidentDispatch) {
                    controlIntent.serviceByHost[target.hostname] ?: inspectArg
                } else inspectArg
                db.messageDao().insert(
                    MessageEntity(
                        conversationId = conversation.id,
                        role = "fleet",
                        content = JSONObject()
                            .put("node", target.hostname)
                            .put("ip", target.ip)
                            .put("persona", target.personaLabel)
                            .put("isExitNode", target.isExitNode)
                            .put("action", controlIntent.actionType)
                            .put("command", cmdText)
                            .put("inspectArg", perHostArg)
                            .put("residentName", resProfile?.name.orEmpty())
                            .put("residentDesignation", resProfile?.designation.orEmpty())
                            .put("directResident", directResFlag)
                            .put("force", forceFlag)
                            .put("pending", true)
                            .toString(),
                        createdAt = now,
                    )
                )
            }
            return true
        }

        val targets = FleetRegistry.resolveTargets(text, conversation.characterId)
        if (targets.isEmpty()) return false
        val lower = text.lowercase()
        val namedByHostOrIp = targets.any { lower.contains(it.hostname) || lower.contains(it.ip) }
        if (!FleetRegistry.isFleetQuery(text, conversation.characterId) && !namedByHostOrIp) return false

        targets.forEach { target ->
            db.messageDao().insert(
                MessageEntity(
                    conversationId = conversation.id,
                    role = "fleet",
                    content = JSONObject()
                        .put("node", target.hostname)
                        .put("ip", target.ip)
                        .put("persona", target.personaLabel)
                        .put("action", com.chirasu.mimiai.network.FleetControlIntent.ACTION_PROBE)
                        .put("pending", true)
                        .toString(),
                    createdAt = now,
                )
            )
        }
        return true
    }

    private suspend fun maybeRemember(characterId: String, text: String) {
        if (!preferences.autoMemory.first()) return
        val lower = text.lowercase()
        val triggers = listOf("remember that", "remember this", "note that", "from now on")
        if (triggers.none { lower.contains(it) }) return
        val cleaned = text
            .replace(Regex("(?i)^.*?(remember that|remember this|note that|from now on)\\s*[:,-]?\\s*"), "")
            .trim()
            .ifBlank { text.trim() }
        db.memoryDao().insert(
            MemoryEntity(
                characterId = characterId,
                text = cleaned,
                createdAt = System.currentTimeMillis(),
            )
        )
    }

    private fun makeTitle(text: String): String {
        val single = text.replace(Regex("\\s+"), " ").trim()
        val words = single.split(" ").take(7).joinToString(" ")
        return if (single.length > words.length) "$words…" else words.take(64)
    }
}
