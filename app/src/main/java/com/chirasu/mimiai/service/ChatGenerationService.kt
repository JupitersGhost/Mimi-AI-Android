package com.chirasu.mimiai.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.MainActivity
import com.chirasu.mimiai.MimiAiApp
import com.chirasu.mimiai.R
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.canText
import com.chirasu.mimiai.data.canSee
import com.chirasu.mimiai.network.AiMessage
import com.chirasu.mimiai.network.GenerationRequest
import com.chirasu.mimiai.network.PromptBuilder
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.SearchPlanner
import com.chirasu.mimiai.network.SummaryEngine
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.network.FleetControlIntent
import com.chirasu.mimiai.network.FleetControlPlane
import com.chirasu.mimiai.network.FleetKeyManager
import com.chirasu.mimiai.network.FleetSsh
import com.chirasu.mimiai.network.FleetSshClient
import com.chirasu.mimiai.network.FleetTelemetry
import com.chirasu.mimiai.network.TailnetGuard
import com.chirasu.mimiai.util.ImageRefs
import com.chirasu.mimiai.util.ImageStore
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class ChatGenerationService : Service() {
    companion object {
        const val ACTION_GENERATE = "com.chirasu.mimiai.GENERATE"
        const val ACTION_CANCEL = "com.chirasu.mimiai.CANCEL"
        const val EXTRA_CONVERSATION_ID = "conversation_id"
        const val EXTRA_USER_MESSAGE_ID = "user_message_id"
        const val EXTRA_ASSISTANT_MESSAGE_ID = "assistant_message_id"
        private const val FOREGROUND_ID = 41
        /** Tracks unkeyed nodes already attempted for background key deployment in this session so we never re-hammer them. */
        private val attemptedAutoKeyDeploy: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<Long, Job>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val assistantMessageId = intent?.getLongExtra(EXTRA_ASSISTANT_MESSAGE_ID, -1L) ?: -1L
        if (intent?.action == ACTION_CANCEL) {
            if (assistantMessageId >= 0) {
                val active = jobs[assistantMessageId]
                if (active != null) {
                    // Let the generation coroutine finalize its own message in NonCancellable
                    // context before its finally block removes the foreground service.
                    active.cancel()
                } else {
                    // Handles a late Stop tap after process/service state changed.
                    scope.launch {
                        val existing = AppGraph.db.messageDao().getById(assistantMessageId)
                        if (existing != null && existing.isStreaming) {
                            AppGraph.db.messageDao().updateStreaming(
                                assistantMessageId,
                                existing.content.ifBlank { "Generation stopped." },
                                false,
                                null,
                            )
                        }
                        if (jobs.isEmpty()) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            }
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_GENERATE) return START_NOT_STICKY
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID) ?: return START_NOT_STICKY
        val userMessageId = intent.getLongExtra(EXTRA_USER_MESSAGE_ID, -1L)
        if (userMessageId < 0 || assistantMessageId < 0) return START_NOT_STICKY

        // API 34+ requires the foreground service type to be supplied when promoting.
        val editionTitle = "${com.chirasu.mimiai.util.DevicePlatform.notificationEditionTitle} (◕‿◕)✨"
        ServiceCompat.startForeground(
            this,
            FOREGROUND_ID,
            activeNotification(editionTitle, if (jobs.isEmpty()) "Preparing response…" else "${jobs.size + 1} replies generating…", conversationId),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        // LAZY start: a fast-completing generation must not run its finally block (which
        // removes the job) before the job has been registered in the map.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                generate(conversationId, assistantMessageId)
            } finally {
                jobs.remove(assistantMessageId)
                if (jobs.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    updateForeground(editionTitle, "${jobs.size} replies generating…", conversationId)
                }
            }
        }
        jobs[assistantMessageId] = job
        job.start()
        return START_NOT_STICKY
    }

    private suspend fun generate(conversationId: String, assistantMessageId: Long) {
        val db = AppGraph.db
        val conversation = db.conversationDao().getById(conversationId) ?: return
        if (!conversation.isBridgeRoom) {
            generateSingleTurn(
                conversationId = conversationId,
                assistantMessageId = assistantMessageId,
                speakerOverride = null,
                bridgeParticipants = emptyList(),
                banterRemaining = 0,
            )
            return
        }

        val allCharacters = db.characterDao().getAll()
        val lead = allCharacters.firstOrNull { it.id == conversation.characterId }
            ?: allCharacters.firstOrNull()
            ?: return
        val participants = com.chirasu.mimiai.network.OverseerBridgeEngine.resolveParticipants(conversation, allCharacters)
        val initialRow = db.messageDao().getById(assistantMessageId)
        val preUserMsg = db.messageDao().getAllForConversation(conversationId)
            .lastOrNull { it.id < assistantMessageId && it.role == "user" }
        var currentSpeaker = initialRow?.speakerCharacterId
            ?.let { sid -> participants.firstOrNull { it.id == sid } ?: allCharacters.firstOrNull { it.id == sid } }
            ?: com.chirasu.mimiai.network.OverseerBridgeEngine.resolveInitialSpeaker(
                userText = preUserMsg?.content.orEmpty(),
                participants = participants,
                defaultLead = lead,
            )
        if (initialRow?.speakerCharacterId != currentSpeaker.id) {
            db.messageDao().setSpeakerCharacterId(assistantMessageId, currentSpeaker.id)
        }

        val maxHops = conversation.banterLimit.coerceIn(0, com.chirasu.mimiai.network.OverseerBridgeEngine.MAX_BANTER_LIMIT)
        var lastRawReply = generateSingleTurn(
            conversationId = conversationId,
            assistantMessageId = assistantMessageId,
            speakerOverride = currentSpeaker,
            bridgeParticipants = participants,
            banterRemaining = maxHops,
        ) ?: return

        val spokenIds = mutableSetOf(currentSpeaker.id)
        val currentJob = kotlinx.coroutines.currentCoroutineContext()[Job]
        var hop = 0
        while (hop < maxHops && kotlinx.coroutines.currentCoroutineContext().isActive) {
            val nextSpeaker = com.chirasu.mimiai.network.OverseerBridgeEngine.detectNextSpeaker(
                rawReplyText = lastRawReply,
                currentSpeakerId = currentSpeaker.id,
                participants = participants,
                spokenIdsInTurn = spokenIds,
                banterRemaining = maxHops - hop,
            ) ?: break

            val nextMsgId = db.messageDao().insert(
                com.chirasu.mimiai.data.MessageEntity(
                    conversationId = conversationId,
                    role = "assistant",
                    content = "",
                    createdAt = System.currentTimeMillis(),
                    modeId = if (nextSpeaker.id == conversation.characterId) conversation.currentModeId else null,
                    isStreaming = true,
                    speakerCharacterId = nextSpeaker.id,
                )
            )
            if (currentJob != null) jobs[nextMsgId] = currentJob
            try {
                lastRawReply = generateSingleTurn(
                    conversationId = conversationId,
                    assistantMessageId = nextMsgId,
                    speakerOverride = nextSpeaker,
                    bridgeParticipants = participants,
                    banterRemaining = (maxHops - hop - 1).coerceAtLeast(0),
                ) ?: break
            } finally {
                jobs.remove(nextMsgId)
            }
            currentSpeaker = nextSpeaker
            spokenIds += nextSpeaker.id
            hop++
        }
    }

    private suspend fun generateSingleTurn(
        conversationId: String,
        assistantMessageId: Long,
        speakerOverride: com.chirasu.mimiai.data.CharacterEntity?,
        bridgeParticipants: List<com.chirasu.mimiai.data.CharacterEntity>,
        banterRemaining: Int,
    ): String? {
        val db = AppGraph.db
        val builder = PromptBuilder(db)
        val started = System.currentTimeMillis()
        try {
            // Route first: which backend answers determines the context window everything else
            // is budgeted against.
            val conversation = db.conversationDao().getById(conversationId)
                ?: error("Conversation not found")
            val character = speakerOverride
                ?: db.characterDao().getById(conversation.characterId)
                ?: error("Character not found")

            // Unified Sovereign Agent Tool commands (/rag, /pqc, /tools) — only on the initial turn
            val preMsgs = db.messageDao().getAllForConversation(conversationId)
            val preUserMsg = preMsgs.lastOrNull { it.id < assistantMessageId && it.role == "user" }
            val isHandoffFollowUp = conversation.isBridgeRoom &&
                preMsgs.lastOrNull { it.id < assistantMessageId && (it.role == "user" || it.role == "assistant") }?.role == "assistant"
            if (!isHandoffFollowUp && preUserMsg != null) {
                val directTool = com.chirasu.mimiai.agent.AgentToolEngine.tryHandleDirectCommand(this, preUserMsg.content)
                if (directTool != null && directTool.handledDirectly) {
                    val dur = System.currentTimeMillis() - started
                    db.messageDao().finalizeAssistant(
                        id = assistantMessageId,
                        content = directTool.markdownSummary,
                        error = null,
                        routeId = "local-tool",
                        model = "Mimi Tool (${directTool.toolName})",
                        modeId = conversation.currentModeId,
                        durationMs = dur,
                    )
                    db.conversationDao().touch(conversationId, System.currentTimeMillis())
                    return null
                }
            }

            // Mimi exclusive: handle direct passwordless SSH fleet deployment & Tailnet sync commands
            if (!isHandoffFollowUp && character.id == BuiltIns.CHARACTER_MIMI) {
                if (preUserMsg != null && handleTailnetSyncCommand(conversationId, assistantMessageId, preUserMsg.content)) {
                    return null
                }
                if (preUserMsg != null && handleDeployKeyCommand(conversationId, assistantMessageId, preUserMsg.id, preUserMsg.content)) {
                    return null
                }
            }

            val routeId = conversation.routeOverrideId ?: character.preferredRouteId
            val preferred = db.routeDao().getById(routeId) ?: error("Preferred backend route is missing")
            if (!preferred.isEnabled) error("${preferred.displayName} is disabled")

            val pinnedDocIds = conversation.pinnedDocIds
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            // Smart Auto Mode (Gemini-style task-aware compute routing): picks the optimal online
            // node for this prompt before budgeting context so PromptBuilder gets the real window.
            var smartDecision: com.chirasu.mimiai.network.SmartRouteSelector.Decision? = null
            val requestedMode = conversation.currentModeId?.let { db.characterDao().getMode(it) }
            val effortIntent = conversation.effortOverride ?: requestedMode?.effortOverride ?: character.defaultEffort
            var route = if (preferred.backendType == "SMART_AUTO") {
                val allRoutes = db.routeDao().getAll()
                val statuses = AppGraph.routeMonitor.statuses.value
                val details = AppGraph.routeMonitor.details.value
                val hasGguf = AppGraph.localGguf.resolveModelFile(null) != null
                val decision = com.chirasu.mimiai.network.SmartRouteSelector.selectBestRoute(
                    prompt = preUserMsg?.content.orEmpty(),
                    effortRequested = effortIntent,
                    routes = allRoutes,
                    statuses = statuses,
                    details = details,
                    hasPinnedDocs = pinnedDocIds.isNotEmpty(),
                    hasLocalGgufModel = hasGguf,
                    deviceThermalElevated = com.chirasu.mimiai.util.DevicePlatform.isThermalThrottled(this),
                )
                smartDecision = decision
                decision?.route ?: resolveRoute(preferred)
            } else {
                // Fall back to whatever is actually online instead of failing the message.
                resolveRoute(preferred)
            }
            var health = AppGraph.routeMonitor.details.value[route.id]

            // Self-host reboot guard: if the user commanded Mimi to reboot the exact node currently
            // serving her LLM route (and it will execute immediately rather than awaiting confirmation),
            // fail over to Local GGUF or another online node *before* rebooting it.
            val confirmDestructiveNow = AppGraph.preferences.fleetConfirmDestructive.first()
            val rebootIps = db.messageDao().getAllForConversation(conversationId)
                .filter { it.role == "fleet" && it.id < assistantMessageId }
                .mapNotNull { runCatching { JSONObject(it.content) }.getOrNull() }
                .filter {
                    it.optBoolean("pending", false) &&
                        (it.optString("action") == FleetControlIntent.ACTION_REBOOT ||
                            it.optString("action") == FleetControlIntent.ACTION_SHUTDOWN) &&
                        (!confirmDestructiveNow || it.optBoolean("force", false))
                }
                .map { it.optString("ip") }
                .toSet()
            if (route.host in rebootIps) {
                route = resolveRoute(route, forceAlternate = true)
                health = AppGraph.routeMonitor.details.value[route.id]
            }

            // Resolve any pending search now that the route and model are known — the planner
            // needs a model to decide with, and this must finish before the prompt is built.
            resolvePendingSearch(conversationId, assistantMessageId, route, character.modelOverride)

            // Then the image, if one is attached. Also before the prompt is built: the
            // description is prompt material, not a turn of its own.
            resolvePendingVision(conversationId, assistantMessageId)

            // Resolve pending fleet probe, autonomous investigation, or resident operative relay.
            val directResidentReply = resolvePendingFleet(
                conversationId = conversationId,
                assistantMessageId = assistantMessageId,
                route = route,
                modelOverride = character.modelOverride,
            )
            if (!directResidentReply.isNullOrBlank()) {
                val duration = System.currentTimeMillis() - started
                val cleanDirect = directResidentReply.trim()
                db.messageDao().finalizeAssistant(
                    id = assistantMessageId,
                    content = cleanDirect,
                    error = null,
                    routeId = route.id,
                    model = character.modelOverride ?: route.model,
                    modeId = conversation.currentModeId,
                    durationMs = duration,
                )
                db.conversationDao().touch(conversationId, System.currentTimeMillis())
                val prefs = AppGraph.preferences
                if (prefs.notifyReplies.first() && !MimiAiApp.isForeground) {
                    val previewAllowed = prefs.notificationPreview.first()
                    notifyCompleted(
                        characterName = character.name,
                        body = if (previewAllowed) cleanDirect.take(180) else "Operative report complete",
                        conversationId = conversationId,
                        notificationId = (assistantMessageId % Int.MAX_VALUE).toInt(),
                    )
                }
                return null
            }

            // Every character resolves identically here — parameters, budget and trimming all
            // live in PromptBuilder, so a custom character on a new device behaves the same way.
            val plan = builder.build(
                conversationId = conversationId,
                assistantMessageId = assistantMessageId,
                route = route,
                windowTokens = route.contextWindow ?: health?.contextTokens,
                thinkingSupported = AppGraph.routeMonitor.effectiveThinking(route),
                speakerOverride = speakerOverride,
            )

            val ctx = plan
            val model = plan.model
            val maxTokens = plan.maxTokens
            val effort = plan.effort

            updateForeground(ctx.character.name, "Replying via ${route.displayName}…", conversationId)

            // Project Resonance: Device Telemetry Injection
            val batteryManager = getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
            val batteryPct = batteryManager.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val isCharging = batteryManager.isCharging
            val batteryState = "$batteryPct%" + if (isCharging) " (Charging)" else ""
            val timeFmt = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date())
            val dateFmt = java.text.SimpleDateFormat("EEEE, MMMM d, yyyy", java.util.Locale.getDefault()).format(java.util.Date())
            
            val telemetryBlock = if (route.backendType == "ONBOARD" || route.backendType == "AUTO") {
                "\n\n[SYSTEM TELEMETRY]\nTime: $timeFmt\nDate: $dateFmt\nBattery: $batteryState\n(Incorporate context naturally if relevant)"
            } else ""

            val allHistory = db.messageDao().getAllForConversation(conversationId)
            val lastUserMsg = allHistory.lastOrNull { it.id < assistantMessageId && it.role == "user" }?.content.orEmpty()
            val fleetTarget = FleetRegistry.resolveTarget(lastUserMsg, character.id)
            val isSitRep = FleetRegistry.isSitRepQuery(lastUserMsg)
            val isFleet = FleetRegistry.isFleetQuery(lastUserMsg, character.id)
            val hasChirasuToolsClearance = character.id == com.chirasu.mimiai.data.BuiltIns.CHARACTER_MIMI ||
                character.id == com.chirasu.mimiai.data.BuiltIns.CHARACTER_TESSA ||
                character.id.startsWith("chirasu_")
            val nonMimiFleetDirective = if (!hasChirasuToolsClearance && (isSitRep || (fleetTarget != null && isFleet))) {
                if (isSitRep) {
                    "\n\n[FLEET CLEARANCE RESTRICTION: The user is requesting a Constellation Situation Report / Fleet Status. You do NOT possess overseer clearance keys for the Headscale/Tailnet network. Only Operator Mimi (O1-000) and Dr. Tessa Ashcroft (O1-030) hold CHIRASU systems clearance. Decline politely in your own authentic persona and tell Senpai/Void-sama to switch to Mimi or Tessa's terminal.]"
                } else {
                    "\n\n[FLEET CLEARANCE RESTRICTION: The user is asking about the infrastructure fleet/node '${fleetTarget?.hostname}' (Resident persona: ${fleetTarget?.residentPersonas?.joinToString()}). You do NOT possess overseer clearance keys for the Headscale/Tailnet network. Decline politely in your own authentic persona and instruct the user to ask Mimi or Tessa to check on ${fleetTarget?.residentPersonas?.firstOrNull() ?: fleetTarget?.hostname}.]"
                }
            } else ""

            // Mimi (O1-000), Tessa (O1-030), and CHIRASU operatives: ground in real roster + diagnostic & Closed-Loop SRE tools
            val lowerUser = lastUserMsg.lowercase()
            val fleetWords = listOf("constellation", "fleet", "node", "server", "machine", "tailnet", "headscale", "everyone", "devices", "sitrep", "lan", "router", "incident", "down", "offline", "logs", "gpu", "vram", "docker", "podman", "container", "esp32", "sre", "restart", "fix")
            val enableOverseerTools = hasChirasuToolsClearance &&
                (isSitRep || fleetTarget != null || fleetWords.any { lowerUser.contains(it) })
            val mimiRosterDirective = if (enableOverseerTools) {
                "\n\n[" + FleetRegistry.rosterForPrompt() +
                    "Only report live health for a node if a FLEET TELEMETRY or TOOL OBSERVATION block provides it.]" +
                    "\n" + com.chirasu.mimiai.agent.AgentToolEngine.OVERSEER_TOOL_PROTOCOL_PROMPT
            } else ""

            // Automatic offline Knowledge Vault RAG + conversation-pinned Vault docs
            val agentAutoContext = runCatching {
                com.chirasu.mimiai.agent.AgentToolEngine.buildAutomaticPromptContext(lastUserMsg)
            }.getOrDefault("").let { if (it.isNotBlank()) "\n\n$it" else "" }
            val pinnedVaultContext = if (pinnedDocIds.isNotEmpty()) {
                runCatching {
                    AppGraph.knowledgeVault.loadPinnedContext(pinnedDocIds)
                }.getOrDefault("").let { if (it.isNotBlank()) "\n\n$it" else "" }
            } else ""

            val bridgeDirective = if (conversation.isBridgeRoom) {
                com.chirasu.mimiai.network.OverseerBridgeEngine.buildBridgeSystemDirective(
                    speaker = character,
                    participants = bridgeParticipants,
                    banterRemaining = banterRemaining,
                )
            } else ""

            val req = GenerationRequest(
                route = route,
                model = model,
                systemPrompt = plan.systemPrompt + telemetryBlock + nonMimiFleetDirective + mimiRosterDirective + bridgeDirective + pinnedVaultContext + agentAutoContext,
                messages = plan.messages,
                temperature = plan.temperature,
                topP = plan.topP,
                maxTokens = maxTokens,
                effort = effort,
                contextWindow = plan.budget.window,
            )

            var activeRoute = route
            var latest = ""
            var lastDbWrite = 0L
            var firstTokenAtMs = 0L
            var failedOver = route.id != preferred.id && preferred.backendType != "SMART_AUTO"
            val streamStartedAtMs = System.currentTimeMillis()
            val onDelta: suspend (String) -> Unit = { visible ->
                val now = System.currentTimeMillis()
                if (firstTokenAtMs == 0L && visible.isNotBlank()) {
                    firstTokenAtMs = now
                }
                latest = visible
                val displayVisible = if (conversation.isBridgeRoom) {
                    com.chirasu.mimiai.network.OverseerBridgeEngine.stripHandoffDirectives(visible)
                } else visible
                // 70ms meant ~14 SQLite writes/sec, each re-emitting the whole message list to
                // Compose. 150ms still reads as smooth streaming at half the write amplification.
                if (now - lastDbWrite > 150L) {
                    db.messageDao().updateStreaming(assistantMessageId, displayVisible, true, null)
                    lastDbWrite = now
                }
            }
            val result = try {
                AppGraph.inferenceRouter.adapter(activeRoute).stream(req, onDelta)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // If a remote node went dark between RouteMonitor sweeps and no tokens have been
                // emitted yet, automatically fail over to an online fallback (e.g. Local GGUF).
                val canFailover = latest.isBlank() &&
                    kotlinx.coroutines.currentCoroutineContext().isActive &&
                    AppGraph.preferences.autoFailover.first()
                val fallback = if (canFailover) resolveRoute(activeRoute, forceAlternate = true) else activeRoute
                if (fallback.id != activeRoute.id) {
                    activeRoute = fallback
                    failedOver = true
                    updateForeground(ctx.character.name, "Failing over to ${activeRoute.displayName}…", conversationId)
                    val fbReq = req.copy(route = activeRoute, model = character.modelOverride ?: activeRoute.model)
                    AppGraph.inferenceRouter.adapter(activeRoute).stream(fbReq, onDelta)
                } else {
                    throw e
                }
            }
            var final = result.text.ifBlank { latest }
            // Bounded Read-Only Agentic Tool-Calling Loop (up to 4 steps for Mimi Overseer queries)
            if (enableOverseerTools) {
                var loopMessages = req.messages.toMutableList()
                var step = 0
                while (step < 4) {
                    val calls = com.chirasu.mimiai.agent.AgentToolEngine.parseToolCalls(final)
                    if (calls.isEmpty()) break
                    step++
                    val call = calls.first()
                    updateForeground(ctx.character.name, "Running tool ${call.name}…", conversationId)
                    db.messageDao().updateStreaming(assistantMessageId, "✧ Running Overseer tool `${call.name}(${call.argument})`…", true, null)
                    val observation = runCatching {
                        com.chirasu.mimiai.agent.AgentToolEngine.executeReadOnlyTool(this, call)
                    }.getOrElse { "Tool ${call.name} failed: ${it.message}" }
                    loopMessages.add(AiMessage("assistant", final))
                    loopMessages.add(
                        AiMessage(
                            "user",
                            "[TOOL OBSERVATION: ${call.name}(${call.argument})]\n$observation\n\nUse this live evidence to answer clearly. Only emit another [[TOOL:...]] if essential.",
                        )
                    )
                    latest = ""
                    val nextReq = req.copy(route = activeRoute, messages = loopMessages.toList())
                    val nextRes = AppGraph.inferenceRouter.adapter(activeRoute).stream(nextReq, onDelta)
                    final = nextRes.text.ifBlank { latest }
                }
                final = com.chirasu.mimiai.agent.AgentToolEngine.stripToolCalls(final)
            }

            // Closed-Loop Autonomous SRE Plan Extraction (`[[PROPOSE_PLAN:host|title|cmd|verify]]`)
            val proposedPlans = com.chirasu.mimiai.agent.AutonomousSreEngine.parsePlanDirectives(final)
            if (proposedPlans.isNotEmpty()) {
                final = com.chirasu.mimiai.agent.AutonomousSreEngine.stripPlanDirectives(final)
                proposedPlans.take(2).forEach { directive ->
                    val savedPlan = runCatching {
                        com.chirasu.mimiai.agent.AutonomousSreEngine.registerOrAutoExecutePlan(
                            context = this,
                            conversationId = conversationId,
                            directive = directive,
                            rationale = final.take(280),
                        )
                    }.getOrNull()
                    if (savedPlan != null) {
                        db.messageDao().insert(
                            com.chirasu.mimiai.data.MessageEntity(
                                conversationId = conversationId,
                                role = "sre_plan",
                                content = com.chirasu.mimiai.agent.AutonomousSreEngine.planToJson(savedPlan).toString(),
                                createdAt = System.currentTimeMillis(),
                            )
                        )
                    }
                }
            }

            // Reset idle-suspend countdown if this reply used a managed GPU route
            com.chirasu.mimiai.network.FleetPowerAndHardwareBus.touchRouteIdleSuspendTimer(this, activeRoute)
            // Record what the server actually served. llama.cpp ignores the requested model and
            // serves whatever GGUF is loaded, so the route's configured name is only a guess.
            val servedModel = result.model ?: activeRoute.model.ifBlank { model }
            val finishedAtMs = System.currentTimeMillis()
            val duration = finishedAtMs - started
            val ttftMs = if (firstTokenAtMs > 0L) (firstTokenAtMs - streamStartedAtMs).coerceAtLeast(1L) else duration
            val pqcHybridActive = runCatching { AppGraph.preferences.pqcWrapMode.first() != "off" }.getOrDefault(false)
            val extraSystemTokens = com.chirasu.mimiai.network.TokenBudget.estimate(
                telemetryBlock + nonMimiFleetDirective + mimiRosterDirective + bridgeDirective + pinnedVaultContext + agentAutoContext
            )
            val rawFinalForBridge = final
            val cleanFinal = if (conversation.isBridgeRoom) {
                com.chirasu.mimiai.network.OverseerBridgeEngine.stripHandoffDirectives(final)
            } else {
                final
            }
            val measuredPromptTokens = result.promptTokens ?: (plan.budget.promptTokens + extraSystemTokens)
            val measuredCompletionTokens = result.completionTokens ?: com.chirasu.mimiai.network.TokenBudget.estimate(cleanFinal)
            val activeHealthCtx = AppGraph.routeMonitor.details.value[activeRoute.id]?.contextTokens
            val measuredWindow = activeRoute.contextWindow ?: activeHealthCtx ?: plan.budget.window
            val telemetryJson = com.chirasu.mimiai.network.SmartRouteSelector.buildTelemetryJson(
                routeName = activeRoute.displayName,
                routeId = activeRoute.id,
                model = servedModel,
                ttftMs = ttftMs,
                durationMs = duration,
                promptTokens = measuredPromptTokens,
                completionTokens = measuredCompletionTokens,
                contextWindow = measuredWindow,
                transport = com.chirasu.mimiai.network.SmartRouteSelector.classifyTransport(activeRoute, pqcHybridActive),
                autoTier = smartDecision?.tier?.label,
                autoReason = smartDecision?.reason,
                failedOver = failedOver,
                pinnedDocsCount = pinnedDocIds.size,
                usageExact = result.promptTokens != null,
            )

            // Live traffic proof: a route that just streamed a reply is definitively ONLINE.
            AppGraph.routeMonitor.markOnline(activeRoute.id, servedModel)
            if (TailnetGuard.isTailnetHost(activeRoute.host)) {
                TailnetGuard.recordReachable("${activeRoute.host}:${activeRoute.port}")
            }

            db.messageDao().finalizeAssistant(
                id = assistantMessageId,
                content = cleanFinal.trim().ifBlank { "…" },
                error = null,
                routeId = activeRoute.id,
                model = servedModel,
                modeId = ctx.mode?.id,
                durationMs = duration,
                telemetryJson = telemetryJson,
            )
            db.conversationDao().touch(conversationId, System.currentTimeMillis())

            val prefs = AppGraph.preferences
            val notify = prefs.notifyReplies.first()
            if (notify && !MimiAiApp.isForeground) {
                val previewAllowed = prefs.notificationPreview.first()
                notifyCompleted(
                    characterName = ctx.character.name,
                    body = if (previewAllowed) cleanFinal.take(180) else "Reply complete",
                    conversationId = conversationId,
                    notificationId = (assistantMessageId % Int.MAX_VALUE).toInt(),
                )
            }

            SummaryEngine(db, AppGraph.inferenceRouter).maybeSummarize(
                db.conversationDao().getById(conversationId) ?: ctx.conversation,
                activeRoute,
                servedModel,
            )
            return rawFinalForBridge
        } catch (ce: CancellationException) {
            // A cancelled coroutine cannot normally make a suspending Room call. Finish the
            // placeholder in NonCancellable context so Stop never leaves a permanent typing row.
            withContext(NonCancellable) {
                val existing = db.messageDao().getById(assistantMessageId)
                if (existing != null) {
                    db.messageDao().updateStreaming(
                        assistantMessageId,
                        existing.content.ifBlank { "Generation stopped." },
                        false,
                        null,
                    )
                }
            }
            throw ce
        } catch (e: Exception) {
            // Stop closes the HTTP socket, which surfaces as IOException("Canceled") rather than a
            // CancellationException. Treat it as a stop: keep the partial reply, no error banner.
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                withContext(NonCancellable) {
                    val existing = db.messageDao().getById(assistantMessageId)
                    if (existing != null) {
                        db.messageDao().updateStreaming(
                            assistantMessageId,
                            existing.content.ifBlank { "Generation stopped." },
                            false,
                            null,
                        )
                    }
                }
                throw CancellationException("Stopped by user").also { it.initCause(e) }
            }
            val duration = System.currentTimeMillis() - started
            db.messageDao().finalizeAssistant(
                id = assistantMessageId,
                content = "",
                error = e.message ?: "Response failed",
                routeId = null,
                model = null,
                modeId = null,
                durationMs = duration,
            )
            return null
        }
    }

    /**
     * Turns a pending search marker into a real search.
     *
     * The model decides whether the web is actually needed and writes the query, because keyword
     * matching can't tell "how much water should someone my size drink" (general knowledge) from
     * "what's the price of copper" (live data) — and passing a conversational sentence straight to
     * a search engine returns whatever its numbers happen to match.
     */
    private suspend fun resolvePendingSearch(
        conversationId: String,
        assistantMessageId: Long,
        route: com.chirasu.mimiai.data.RouteEntity,
        modelOverride: String?,
    ) {
        val db = AppGraph.db
        val all = db.messageDao().getAllForConversation(conversationId)
        val row = all.lastOrNull { it.id < assistantMessageId && it.role == "search" } ?: return
        val payload = runCatching { JSONObject(row.content) }.getOrNull() ?: return
        if (!payload.optBoolean("pending", false)) return

        val url = AppGraph.preferences.searchUrl.first()
        if (url.isBlank()) {
            db.messageDao().delete(row.id)
            return
        }

        val original = payload.optString("query")
        val forced = payload.optBoolean("forced", false)
        val model = modelOverride?.takeIf { it.isNotBlank() } ?: route.model
        val history = all.filter { it.id < row.id && (it.role == "user" || it.role == "assistant") }
            .takeLast(2)
            .map { AiMessage(it.role, it.content) }

        val plan = SearchPlanner(AppGraph.inferenceRouter).plan(
            route = route,
            model = model,
            message = original,
            recentContext = history,
            forced = forced,
            fallbackQuery = original,
        )

        if (!plan.shouldSearch || plan.query.isBlank()) {
            // Answerable without the web — remove the marker so no card appears.
            db.messageDao().delete(row.id)
            return
        }

        val limit = AppGraph.preferences.searchMaxResults.first()
        val snippetChars = AppGraph.preferences.searchSnippetChars.first()
        val result = runCatching { AppGraph.search.search(url, plan.query, limit, snippetChars) }
            .getOrElse { e ->
                db.messageDao().updateContent(
                    row.id,
                    JSONObject().put("query", plan.query)
                        .put("error", e.message ?: "Search failed").toString(),
                )
                return
            }

        val json = JSONObject()
            .put("query", plan.query)
            // Keep what was asked when the model rewrote it, so the card stays honest.
            .put("asked", original.takeIf { !it.equals(plan.query, true) } ?: JSONObject.NULL)
        result.answer?.let { json.put("answer", it) }
        val arr = JSONArray()
        result.results.forEach {
            arr.put(
                JSONObject().put("title", it.title).put("url", it.url).put("snippet", it.snippet)
            )
        }
        json.put("results", arr)
        db.messageDao().updateContent(row.id, json.toString())
    }

    /**
     * Turns a pending image marker into a description.
     *
     * The character model never receives the image, only this text — which is exactly why the
     * result is written back onto the row rather than kept in memory: the card renders the same
     * string the prompt gets, so a wrong description is visibly the vision model's error and not
     * the character apparently making things up.
     */
    private suspend fun resolvePendingVision(conversationId: String, assistantMessageId: Long) {
        val db = AppGraph.db
        val all = db.messageDao().getAllForConversation(conversationId)
        val row = all.lastOrNull { it.id < assistantMessageId && it.role == "vision" } ?: return
        val payload = runCatching { JSONObject(row.content) }.getOrNull() ?: return
        if (!payload.optBoolean("pending", false)) return

        val imageRefs = ImageRefs.decode(payload.optString("imageRef"))
        val caption = payload.optString("caption").takeIf { it.isNotBlank() }

        suspend fun fail(message: String) {
            val json = JSONObject().put("error", message)
            ImageRefs.encode(imageRefs)?.let { json.put("imageRef", it) }
            caption?.let { json.put("caption", it) }
            db.messageDao().updateContent(row.id, json.toString())
        }

        if (imageRefs.isEmpty()) {
            db.messageDao().delete(row.id)
            return
        }
        if (!AppGraph.preferences.visionEnabled.first()) {
            fail("Image understanding is switched off in Settings.")
            return
        }

        val configuredId = AppGraph.preferences.visionRouteId.first()
        val allRoutes = db.routeDao().getAll()
        val statuses = AppGraph.routeMonitor.statuses.value
        val candidateVision = configuredId?.let { id -> allRoutes.firstOrNull { it.id == id } }?.takeIf { it.canSee }
            ?: allRoutes.firstOrNull { it.isEnabled && it.canSee }
        // If configured vision route is ONBOARD (Gemini Nano) but AICore is unavailable on this phone (e.g. S25 Ultra),
        // automatically fall back to any enabled OLLAMA vision route (CPU Ayatoki - Vision).
        val visionRoute = if (candidateVision?.backendType == "ONBOARD" && statuses[candidateVision.id] != RouteMonitor.Status.ONLINE) {
            allRoutes.firstOrNull { it.isEnabled && it.canSee && it.backendType == "OLLAMA" } ?: candidateVision
        } else {
            candidateVision
        }
        if (visionRoute == null) {
            fail("No vision node is configured. Pick one in Settings.")
            return
        }
        if (!visionRoute.isEnabled) {
            fail("${visionRoute.displayName} is switched off.")
            return
        }
        if (visionRoute.backendType != "OLLAMA" && visionRoute.backendType != "ONBOARD") {
            fail("${visionRoute.displayName} isn't an Ollama or Onboard host; describing images needs one.")
            return
        }

        val isOnboard = visionRoute.backendType == "ONBOARD"
        val model = if (isOnboard) "gemini-nano"
            else AppGraph.preferences.visionModel.first().ifBlank { visionRoute.model }

        updateForeground(
            "Mimi-AI",
            if (imageRefs.size == 1) "Looking at the image…"
            else "Looking at ${imageRefs.size} images…",
            conversationId,
        )

        val described = try {
            if (isOnboard) {
                val files = imageRefs.map { ImageStore.file(this, it) }
                if (files.any { it == null || !it.exists() }) {
                    fail("One of those images is no longer on this device.")
                    return
                }
                val bitmaps = files.map { file ->
                    BitmapFactory.decodeFile(file!!.absolutePath)
                        ?: error("Failed to decode image file ${file.name}")
                }
                try {
                    AppGraph.inferenceRouter.onboardAdapter.describe(bitmaps)
                } finally {
                    bitmaps.forEach { runCatching { it.recycle() } }
                }
            } else {
                val base64 = imageRefs.map { ImageStore.base64(this, it) }
                if (base64.any { it == null }) {
                    fail("One of those images is no longer on this device.")
                    return
                }
                AppGraph.vision.describe(visionRoute, model, base64.filterNotNull())
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            fail(e.message ?: "The vision node didn't answer.")
            return
        }

        val json = JSONObject()
            .put("imageRef", ImageRefs.encode(imageRefs))
            .put("model", model)
            .put("route", visionRoute.displayName)
            .put("descriptions", JSONArray().apply { described.shots.forEach { put(it.text) } })
            // Kept alongside the array so a row written by this build still renders on any
            // reader that only knows about the single-image shape.
            .put("description", described.shots.firstOrNull()?.text.orEmpty())
            .put("ms", described.elapsedMs)
            .put("attempts", described.attempts)
        caption?.let { json.put("caption", it) }
        db.messageDao().updateContent(row.id, json.toString())
    }

    /**
     * Probes every Tailnet node requested in this turn (in parallel) and saves each result to
     * its own fleet row. The cards render *after* Mimi's reply, so the results read as
     * something she went and fetched rather than a widget that appeared first.
     */
    private suspend fun resolvePendingFleet(
        conversationId: String,
        assistantMessageId: Long,
        route: com.chirasu.mimiai.data.RouteEntity,
        modelOverride: String?,
    ): String? {
        val db = AppGraph.db
        val all = db.messageDao().getAllForConversation(conversationId)
        val lastUserId = all.lastOrNull { it.id < assistantMessageId && it.role == "user" }?.id ?: return null
        val pending = all.filter { row ->
            row.role == "fleet" && row.id > lastUserId && row.id < assistantMessageId &&
                runCatching { JSONObject(row.content).optBoolean("pending", false) }.getOrDefault(false)
        }
        if (pending.isEmpty()) return null

        // 1. Constellation SitRep: all-hands parallel sweep across all 27 nodes
        val sitrepRow = pending.firstOrNull {
            runCatching { JSONObject(it.content).optBoolean("sitrep", false) }.getOrDefault(false)
        }
        if (sitrepRow != null) {
            updateForeground("Mimi AI", "Constellation Grid Sweep: Probing 27 nodes…", conversationId)

            val prefs = AppGraph.preferences
            val pass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
            val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
            val port = prefs.fleetSshPort.first()
            val keyed = prefs.fleetKeyedNodes.first()
            val nodeAccounts = prefs.fleetNodeAccounts.first()
            val semaphore = Semaphore(8)

            val sweepResults: List<FleetTelemetry> = kotlinx.coroutines.coroutineScope {
                FleetRegistry.ALL_NODES.map { node ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = 2400)) {
                                FleetTelemetry(
                                    node = node,
                                    isOnline = false,
                                    latencyMs = 0L,
                                    port = port,
                                    error = "Host unreachable on Tailnet (port $port timed out)"
                                )
                            } else {
                                val account = nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                                // Fast read-only probe during SitRep — never run multi-session key deployment here
                                FleetSshClient.probe(
                                    node = node,
                                    username = account,
                                    password = if (node.hostname in keyed) null else pass,
                                    privateKey = key,
                                    port = port,
                                    context = this@ChatGenerationService,
                                    sshTimeoutMs = 4500,
                                )
                            }
                        }
                    }
                }.awaitAll()
            }

            val onlineNodes = sweepResults.filter { it.isOnline }
            if (onlineNodes.isEmpty() && !TailnetGuard.isVpnActive(this)) {
                val json = JSONObject()
                    .put("sitrep", true)
                    .put("pending", false)
                    .put("vpnDisconnected", true)
                    .put("totalNodes", FleetRegistry.ALL_NODES.size)
                    .put("onlineCount", 0)
                    .put("error", "No fleet nodes answered and Tailscale VPN was not detected on this device.")
                db.messageDao().updateContent(sitrepRow.id, json.toString())
                return null
            }
            val offlineNodes = sweepResults.filterNot { it.isOnline }
            val pqcCount = sweepResults.count { it.pqcTier.startsWith("ML-KEM") || it.pqcTier.startsWith("SNTRUP") }
            val avgLatency = if (onlineNodes.isNotEmpty()) onlineNodes.map { it.latencyMs }.average().toLong() else 0L

            val alertsJson = org.json.JSONArray()
            sweepResults.forEach { t ->
                if (!t.isOnline) {
                    alertsJson.put(JSONObject().put("node", t.node.hostname).put("persona", t.node.personaLabel).put("issue", "Host is OFFLINE"))
                } else if (t.hostKeyChanged) {
                    alertsJson.put(JSONObject().put("node", t.node.hostname).put("persona", t.node.personaLabel).put("issue", "SSH host key changed (TOFU mismatch!)"))
                } else if (t.authRequired) {
                    alertsJson.put(JSONObject().put("node", t.node.hostname).put("persona", t.node.personaLabel).put("issue", "SSH key / auth required"))
                } else if (!t.error.isNullOrBlank()) {
                    alertsJson.put(JSONObject().put("node", t.node.hostname).put("persona", t.node.personaLabel).put("issue", t.error))
                } else if (t.diskPct >= 85) {
                    alertsJson.put(JSONObject().put("node", t.node.hostname).put("persona", t.node.personaLabel).put("issue", "Root disk at ${t.diskPct}%"))
                } else if (t.load1 >= 4.0) {
                    alertsJson.put(JSONObject().put("node", t.node.hostname).put("persona", t.node.personaLabel).put("issue", "CPU load high (${t.load1})"))
                } else if (t.memPct >= 90) {
                    alertsJson.put(JSONObject().put("node", t.node.hostname).put("persona", t.node.personaLabel).put("issue", "RAM pressure (${t.memPct}%)"))
                }
            }

            val nodesJson = org.json.JSONArray()
            sweepResults.forEach { t ->
                nodesJson.put(
                    JSONObject()
                        .put("node", t.node.hostname)
                        .put("ip", t.node.ip)
                        .put("persona", t.node.personaLabel)
                        .put("online", t.isOnline)
                        .put("authRequired", t.authRequired)
                        .put("hostKeyChanged", t.hostKeyChanged)
                        .put("latencyMs", t.latencyMs)
                        .put("uptime", t.uptime)
                        .put("load1", t.load1)
                        .put("memPct", t.memPct)
                        .put("diskPct", t.diskPct)
                        .put("osInfo", t.osInfo)
                        .put("kex", t.kex)
                        .put("pqcTier", t.pqcTier)
                        .put("error", t.error.orEmpty())
                )
            }

            val completedJson = JSONObject()
                .put("sitrep", true)
                .put("pending", false)
                .put("vpnDisconnected", false)
                .put("totalNodes", FleetRegistry.ALL_NODES.size)
                .put("onlineCount", onlineNodes.size)
                .put("offlineCount", offlineNodes.size)
                .put("pqcCount", pqcCount)
                .put("avgLatencyMs", avgLatency)
                .put("alerts", alertsJson)
                .put("nodes", nodesJson)
                .put("checkedAt", System.currentTimeMillis())

            db.messageDao().updateContent(sitrepRow.id, completedJson.toString())
            return null
        }

        // 1b. Fleet-wide Hybrid PQC & TOFU Audit across all 27 nodes
        val pqcAuditRow = pending.firstOrNull {
            runCatching { JSONObject(it.content).optBoolean("pqcAudit", false) }.getOrDefault(false)
        }
        if (pqcAuditRow != null) {
            updateForeground("Mimi AI", "Hybrid PQC Fleet Audit: Checking 27 nodes…", conversationId)

            val prefs = AppGraph.preferences
            val pass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
            val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
            val port = prefs.fleetSshPort.first()
            val keyed = prefs.fleetKeyedNodes.first()
            val nodeAccounts = prefs.fleetNodeAccounts.first()
            val wrapMode = prefs.pqcWrapMode.first()
            val bastion = prefs.pqcBastionHost.first()
            val semaphore = Semaphore(8)

            val auditResults = kotlinx.coroutines.coroutineScope {
                FleetRegistry.ALL_NODES.map { node ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val account = nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                            FleetControlPlane.runPqcAudit(
                                context = this@ChatGenerationService,
                                node = node,
                                username = account,
                                password = if (node.hostname in keyed) null else pass,
                                privateKey = key,
                                port = port,
                            )
                        }
                    }
                }.awaitAll()
            }

            if (auditResults.none { it.isOnline } && !TailnetGuard.isVpnActive(this)) {
                val json = JSONObject()
                    .put("pqcAudit", true)
                    .put("pending", false)
                    .put("vpnDisconnected", true)
                    .put("totalNodes", FleetRegistry.ALL_NODES.size)
                    .put("error", "No fleet nodes answered and Tailscale VPN was not detected on this device.")
                db.messageDao().updateContent(pqcAuditRow.id, json.toString())
                return null
            }

            val mlkemCount = auditResults.count { it.pqcTier.startsWith("ML-KEM") }
            val sntrupCount = auditResults.count { it.pqcTier.startsWith("SNTRUP") }
            val classicalCount = auditResults.count { it.isOnline && it.pqcTier == "CLASSICAL" }
            val offlineCount = auditResults.count { !it.isOnline }
            val mismatchCount = auditResults.count { it.hostKeyChanged }
            val nodesArr = org.json.JSONArray()
            auditResults.forEach { r ->
                nodesArr.put(
                    JSONObject()
                        .put("node", r.node.hostname)
                        .put("ip", r.node.ip)
                        .put("persona", r.node.personaLabel)
                        .put("online", r.isOnline)
                        .put("authRequired", r.authRequired)
                        .put("hostKeyChanged", r.hostKeyChanged)
                        .put("kex", r.kex)
                        .put("pqcTier", r.pqcTier)
                        .put("serverVersion", r.serverVersion)
                        .put("pinned", com.chirasu.mimiai.network.FleetHostKeyStore.shared().getPinFor(r.node.ip, port) != null)
                        .put("error", r.error.orEmpty())
                )
            }
            val tunnelsArr = org.json.JSONArray()
            AppGraph.pqcTunnels.routeStatuses.value.values.forEach { st ->
                tunnelsArr.put(
                    JSONObject()
                        .put("target", st.key)
                        .put("kind", st.kind.name)
                        .put("badge", st.shortBadge)
                        .put("via", st.viaHostname)
                        .put("kex", st.kex)
                )
            }
            val auditJson = JSONObject()
                .put("pqcAudit", true)
                .put("pending", false)
                .put("vpnDisconnected", false)
                .put("totalNodes", FleetRegistry.ALL_NODES.size)
                .put("mlkemCount", mlkemCount)
                .put("sntrupCount", sntrupCount)
                .put("classicalCount", classicalCount)
                .put("offlineCount", offlineCount)
                .put("mismatchCount", mismatchCount)
                .put("wrapMode", wrapMode)
                .put("bastionHost", bastion)
                .put("tunnels", tunnelsArr)
                .put("nodes", nodesArr)
                .put("checkedAt", System.currentTimeMillis())

            db.messageDao().updateContent(pqcAuditRow.id, auditJson.toString())
            return null
        }

        // 1c. Fleet-wide Update Sweep (`/updates all`) across all 27 nodes (read-only dry-run)
        val updateSweepRow = pending.firstOrNull {
            runCatching { JSONObject(it.content).optBoolean("updateSweep", false) }.getOrDefault(false)
        }
        if (updateSweepRow != null) {
            updateForeground("Mimi AI", "Fleet Update Sweep: Checking 27 nodes…", conversationId)

            val prefs = AppGraph.preferences
            val pass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
            val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
            val port = prefs.fleetSshPort.first()
            val nodeAccounts = prefs.fleetNodeAccounts.first()
            val semaphore = Semaphore(6)

            val sweepResults = kotlinx.coroutines.coroutineScope {
                FleetRegistry.ALL_NODES.map { node ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val account = nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                            val nodePass = FleetControlPlane.resolveSudoPassword(node.hostname, pass)
                            FleetControlPlane.runNodeUpdate(
                                context = this@ChatGenerationService,
                                node = node,
                                apply = false,
                                username = account,
                                password = nodePass,
                                privateKey = key,
                                port = port,
                            )
                        }
                    }
                }.awaitAll()
            }

            if (sweepResults.none { it.isOnline } && !TailnetGuard.isVpnActive(this)) {
                val json = JSONObject()
                    .put("updateSweep", true)
                    .put("pending", false)
                    .put("vpnDisconnected", true)
                    .put("totalNodes", FleetRegistry.ALL_NODES.size)
                    .put("error", "No fleet nodes answered and Tailscale VPN was not detected on this device.")
                db.messageDao().updateContent(updateSweepRow.id, json.toString())
                return null
            }

            val upToDate = sweepResults.count { r ->
                r.isOnline && r.error == null && !r.sudoRequired &&
                    (r.summary.contains("up to date", true) || r.summary.contains("0 pending", true))
            }
            val needsUpdate = sweepResults.count { r ->
                r.isOnline && r.error == null && !r.sudoRequired &&
                    (r.summary.contains("available", true) || r.summary.contains("pending", true)) &&
                    !r.summary.contains("0 pending", true)
            }
            val sudoNeededCount = sweepResults.count { it.isOnline && it.sudoRequired }
            val offlineCount = sweepResults.count { !it.isOnline }
            val nodesArr = org.json.JSONArray()
            sweepResults.forEach { r ->
                val isCurrent = r.isOnline && r.error == null && !r.sudoRequired &&
                    (r.summary.contains("up to date", true) || r.summary.contains("0 pending", true))
                val hasUpdates = r.isOnline && r.error == null && !r.sudoRequired && !isCurrent &&
                    (r.summary.contains("available", true) || r.summary.contains("pending", true))
                nodesArr.put(
                    JSONObject()
                        .put("node", r.node.hostname)
                        .put("ip", r.node.ip)
                        .put("persona", r.node.personaLabel)
                        .put("online", r.isOnline)
                        .put("osInfo", r.distro)
                        .put("upToDate", isCurrent)
                        .put("hasUpdates", hasUpdates)
                        .put("sudoRequired", r.sudoRequired)
                        .put("authRequired", r.authRequired)
                        .put("summary", r.summary)
                        .put("error", r.error.orEmpty())
                )
            }
            val sweepJson = JSONObject()
                .put("updateSweep", true)
                .put("pending", false)
                .put("vpnDisconnected", false)
                .put("totalNodes", FleetRegistry.ALL_NODES.size)
                .put("upToDateCount", upToDate)
                .put("pendingUpdateCount", needsUpdate)
                .put("sudoNeededCount", sudoNeededCount)
                .put("offlineCount", offlineCount)
                .put("nodes", nodesArr)
                .put("checkedAt", System.currentTimeMillis())

            db.messageDao().updateContent(updateSweepRow.id, sweepJson.toString())
            return null
        }

        // 2. Individual node targets (telemetry probes, custom SSH commands, deep inspections, investigations, resident relays, updates, reboots, PQC audits)
        data class PendingFleetJob(
            val row: com.chirasu.mimiai.data.MessageEntity,
            val node: FleetNode,
            val action: String,
            val command: String,
            val inspectArg: String,
            val residentName: String,
            val residentDesignation: String,
            val directResident: Boolean,
            val force: Boolean,
        )
        val jobs = pending.mapNotNull { row ->
            val payload = runCatching { JSONObject(row.content) }.getOrNull() ?: return@mapNotNull null
            val nodeName = payload.optString("node")
            val ip = payload.optString("ip")
            val persona = payload.optString("persona")
            val action = payload.optString("action", FleetControlIntent.ACTION_PROBE)
            val command = payload.optString("command", "")
            val inspectArg = payload.optString("inspectArg", "")
            val residentName = payload.optString("residentName", "")
            val residentDesignation = payload.optString("residentDesignation", "")
            val directResident = payload.optBoolean("directResident", false)
            val force = payload.optBoolean("force", false)
            val node = FleetRegistry.ALL_NODES.firstOrNull { it.hostname == nodeName || it.ip == ip }
                ?: FleetNode(nodeName, ip, "Linux", listOf(persona), persona.substringBefore(',').trim().lowercase())
            PendingFleetJob(row, node, action, command, inspectArg, residentName, residentDesignation, directResident, force)
        }

        val firstAction = jobs.firstOrNull()?.action.orEmpty()
        val firstInspect = com.chirasu.mimiai.network.InspectCategory.fromAction(firstAction)
        val statusTitle = when {
            firstAction == FleetControlIntent.ACTION_RESIDENT_RELAY -> {
                val rName = jobs[0].residentName.ifBlank { jobs[0].node.primaryResident }
                if (jobs.size == 1) "Comms Relay → $rName (${jobs[0].node.hostname})…"
                else "Comms Relay → ${jobs.size} CHIRASU operatives…"
            }
            firstAction == FleetControlIntent.ACTION_INVESTIGATE -> {
                val hint = jobs[0].inspectArg.takeIf { it.isNotBlank() }?.let { "`$it` on " }.orEmpty()
                "Investigating $hint${jobs[0].node.hostname}…"
            }
            firstInspect != null -> "Inspecting ${firstInspect.chipLabel} on ${jobs[0].node.hostname}…"
            firstAction == FleetControlIntent.ACTION_EXEC -> "Executing `${jobs[0].command.take(28)}` on ${jobs[0].node.hostname}…"
            firstAction == FleetControlIntent.ACTION_REBOOT -> "Preparing reboot for ${jobs[0].node.hostname}…"
            firstAction == FleetControlIntent.ACTION_SHUTDOWN -> "Preparing shutdown for ${jobs[0].node.hostname}…"
            firstAction == FleetControlIntent.ACTION_UPDATE_CHECK -> "Checking updates on ${jobs[0].node.hostname}…"
            firstAction == FleetControlIntent.ACTION_UPDATE_APPLY -> "Preparing updates for ${jobs[0].node.hostname}…"
            firstAction == FleetControlIntent.ACTION_INSTALL_PKG -> "Installing `${jobs[0].command}` on ${jobs[0].node.hostname}…"
            firstAction == FleetControlIntent.ACTION_PQC_AUDIT -> "Auditing Hybrid PQC on ${jobs[0].node.hostname}…"
            else -> if (jobs.size == 1) "Checking ${jobs[0].node.hostname} (${jobs[0].node.residentPersonas.firstOrNull() ?: "Fleet"})…"
                    else "Checking ${jobs.size} Constellation nodes…"
        }
        updateForeground("Mimi AI", statusTitle, conversationId)

        // Execute SSH probes / control-plane actions directly over Tailnet (never pre-abort on Android
        // VPN detection alone, because Samsung One UI / Android 15 or LAN subnet routers can mask tun0).
        val prefs = AppGraph.preferences
        val pass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().takeIf { it.isNotBlank() }
        val port = prefs.fleetSshPort.first()
        val keyed = prefs.fleetKeyedNodes.first()
        val confirmDestructive = prefs.fleetConfirmDestructive.first()

        val activeModel = modelOverride?.takeIf { it.isNotBlank() } ?: route.model
        val directReports = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, String>>()
        // Serialize LLM calls across parallel SSH jobs so Local GGUF JNI & parallel=1 servers never contend
        val llmMutex = kotlinx.coroutines.sync.Mutex()

        // Lightweight read-only LLM planner used ONLY when Step 1 of an open-ended investigation is ambiguous
        suspend fun planFollowUpCommand(nodeHost: String, userQ: String, step1Out: String): String? {
            if (route.backendType == "ONBOARD") return null
            val plannerReq = GenerationRequest(
                route = route,
                model = activeModel,
                systemPrompt = "You are a strict read-only Linux diagnostics planner. Given Step 1 SSH output from $nodeHost, reply with either DONE or ONE single read-only shell command (no pipes, no redirects, no &&, no mutations; allowed: systemctl status, journalctl, docker logs/inspect/ps, ss, ps, dmesg, sensors, nvidia-smi, curl -skI, df, free) to narrow down the root cause. Output ONLY the command or DONE.",
                messages = listOf(AiMessage("user", "Question: $userQ\n\nStep 1 output:\n${step1Out.take(1800)}")),
                temperature = 0.1,
                topP = 0.9,
                maxTokens = 64,
                effort = false,
                contextWindow = route.contextWindow ?: 4096,
            )
            return llmMutex.withLock {
                runCatching {
                    AppGraph.inferenceRouter.adapter(route).stream(plannerReq) {}.text
                        .lines().firstOrNull { it.isNotBlank() }?.trim()
                }.getOrNull()
            }
        }

        // Generates a compact, strictly evidence-grounded resident operative report using the shared LLM route
        suspend fun generateResidentReport(
            profile: com.chirasu.mimiai.data.ResidentProfile,
            inv: com.chirasu.mimiai.network.InvestigationResult,
            question: String,
            relayFromMimi: Boolean,
        ): String {
            if (!inv.isOnline || inv.authRequired || inv.hostKeyChanged || inv.error != null) return ""
            val sysPrompt = com.chirasu.mimiai.data.ResidentRegistry.buildResidentSystemPrompt(
                profile = profile,
                node = inv.node,
                osName = inv.osName,
                evidenceTrace = inv.formattedTrace(),
                relayFromMimi = relayFromMimi,
                sudoRequired = inv.sudoRequired,
                serviceHint = inv.serviceHint,
                serviceNotInstalled = inv.serviceNotInstalled,
            )
            val req = GenerationRequest(
                route = route,
                model = activeModel,
                systemPrompt = sysPrompt,
                messages = listOf(AiMessage("user", question.ifBlank { "Report on ${inv.node.hostname}'s status." })),
                temperature = 0.65,
                topP = 0.9,
                maxTokens = 260,
                effort = false,
                contextWindow = route.contextWindow ?: 4096,
            )
            return llmMutex.withLock {
                runCatching {
                    AppGraph.inferenceRouter.adapter(route).stream(req) {}.text.trim()
                }.getOrDefault("")
            }
        }

        kotlinx.coroutines.coroutineScope {
            jobs.map { job ->
                async(Dispatchers.IO) {
                    val node = job.node
                    val account = prefs.fleetAccountFor(node).first().ifBlank { node.defaultUser }
                    val nodePass = FleetControlPlane.resolveSudoPassword(node.hostname, pass)

                    // Safety confirmation gate for chat-triggered reboots, shutdowns, and OS upgrades (unless forced).
                    val needsConfirm = !job.force && (
                        job.action == FleetControlIntent.ACTION_SHUTDOWN ||
                            (confirmDestructive && (job.action == FleetControlIntent.ACTION_REBOOT || job.action == FleetControlIntent.ACTION_UPDATE_APPLY))
                        )
                    if (needsConfirm) {
                        val confirmLabel = when (job.action) {
                            FleetControlIntent.ACTION_REBOOT ->
                                "Awaiting confirmation to reboot ${node.hostname}" + if (node.isExitNode) " (EXIT NODE)" else ""
                            FleetControlIntent.ACTION_SHUTDOWN ->
                                "Awaiting confirmation to SHUT DOWN ${node.hostname}" + if (node.isExitNode) " (EXIT NODE)" else ""
                            else ->
                                "Awaiting confirmation to apply system updates on ${node.hostname}"
                        }
                        val cmdPreview = when (job.action) {
                            FleetControlIntent.ACTION_REBOOT -> "control-plane: reboot --graceful"
                            FleetControlIntent.ACTION_SHUTDOWN -> "control-plane: shutdown --graceful"
                            else -> "control-plane: update --apply"
                        }
                        val pendingConfirm = com.chirasu.mimiai.network.FleetCommandResult(
                            node = node,
                            action = job.action,
                            command = cmdPreview,
                            isOnline = true,
                            port = port,
                            sshUser = account,
                            awaitingConfirm = true,
                            summary = confirmLabel,
                        )
                        db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(pendingConfirm).toString())
                        return@async
                    }

                    // Saved password but no key on this node yet? Try deploying once per session
                    // so an unreachable or non-default-password host isn't re-hammered on every message.
                    if (nodePass != null && node.hostname !in keyed && attemptedAutoKeyDeploy.add(node.hostname)) {
                        runCatching {
                            FleetKeyManager.deployPublicKey(this@ChatGenerationService, node, nodePass, port, username = account)
                                .onSuccess { prefs.setFleetNodeKeyed(node.hostname, true) }
                        }
                    }

                    val inspectCategory = com.chirasu.mimiai.network.InspectCategory.fromAction(job.action)
                    when {
                        job.action == FleetControlIntent.ACTION_INVESTIGATE -> {
                            val inv = com.chirasu.mimiai.network.FleetTroubleshooter.investigate(
                                context = this@ChatGenerationService,
                                node = node,
                                userQuestion = job.command,
                                serviceHint = job.inspectArg,
                                username = account,
                                password = nodePass,
                                privateKey = key,
                                port = port,
                                onStepProgress = { step, label ->
                                    updateForeground("Mimi AI", "Step $step (${node.hostname}): $label…", conversationId)
                                },
                                llmPlanner = { step1Out -> planFollowUpCommand(node.hostname, job.command, step1Out) },
                            )
                            val res = FleetControlPlane.investigationToCommandResult(
                                inv = inv,
                                action = FleetControlIntent.ACTION_INVESTIGATE,
                                commandLabel = job.command,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                        }
                        job.action == FleetControlIntent.ACTION_RESIDENT_RELAY -> {
                            val profile = job.residentName.takeIf { it.isNotBlank() }
                                ?.let { com.chirasu.mimiai.data.ResidentRegistry.byNameOrAlias(it) }
                                ?: com.chirasu.mimiai.data.ResidentRegistry.resolveForQuery(job.command, node)
                            val inv = com.chirasu.mimiai.network.FleetTroubleshooter.investigate(
                                context = this@ChatGenerationService,
                                node = node,
                                userQuestion = job.command,
                                serviceHint = job.inspectArg,
                                username = account,
                                password = nodePass,
                                privateKey = key,
                                port = port,
                                onStepProgress = { step, label ->
                                    updateForeground(profile.name, "Step $step (${node.hostname}): $label…", conversationId)
                                },
                                llmPlanner = { step1Out -> planFollowUpCommand(node.hostname, job.command, step1Out) },
                            )
                            if (inv.isOnline && inv.error == null && !inv.authRequired && !inv.hostKeyChanged) {
                                updateForeground(profile.name, "${profile.name} compiling report from ${node.hostname}…", conversationId)
                            }
                            val report = generateResidentReport(
                                profile = profile,
                                inv = inv,
                                question = job.command,
                                relayFromMimi = !job.directResident,
                            )
                            val res = FleetControlPlane.investigationToCommandResult(
                                inv = inv,
                                action = FleetControlIntent.ACTION_RESIDENT_RELAY,
                                commandLabel = job.command,
                                residentName = profile.name,
                                residentDesignation = profile.designation,
                                residentReport = report,
                                directResident = job.directResident,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                            if (job.directResident && report.isNotBlank()) {
                                directReports.add(job.row.id to "**[${profile.designation} · ${profile.name} @ ${node.hostname}]**\n\n$report")
                            }
                        }
                        inspectCategory != null -> {
                            val res = FleetControlPlane.runInspect(
                                context = this@ChatGenerationService,
                                node = node,
                                category = inspectCategory,
                                targetArg = job.inspectArg,
                                username = account,
                                password = nodePass,
                                privateKey = key,
                                port = port,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                        }
                        job.action == FleetControlIntent.ACTION_EXEC -> {
                            val res = FleetControlPlane.executeCommand(
                                context = this@ChatGenerationService,
                                node = node,
                                command = job.command,
                                username = account,
                                password = nodePass, // Always pass so `sudo -S` can elevate even on keyed hosts
                                privateKey = key,
                                port = port,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                        }
                        job.action == FleetControlIntent.ACTION_INSTALL_PKG -> {
                            val res = FleetControlPlane.runNodeInstall(
                                context = this@ChatGenerationService,
                                node = node,
                                packages = job.command,
                                username = account,
                                password = nodePass,
                                privateKey = key,
                                port = port,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                        }
                        job.action == FleetControlIntent.ACTION_UPDATE_CHECK ||
                            job.action == FleetControlIntent.ACTION_UPDATE_APPLY -> {
                            val apply = job.action == FleetControlIntent.ACTION_UPDATE_APPLY
                            val res = FleetControlPlane.runNodeUpdate(
                                context = this@ChatGenerationService,
                                node = node,
                                apply = apply,
                                username = account,
                                password = nodePass,
                                privateKey = key,
                                port = port,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                        }
                        job.action == FleetControlIntent.ACTION_PQC_AUDIT -> {
                            val res = FleetControlPlane.runPqcAudit(
                                context = this@ChatGenerationService,
                                node = node,
                                username = account,
                                password = if (node.hostname in keyed) null else nodePass,
                                privateKey = key,
                                port = port,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                        }
                        job.action == FleetControlIntent.ACTION_SHUTDOWN -> {
                            val res = FleetControlPlane.triggerShutdown(
                                context = this@ChatGenerationService,
                                node = node,
                                username = account,
                                password = nodePass,
                                privateKey = key,
                                port = port,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                        }
                        job.action == FleetControlIntent.ACTION_REBOOT -> {
                            val res = FleetControlPlane.triggerReboot(
                                context = this@ChatGenerationService,
                                node = node,
                                username = account,
                                password = nodePass,
                                privateKey = key,
                                port = port,
                            )
                            db.messageDao().updateContent(job.row.id, FleetControlPlane.toJson(res).toString())
                            if (res.rebootState == "DISPATCHED") {
                                FleetControlPlane.launchRebootRecoveryWatcher(
                                    context = this@ChatGenerationService,
                                    messageRowId = job.row.id,
                                    initial = res,
                                    username = account,
                                    password = nodePass,
                                    privateKey = key,
                                    port = port,
                                )
                            }
                        }
                        else -> {
                            val telemetry = FleetSshClient.probe(
                                node = node,
                                username = account,
                                password = if (node.hostname in keyed) null else pass,
                                privateKey = key,
                                port = port,
                                context = this@ChatGenerationService
                            )

                            val vpnLikelyOff = !telemetry.isOnline && !TailnetGuard.isVpnActive(this@ChatGenerationService)
                            val json = JSONObject()
                                .put("node", node.hostname)
                                .put("ip", node.ip)
                                .put("persona", node.personaLabel)
                                .put("isExitNode", node.isExitNode)
                                .put("action", FleetControlIntent.ACTION_PROBE)
                                .put("pending", false)
                                .put("vpnDisconnected", vpnLikelyOff)
                                .put("online", telemetry.isOnline)
                                .put("authRequired", telemetry.authRequired)
                                .put("hostKeyChanged", telemetry.hostKeyChanged)
                                .put("latencyMs", telemetry.latencyMs)
                                .put("uptime", telemetry.uptime)
                                .put("loadAvg", telemetry.loadAvg)
                                .put("load1", telemetry.load1)
                                .put("memUsedMb", telemetry.memUsedMb)
                                .put("memTotalMb", telemetry.memTotalMb)
                                .put("memPct", telemetry.memPct)
                                .put("diskUsed", telemetry.diskUsed)
                                .put("diskTotal", telemetry.diskTotal)
                                .put("diskPct", telemetry.diskPct)
                                .put("osInfo", telemetry.osInfo)
                                .put("kex", telemetry.kex)
                                .put("pqcTier", telemetry.pqcTier)
                                .put("serverVersion", telemetry.serverVersion)
                                .put("port", telemetry.port)
                                .put("sshUser", telemetry.sshUser.ifBlank { account })
                                .put("checkedAt", System.currentTimeMillis())
                            telemetry.error?.let { json.put("error", it) }
                            telemetry.rawOutput.takeIf { it.isNotBlank() }?.let { json.put("rawOutput", it) }
                            db.messageDao().updateContent(job.row.id, json.toString())
                        }
                    }
                }
            }.awaitAll()
        }

        // Direct Resident Dispatch ("Himari, check Keycloak"): return Himari's verified report
        // directly as the assistant message (single LLM call) instead of wrapping it in Mimi.
        if (jobs.isNotEmpty() && jobs.all { it.directResident } && directReports.isNotEmpty()) {
            return directReports.sortedBy { it.first }.joinToString("\n\n---\n\n") { it.second }
        }
        return null
    }

    /**
     * Mimi exclusive command handler for dynamic Headscale / Tailnet mesh sync.
     * Triggered by `/sync-tailnet`, `/tailnet-sync`, or `sync tailnet`.
     */
    private suspend fun handleTailnetSyncCommand(
        conversationId: String,
        assistantMessageId: Long,
        userText: String,
    ): Boolean {
        val trimmed = userText.trim().lowercase()
        val isSyncCmd = trimmed == "/sync-tailnet" ||
            trimmed == "/tailnet-sync" ||
            trimmed == "sync tailnet" ||
            trimmed == "sync headscale" ||
            trimmed.startsWith("/sync-tailnet ")
        if (!isSyncCmd) return false

        val anchorArg = userText.trim().substringAfter(' ', "").trim().takeIf { it.isNotBlank() && !it.startsWith("/") }
        val db = AppGraph.db
        db.messageDao().updateContent(assistantMessageId, "Syncing Headscale / Tailnet mesh over Hybrid-PQC SSH…")
        updateForeground("Mimi AI", "Syncing Tailnet roster…", conversationId)

        val result = com.chirasu.mimiai.network.TailnetAutoSync.syncViaSsh(
            context = this,
            preferredAnchorHost = anchorArg,
        )
        val report = buildString {
            if (result.ok) {
                append("**Tailnet Mesh Sync Complete**\n\n")
                append("- **Anchor**: `${result.anchorHost}` (`${result.sourceFormat}`)\n")
                append("- **Peers discovered**: ${result.peersDiscovered}\n")
                val m = result.merge
                if (m != null) {
                    append("- **Fleet total**: ${m.totalNodes} Linux nodes\n")
                    if (m.updatedIpByHost.isNotEmpty()) {
                        append("- **Updated IPs**:\n")
                        m.updatedIpByHost.forEach { (host, pair) ->
                            append("  - `$host`: `${pair.first}` → `${pair.second}`\n")
                        }
                    }
                    if (m.addedHosts.isNotEmpty()) {
                        append("- **New Linux nodes**: ${m.addedHosts.joinToString(", ") { "`$it`" }}\n")
                    }
                    if (result.routesUpdated > 0) {
                        append("- **AI routes updated**: ${result.routesUpdated}\n")
                    }
                    if (m.updatedIpByHost.isEmpty() && m.addedHosts.isEmpty() && result.routesUpdated == 0) {
                        append("\nAll known fleet IPs and routes are already up to date.")
                    }
                }
            } else {
                append("**Tailnet Mesh Sync Failed**\n\n")
                append(result.error ?: "Unknown error")
            }
        }
        db.messageDao().updateStreaming(assistantMessageId, report, false, null)
        return true
    }

    /**
     * Mimi exclusive command handler for automated passwordless SSH key deployment across the fleet.
     * Triggered by commands like `/deploy-keys <password>`, `deploy ssh keys <password>`, or `/pwless`.
     */
    private suspend fun handleDeployKeyCommand(
        conversationId: String,
        assistantMessageId: Long,
        userMessageId: Long,
        userText: String
    ): Boolean {
        // The stored text is already redacted; the real password (if any) is only in memory.
        val parsed = com.chirasu.mimiai.data.FleetDeployCommand.parse(userText) ?: return false
        val force = parsed.force
        val extractedPass = com.chirasu.mimiai.data.FleetDeployCommand.take(userMessageId).orEmpty()

        updateForeground("Mimi AI", "Deploying passwordless keys across fleet…", conversationId)

        val prefs = AppGraph.preferences
        val effectivePassword = extractedPass.ifBlank { prefs.fleetSshPassword.first() }
        if (effectivePassword.isBlank()) {
            val promptMsg = """
                (◕‿◕)✨ Senpai, to deploy passwordless SSH keys to the Constellation fleet, I need your universal SSH password!
                
                You can run:
                `deploy ssh keys <your-password>` or `/deploy-keys <your-password>`
                
                Or enter it once in **Settings > Constellation** under Fleet Credentials and tap **Apply to All Devices**.
            """.trimIndent()
            AppGraph.db.messageDao().updateStreaming(assistantMessageId, promptMsg, false, null)
            return true
        }

        if (extractedPass.isNotBlank()) {
            prefs.setFleetSshPassword(extractedPass)
        }

        val targets = FleetRegistry.ALL_NODES
        val port = prefs.fleetSshPort.first()
        // Already-keyed nodes are skipped unless the command says "force".
        val skip = if (force) emptySet() else prefs.fleetKeyedNodes.first()
        val nodeAccounts = prefs.fleetNodeAccounts.first()

        val results = FleetKeyManager.deployToFleet(
            context = this,
            nodes = targets,
            password = effectivePassword,
            port = port,
            alreadyKeyed = skip,
            nodeAccounts = nodeAccounts,
        )

        var successCount = 0
        var skippedCount = 0
        var failCount = 0
        val sb = StringBuilder()
        sb.append("✦ **Constellation Fleet // Passwordless SSH**\n\n")
        sb.append("| Node | Residents | Account | Status |\n")
        sb.append("|:---|:---|:---|:---|\n")

        targets.forEach { node ->
            val res = results[node.hostname]
            val acct = nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
            if (res?.getOrNull() == FleetKeyManager.SKIPPED) {
                skippedCount++
                sb.append("| ${node.hostname} | ${node.personaLabel} | `$acct` | 🔑 Already keyed (skipped) |\n")
            } else if (res?.isSuccess == true) {
                successCount++
                AppGraph.preferences.setFleetNodeKeyed(node.hostname, true)
                sb.append("| **${node.hostname}** | ${node.personaLabel} | `$acct` | ✓ Key active |\n")
            } else {
                failCount++
                val err = res?.exceptionOrNull()?.message ?: "No result"
                sb.append("| ${node.hostname} | ${node.personaLabel} | `$acct` | ✕ $err |\n")
            }
        }

        sb.append("\n**Result**: ${successCount + skippedCount} / ${targets.size} nodes passwordless ($successCount new, $skippedCount already keyed)")
        if (failCount > 0) sb.append(", $failCount failed — reasons above")
        sb.append(".")
        if (skippedCount > 0) sb.append(" Add `force` to the command to re-check keyed nodes too.")
        sb.append("\n\n(๑>ᴗ<๑)✨ Just ask me *\"How is Shiori?\"* or *\"Check Astrae\"* and I'll connect straight in, Senpai!")

        AppGraph.db.messageDao().updateStreaming(assistantMessageId, sb.toString(), false, null)
        return true
    }

    /**
     * If the preferred route is known-offline and failover is on, pick the best online
     * alternative: same backend type first (so the model family and prompt style match), then
     * any online route.
     */
    private suspend fun resolveRoute(
        preferred: com.chirasu.mimiai.data.RouteEntity,
        forceAlternate: Boolean = false,
    ): com.chirasu.mimiai.data.RouteEntity {
        if (!AppGraph.preferences.autoFailover.first()) return preferred
        val statuses = AppGraph.routeMonitor.statuses.value
        if (!forceAlternate && statuses[preferred.id] != RouteMonitor.Status.OFFLINE) {
            return preferred
        }
        // If Tailnet is connected and the cached OFFLINE reading is stale, re-check preferred live
        // before silently failing over so reconnecting Tailscale immediately uses the 1080 Ti again.
        if (!forceAlternate &&
            TailnetGuard.isTailnetHost(preferred.host) &&
            TailnetGuard.status.value.isConnectedOrReachable &&
            AppGraph.routeMonitor.isStale(preferred.id, maxAgeMs = 15_000L)
        ) {
            val live = runCatching { AppGraph.routeMonitor.checkOne(preferred.id) }.getOrNull()
            if (live?.reachable == true) return preferred
        }

        // Pillar 3: On-Demand GPU Auto-Wake via Tailnet WoL jump relay before giving up & failing over
        if (!forceAlternate && TailnetGuard.isTailnetHost(preferred.host)) {
            val woke = runCatching {
                com.chirasu.mimiai.network.FleetPowerAndHardwareBus.tryWakeSleepingGpuRoute(this, preferred)
            }.getOrDefault(false)
            if (woke) return preferred
        }

        val candidates = AppGraph.db.routeDao().getAll()
            // canText keeps describe-only nodes out of it; also exclude meta-routers when failing over.
            .filter {
                it.isEnabled &&
                    it.id != preferred.id &&
                    it.canText &&
                    it.backendType != "AUTO" &&
                    it.backendType != "SMART_AUTO"
            }
            .filter { route -> statuses[route.id] == RouteMonitor.Status.ONLINE }
        return candidates.firstOrNull { it.backendType == preferred.backendType }
            ?: candidates.firstOrNull { it.backendType == "LOCAL_GGUF" }
            ?: candidates.firstOrNull()
            ?: preferred
    }

    private fun activeNotification(characterName: String, body: String, conversationId: String) =
        NotificationCompat.Builder(this, MimiAiApp.CHANNEL_GENERATION)
            .setSmallIcon(R.drawable.ic_stat_mimi)
            .setContentTitle(
                if (characterName.startsWith("Mimi AI") || characterName == "Mimi-AI") {
                    "${com.chirasu.mimiai.util.DevicePlatform.notificationEditionTitle} (◕‿◕)✨"
                } else {
                    "${com.chirasu.mimiai.util.DevicePlatform.notificationEditionTitle} (◕‿◕)✨ • $characterName"
                }
            )
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openConversationIntent(conversationId))
            .build()

    private fun updateForeground(characterName: String, body: String, conversationId: String) {
        getSystemService(NotificationManager::class.java).notify(
            FOREGROUND_ID,
            activeNotification(characterName, body, conversationId),
        )
    }

    private fun notifyCompleted(characterName: String, body: String, conversationId: String, notificationId: Int) {
        val notification = NotificationCompat.Builder(this, MimiAiApp.CHANNEL_REPLIES)
            .setSmallIcon(R.drawable.ic_stat_mimi)
            .setContentTitle("$characterName replied")
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(openConversationIntent(conversationId))
            .build()
        getSystemService(NotificationManager::class.java).notify(notificationId, notification)
    }

    private fun openConversationIntent(conversationId: String): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_CONVERSATION, conversationId)
        }
        return PendingIntent.getActivity(
            this,
            conversationId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
