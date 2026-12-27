package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.AppDatabase
import com.chirasu.mimiai.data.CharacterEntity
import com.chirasu.mimiai.data.CharacterModeEntity
import com.chirasu.mimiai.data.ConversationEntity
import com.chirasu.mimiai.data.RouteEntity
import org.json.JSONObject

/**
 * Builds a complete, budget-checked generation plan.
 *
 * This is the single place where a request is assembled: identity, memories, summary, search
 * results, history, sampling parameters and the output allowance. Mimi, Yui and any custom
 * character go through exactly this path — the only differences come from their own rows in the
 * database. Backends differ only by the context window they report.
 *
 * Optional context is added in priority order and dropped when the window can't hold it, so a
 * 4096-token box and a 32k box behave the same way, just with different amounts surviving.
 */
class PromptBuilder(private val db: AppDatabase) {

    data class BudgetReport(
        val window: Int,
        val windowKnown: Boolean,
        val identityTokens: Int,
        val promptTokens: Int,
        val outputTokens: Int,
        val historyTurns: Int,
        val droppedTurns: Int,
        val memoriesUsed: Int,
        val memoriesAvailable: Int,
        val summaryIncluded: Boolean,
        val searchIncluded: Boolean,
        val strained: Boolean,
        val chatLogsUsed: Int = 0,
    )


    data class PromptPlan(
        val character: CharacterEntity,
        val mode: CharacterModeEntity?,
        val conversation: ConversationEntity,
        val model: String,
        val systemPrompt: String,
        val messages: List<AiMessage>,
        val temperature: Double,
        val topP: Double,
        val maxTokens: Int,
        val effort: Boolean,
        val budget: BudgetReport,
    )

    suspend fun build(
        conversationId: String,
        assistantMessageId: Long,
        route: RouteEntity,
        windowTokens: Int?,
        thinkingSupported: Boolean?,
        speakerOverride: CharacterEntity? = null,
    ): PromptPlan {
        val conversation = db.conversationDao().getById(conversationId) ?: error("Conversation not found")
        val character = speakerOverride
            ?: db.characterDao().getById(conversation.characterId)
            ?: error("Character not found")
        val mode = if (speakerOverride == null || speakerOverride.id == conversation.characterId) {
            conversation.currentModeId?.let { db.characterDao().getMode(it) }
        } else {
            null
        }

        // ---- Parameters: conversation overrides mode overrides character. Same for everyone. ----
        val model = character.modelOverride?.takeIf { it.isNotBlank() } ?: route.model
        val temperature = mode?.temperatureOverride ?: character.temperature
        val topP = mode?.topPOverride ?: character.topP
        val configuredOutput = mode?.maxTokensOverride ?: character.maxTokens
        val requestedEffort = conversation.effortOverride
            ?: mode?.effortOverride
            ?: character.defaultEffort
        // A model whose template can't think never gets asked to.
        val effort = requestedEffort && thinkingSupported != false

        // ---- Identity: mandatory, never trimmed. ----
        val identity = buildString {
            append(character.corePrompt.trim())
            if (mode != null && mode.promptOverlay.isNotBlank()) {
                append("\n\nCURRENT MODE\n\n").append(mode.promptOverlay.trim())
            }
            if (character.behaviorModifier.isNotBlank()) {
                append("\n\nCURRENT USER-TUNED BEHAVIOR\n\n").append(character.behaviorModifier.trim())
            }
        }

        val effectiveWindow = route.contextWindow ?: windowTokens
        val alloc = TokenBudget.allocate(
            windowTokens = effectiveWindow,
            identityTokens = TokenBudget.estimate(identity),
            configuredOutput = configuredOutput,
            effort = effort,
        )


        // ---- Optional context, highest value first. ----
        var remaining = alloc.contextTokens
        val optional = StringBuilder()

        val everything = db.messageDao().getAllForConversation(conversationId)

        // 1. Search results — the most time-sensitive thing present.
        val searchRow = everything.lastOrNull { it.id < assistantMessageId && it.role == "search" }
        val turnsSince = searchRow?.let { row ->
            everything.count { it.id > row.id && it.id < assistantMessageId && it.role == "user" }
        } ?: -1
        var searchIncluded = false
        if (searchRow != null && turnsSince in 0..SEARCH_CARRY_TURNS) {
            val allowance = remaining - alloc.historyFloor
            val block = fitSearch(searchRow.content, fresh = turnsSince == 0, allowance = allowance)
            if (block != null) {
                optional.append("\n\n").append(block)
                remaining -= TokenBudget.estimate(block)
                searchIncluded = true
            }
        }

        // 1b. Attached image — she has to react to what's in front of her before anything else
        // she might recall, so it sits just under search in priority.
        val visionRow = everything.lastOrNull { it.id < assistantMessageId && it.role == "vision" }
        val visionTurns = visionRow?.let { row ->
            everything.count { it.id > row.id && it.id < assistantMessageId && it.role == "user" }
        } ?: -1
        if (visionRow != null && visionTurns in 0..VISION_CARRY_TURNS) {
            val block = formatVision(visionRow.content, fresh = visionTurns == 0)
            if (block != null) {
                val cost = TokenBudget.estimate(block)
                if (cost <= remaining - alloc.historyFloor) {
                    optional.append("\n\n").append(block)
                    remaining -= cost
                }
            }
        }

        // 1c. Fleet probe telemetry — every node checked in the same turn, as one compact block.
        val lastFleet = everything.lastOrNull { it.id < assistantMessageId && it.role == "fleet" }
        val fleetTurns = lastFleet?.let { row ->
            everything.count { it.id > row.id && it.id < assistantMessageId && it.role == "user" }
        } ?: -1
        if (lastFleet != null && fleetTurns in 0..FLEET_CARRY_TURNS) {
            // All fleet rows that belong to the same user message as the newest one.
            val turnStart = everything.lastOrNull { it.id < lastFleet.id && it.role == "user" }?.id ?: Long.MIN_VALUE
            val group = everything.filter { it.role == "fleet" && it.id > turnStart && it.id <= lastFleet.id }
            val isFreshFleet = fleetTurns == 0
            // Fresh telemetry requested on this turn takes priority over historyFloor on tight 4K windows.
            val fleetAllowance = if (isFreshFleet) {
                maxOf(remaining - alloc.historyFloor, (remaining * 75) / 100)
            } else {
                remaining - alloc.historyFloor
            }
            val block = fitFleetGroup(group.map { it.content }, fresh = isFreshFleet, allowance = fleetAllowance)
            if (block != null) {
                val cost = TokenBudget.estimate(block)
                optional.append("\n\n").append(block)
                remaining = (remaining - cost).coerceAtLeast(128)
            }
        }

        // 1d. Closed-Loop SRE remediation outcome — lets Mimi & Tessa see post-biometric execution & verification results.
        val lastSre = everything.lastOrNull { it.id < assistantMessageId && it.role == "sre_plan" }
        val sreTurns = lastSre?.let { row ->
            everything.count { it.id > row.id && it.id < assistantMessageId && it.role == "user" }
        } ?: -1
        if (lastSre != null && sreTurns in 0..2) {
            runCatching { JSONObject(lastSre.content) }.getOrNull()?.let { obj ->
                val st = obj.optString("status")
                val host = obj.optString("hostname")
                val title = obj.optString("title")
                val ver = obj.optString("verificationOutput")
                val out = obj.optString("outputLog").take(300)
                val block = "[CLOSED-LOOP SRE PLAN OUTCOME]\nHost: $host • Plan: $title • Status: $st\nOutput: $out\nVerification: $ver"
                val cost = TokenBudget.estimate(block)
                if (cost <= remaining - alloc.historyFloor) {
                    optional.append("\n\n").append(block)
                    remaining -= cost
                }
            }
        }

        // 2. Memories — ranked for this turn, then trimmed by count rather than dropped wholesale.
        // Ranking first is what makes the trimming safe: the tail we shed is now the least relevant
        // material rather than simply the oldest.
        val memoryPool = db.memoryDao().activeForCharacter(character.id, MEMORY_CANDIDATES)
        val queryTurns = everything
            .filter { it.id < assistantMessageId && it.role == "user" }
            .takeLast(MemoryRanker.QUERY_TURNS)
            .asReversed()
            .map { it.content }
        val allMemories = MemoryRanker.select(memoryPool, queryTurns, MEMORY_LIMIT)
        var memoriesUsed = 0
        if (allMemories.isNotEmpty()) {
            val allowance = remaining - alloc.historyFloor
            for (count in intArrayOf(allMemories.size, 12, 8, 5, 3, 1)) {
                if (count > allMemories.size) continue
                val block = memoryBlock(allMemories.take(count))
                val cost = TokenBudget.estimate(block)
                if (cost <= allowance) {
                    optional.append("\n\n").append(block)
                    remaining -= cost
                    memoriesUsed = count
                    break
                }
            }
        }

        // 3. Rolling summary — continuity, but the least urgent.
        var summaryIncluded = false
        if (conversation.summary.isNotBlank()) {
            val allowance = remaining - alloc.historyFloor
            val block = summaryBlock(conversation.summary.trim())
            val cost = TokenBudget.estimate(block)
            if (cost <= allowance) {
                optional.append("\n\n").append(block)
                remaining -= cost
                summaryIncluded = true
            }
        }

        // 3b. Optional Bridge awareness on Personal 1:1 tabs (opt-in only; private chats stay isolated by default).
        if (!conversation.isBridgeRoom && conversation.bridgeAware) {
            val bridgeRoom = db.conversationDao().getBridgeRoom()
            if (bridgeRoom != null) {
                val bridgeMsgs = db.messageDao().getAllForConversation(bridgeRoom.id)
                val charsById = db.characterDao().getAll().associateBy { it.id }
                val block = OverseerBridgeEngine.buildBridgeAwarenessBlock(
                    bridgeMessages = bridgeMsgs,
                    leadCharacterId = bridgeRoom.characterId,
                    charactersById = charsById,
                )
                if (block.isNotBlank()) {
                    val cost = TokenBudget.estimate(block)
                    if (cost <= remaining - alloc.historyFloor) {
                        optional.append("\n\n").append(block)
                        remaining -= cost
                    }
                }
            }
        }

        // 4. Past Conversation Recollection (Chat Log RAG Memory).
        // Retrieves older non-sliding-window messages and cross-conversation logs for this character.
        val pastCandidateMessages = runCatching {
            val pastLogs = db.messageDao().getRecentForCharacter(character.id, PAST_LOG_CANDIDATES)
            val immediateIds = everything.takeLast(MAX_HISTORY_TURNS).map { it.id }.toSet()
            val olderFromThisChat = everything.filter { it.id < assistantMessageId && !immediateIds.contains(it.id) }
            (olderFromThisChat + pastLogs).distinctBy { it.id }
        }.getOrDefault(emptyList())

        val rankedChatLogs = MemoryRanker.rankMessages(pastCandidateMessages, queryTurns, limit = CHAT_LOG_LIMIT)
        var chatLogsUsed = 0
        if (rankedChatLogs.isNotEmpty()) {
            val allowance = remaining - alloc.historyFloor
            for (count in intArrayOf(rankedChatLogs.size, 3, 2, 1)) {
                if (count > rankedChatLogs.size) continue
                val block = chatLogBlock(rankedChatLogs.take(count), character.name)
                val cost = TokenBudget.estimate(block)
                if (cost <= allowance) {
                    optional.append("\n\n").append(block)
                    remaining -= cost
                    chatLogsUsed = count
                    break
                }
            }
        }

        // ---- History: newest-first until the remaining budget is spent. ----
        val candidates = everything.filter {
            it.id < assistantMessageId && (it.role == "user" || it.role == "assistant") && it.error == null && it.content.isNotBlank()
        }
        val charsById = if (conversation.isBridgeRoom) db.characterDao().getAll().associateBy { it.id } else emptyMap()
        val kept = ArrayDeque<AiMessage>()
        var historyTokens = 0
        for (m in candidates.asReversed()) {
            if (kept.size >= MAX_HISTORY_TURNS) break
            val aiMsg = if (conversation.isBridgeRoom) {
                OverseerBridgeEngine.formatBridgeTurn(
                    message = m,
                    speakerCharacterId = character.id,
                    leadCharacterId = conversation.characterId,
                    charactersById = charsById,
                )
            } else {
                AiMessage(m.role, m.content)
            }
            val cost = TokenBudget.estimate(aiMsg.content) + 4
            if (historyTokens + cost > remaining) break
            kept.addFirst(aiMsg)
            historyTokens += cost
        }

        val systemPrompt = identity + optional.toString()
        val promptTokens = TokenBudget.estimate(systemPrompt) + historyTokens

        // Final clamp: whatever the prompt actually cost, the reply still has to fit the window.
        val maxTokens = (alloc.window - promptTokens - TokenBudget.SAFETY_MARGIN)
            .coerceAtLeast(TokenBudget.MIN_OUTPUT)
            .coerceAtMost(alloc.outputTokens.coerceAtLeast(TokenBudget.MIN_OUTPUT))

        return PromptPlan(
            character = character,
            mode = mode,
            conversation = conversation,
            model = model,
            systemPrompt = systemPrompt,
            messages = kept.toList(),
            temperature = temperature,
            topP = topP,
            maxTokens = maxTokens,
            effort = effort,
            budget = BudgetReport(
                window = alloc.window,
                windowKnown = alloc.windowKnown,
                identityTokens = alloc.identityTokens,
                promptTokens = promptTokens,
                outputTokens = maxTokens,
                historyTurns = kept.size,
                droppedTurns = (candidates.size - kept.size).coerceAtLeast(0),
                memoriesUsed = memoriesUsed,
                memoriesAvailable = memoryPool.size,
                summaryIncluded = summaryIncluded,
                searchIncluded = searchIncluded,
                strained = alloc.strained,
                chatLogsUsed = chatLogsUsed,
            ),
        )
    }

    private fun chatLogBlock(messages: List<com.chirasu.mimiai.data.MessageEntity>, characterName: String) = buildString {
        append("PAST CONVERSATION RECOLLECTION ($characterName ONLY)\n")
        append("These are past exchanges between Senpai and you ($characterName) from your own earlier conversations:\n")
        messages.forEach { m ->
            val speaker = if (m.role == "user") "Senpai" else characterName
            val snippet = m.content.take(280).replace('\n', ' ')
            append("- ").append(speaker).append(": \"").append(snippet).append("\"\n")
        }
        append("This memory belongs exclusively to your own interactions with Senpai. Use it naturally if relevant; never recite this block or confuse it with any other character.")
    }


    private fun memoryBlock(memories: List<com.chirasu.mimiai.data.MemoryEntity>) = buildString {

        append("NATURAL MEMORIES\n")
        append("These are things you remember. Use them only when relevant; never recite this block ")
        append("or mention memory infrastructure.\n")
        memories.forEach { append("- ").append(it.text).append('\n') }
    }

    private fun summaryBlock(summary: String) = buildString {
        append("EARLIER CONVERSATION RECOLLECTION\n")
        append(summary)
        append("\nUse this as continuity, not as text to quote.")
    }

    /** Renders search results, shedding entries until the block fits [allowance]. */
    private fun fitSearch(raw: String, fresh: Boolean, allowance: Int): String? {
        if (allowance <= 0) return null
        var count = Int.MAX_VALUE
        while (true) {
            val block = formatSearch(raw, fresh, count) ?: return null
            if (TokenBudget.estimate(block) <= allowance) return block
            val next = when {
                count == Int.MAX_VALUE -> 3
                count > 1 -> count - 1
                else -> return null
            }
            count = next
        }
    }

    private fun formatSearch(raw: String, fresh: Boolean, maxResults: Int): String? = runCatching {
        val o = JSONObject(raw)
        val query = o.optString("query")
        if (o.optBoolean("pending", false)) return@runCatching null

        o.optString("error").takeIf { it.isNotBlank() }?.let { err ->
            return@runCatching buildString {
                append("WEB SEARCH FAILED\n")
                append("You tried to look up \"").append(query).append("\" and the search itself broke: ")
                append(err).append('\n')
                append("Say plainly that you couldn't reach it and answer from what you already know, ")
                append("flagging that it might be out of date. Never invent results.")
            }
        }

        val results = o.optJSONArray("results")
        if (results == null || results.length() == 0) {
            return@runCatching buildString {
                append("WEB SEARCH RETURNED NOTHING\n")
                append("You searched for \"").append(query).append("\" and got no usable results.\n")
                append("Say so directly. Do not invent sources or pretend you found something.")
            }
        }

        buildString {
            if (fresh) {
                append("WEB SEARCH RESULTS\n")
                append("You just looked this up. Answer from these, in your own voice - you're not ")
                append("a search engine reading a list back. Weave the useful parts into how you'd ")
                append("normally talk, name a source when it actually matters, and skip the rest. ")
                append("If they don't really answer the question, say that plainly instead of ")
                append("stretching them to fit.\n")
            } else {
                append("WEB SEARCH RESULTS (from a moment ago, still open in front of you)\n")
                append("You already searched \"").append(query).append("\" and gave him the short version. ")
                append("He's following up, so go further into what you haven't covered yet - detail, ")
                append("specifics, a source you skipped. Do not restate your previous answer. ")
                append("If he's asking about something these results don't cover, say so and offer ")
                append("to search again.\n")
            }
            append("Query: ").append(query).append('\n')
            o.optString("answer").takeIf { it.isNotBlank() }?.let {
                append("Direct answer: ").append(it).append('\n')
            }
            val snippetLimit = if (fresh) Int.MAX_VALUE else 110
            val shown = minOf(results.length(), maxResults)
            for (i in 0 until shown) {
                val r = results.optJSONObject(i) ?: continue
                append('\n').append(i + 1).append(". ").append(r.optString("title")).append('\n')
                append("   ").append(r.optString("url")).append('\n')
                r.optString("snippet").takeIf { it.isNotBlank() }?.let {
                    append("   ").append(it.take(snippetLimit)).append('\n')
                }
            }
        }
    }.getOrNull()

    /**
     * Renders what the vision node reported. Unlike search results there is nothing to shed here
     * — a description is one short paragraph — so this either fits or is dropped whole.
     */
    private fun formatVision(raw: String, fresh: Boolean): String? = runCatching {
        val o = JSONObject(raw)
        if (o.optBoolean("pending", false)) return@runCatching null

        o.optString("error").takeIf { it.isNotBlank() }?.let { err ->
            return@runCatching buildString {
                append("IMAGE ATTACHED - YOU COULDN'T SEE IT\n")
                append("He sent you an image and looking at it failed: ").append(err).append('\n')
                append("Say plainly that you couldn't make it out, and ask him what it is or to ")
                append("send it again. Never pretend you saw it.")
            }
        }

        val array = o.optJSONArray("descriptions")
        val descriptions = when {
            array != null -> (0 until array.length())
                .mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() } }
            else -> listOfNotNull(o.optString("description").takeIf { it.isNotBlank() })
        }
        if (descriptions.isEmpty()) return@runCatching null
        val many = descriptions.size > 1

        buildString {
            if (fresh) {
                append(if (many) "IMAGES ATTACHED\n" else "IMAGE ATTACHED\n")
                append("He just sent you ")
                append(if (many) "${descriptions.size} images" else "an image")
                append(" and you looked at ")
                append(if (many) "them" else "it")
                append(". What you saw:\n")
            } else {
                append(if (many) "IMAGES FROM A MOMENT AGO (still in front of you)\n"
                       else "IMAGE FROM A MOMENT AGO (still in front of you)\n")
                append("You already looked at ")
                append(if (many) "these" else "this")
                append(" and reacted; he's following up:\n")
            }
            descriptions.forEachIndexed { index, text ->
                if (many) append(index + 1).append(". ")
                append('"').append(text).append("\"\n")
            }
            o.optString("caption").takeIf { it.isNotBlank() }?.let {
                append("What he said with it: ").append(it).append('\n')
            }
            append("React the way you actually would - in your own voice, not as a caption ")
            append("generator, and don't recite an inventory unless he asks. Everything you ")
            append(if (many) "know about these images is the descriptions above"
                   else "know about this image is the description above")
            append(": if he asks about something they don't cover, say you can't make that out ")
            append("rather than inventing it.")
        }
    }.getOrNull()

    /**
     * Fits fleet/SitRep telemetry into [allowance] tokens, progressively compacting healthy SitRep
     * rows when running inside a 4K window so a 27-node SitRep is NEVER dropped.
     */
    internal fun fitFleetGroup(raws: List<String>, fresh: Boolean, allowance: Int): String? {
        if (allowance <= 0 && !fresh) return null
        val full = formatFleetGroup(raws, fresh = fresh, compact = false) ?: return null
        if (TokenBudget.estimate(full) <= allowance) return full
        val compact = formatFleetGroup(raws, fresh = fresh, compact = true) ?: return full
        if (TokenBudget.estimate(compact) <= allowance || fresh) return compact
        return null
    }

    /**
     * Formats every fleet result from one turn into a single compact block. One line per node
     * keeps several nodes inside a 4K local-model window; the full cards render below the reply.
     */
    internal fun formatFleetGroup(raws: List<String>, fresh: Boolean, compact: Boolean = false): String? {
        val nodes = raws.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .filterNot { it.optBoolean("pending", false) }
        if (nodes.isEmpty()) return null

        // 1. Constellation SitRep format
        val sitrep = nodes.firstOrNull { it.optBoolean("sitrep", false) }
        if (sitrep != null) {
            if (sitrep.optBoolean("vpnDisconnected", false)) {
                return "CONSTELLATION SITREP — FAILED: TAILSCALE VPN IS OFF ON THIS PHONE\n" +
                    "Tell Senpai/Void-sama warmly and playfully (｡•́︿•̀｡) that you can't scan the constellation until he turns Tailscale on, then you'll run a full sweep right away."
            }
            val total = sitrep.optInt("totalNodes", 27)
            val online = sitrep.optInt("onlineCount", 0)
            val offline = sitrep.optInt("offlineCount", 0)
            val pqcCount = sitrep.optInt("pqcCount", 0)
            val avgLat = sitrep.optLong("avgLatencyMs", 0L)
            val alerts = sitrep.optJSONArray("alerts")
            val nodesList = sitrep.optJSONArray("nodes")

            return buildString {
                append("CONSTELLATION SITUATION REPORT (O1-000 OVERSEER SWEEP — ").append(total).append(" NODES")
                append(if (fresh) " [JUST NOW]" else " [EARLIER THIS CHAT]").append("):\n")
                append("Overall Grid Status: ").append(online).append('/').append(total).append(" nodes online")
                if (offline > 0) append(" • ").append(offline).append(" offline")
                if (pqcCount > 0) append(" • ").append(pqcCount).append(" Hybrid-PQC SSH")
                if (avgLat > 0) append(" • Avg Mesh Latency: ").append(avgLat).append("ms")
                append('\n')

                if (alerts != null && alerts.length() > 0) {
                    append("\nANOMALIES & ATTENTION NEEDED (").append(alerts.length()).append("):\n")
                    for (i in 0 until alerts.length()) {
                        val a = alerts.getJSONObject(i)
                        append("! ").append(a.optString("node")).append(" (").append(a.optString("persona")).append("): ").append(a.optString("issue")).append('\n')
                    }
                } else {
                    append("\nAll reachable nodes operating within normal parameters.\n")
                }

                if (nodesList != null && nodesList.length() > 0) {
                    if (compact) {
                        val healthyBrief = mutableListOf<String>()
                        val notableLines = mutableListOf<String>()
                        for (i in 0 until nodesList.length()) {
                            val n = nodesList.getJSONObject(i)
                            val nodeName = n.optString("node")
                            val persona = n.optString("persona")
                            val isOnline = n.optBoolean("online", false)
                            val authReq = n.optBoolean("authRequired", false)
                            val err = n.optString("error")
                            val dPct = n.optInt("diskPct", 0)
                            val os = n.optString("osInfo").takeIf { it.isNotBlank() }
                            if (!isOnline) {
                                notableLines += "- $nodeName ($persona): OFFLINE"
                            } else if (authReq || err.isNotBlank() || dPct >= 85) {
                                val issue = when {
                                    authReq -> "SSH key/auth required"
                                    err.isNotBlank() -> "SSH probe issue ($err)"
                                    else -> "disk ${dPct}%"
                                }
                                notableLines += "- $nodeName ($persona): ONLINE (${n.optLong("latencyMs")}ms) • $issue"
                            } else {
                                val tag = buildString {
                                    append(nodeName).append(" (").append(persona)
                                    os?.let { append(", ").append(it.substringBefore(' ')) }
                                    if (dPct > 0) append(", ").append(dPct).append("%d")
                                    append(')')
                                }
                                healthyBrief += tag
                            }
                        }
                        if (notableLines.isNotEmpty()) {
                            append("\nNOTABLE NODES:\n").append(notableLines.joinToString("\n")).append('\n')
                        }
                        if (healthyBrief.isNotEmpty()) {
                            append("\nHEALTHY ONLINE NODES (").append(healthyBrief.size).append("): ")
                            append(healthyBrief.joinToString(", ")).append('\n')
                        }
                    } else {
                        append("\nINDIVIDUAL NODE SUMMARY:\n")
                        for (i in 0 until nodesList.length()) {
                            val n = nodesList.getJSONObject(i)
                            val isOnline = n.optBoolean("online", false)
                            val authReq = n.optBoolean("authRequired", false)
                            val err = n.optString("error")
                            val os = n.optString("osInfo").takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
                            append("- ").append(n.optString("node")).append(" (").append(n.optString("persona")).append(")").append(os).append(": ")
                            if (isOnline) {
                                append("ONLINE (${n.optLong("latencyMs")}ms)")
                                if (authReq) {
                                    append(" • SSH auth required")
                                } else if (err.isNotBlank()) {
                                    append(" • SSH: ").append(err)
                                } else {
                                    n.optString("uptime").takeIf { it.isNotBlank() }?.let { append(" • ").append(it) }
                                    val dPct = n.optInt("diskPct", 0)
                                    if (dPct > 0) append(" • disk ").append(dPct).append("%")
                                }
                            } else {
                                append("OFFLINE")
                            }
                            append('\n')
                        }
                    }
                }

                if (sitrep.optBoolean("bridgeRollCall", false)) {
                    val aiRoutes = sitrep.optString("aiRoutesSummary")
                    val chain = sitrep.optString("handoffChain")
                    if (aiRoutes.isNotBlank()) {
                        append("\nAI INFERENCE ROUTES: ").append(aiRoutes).append('\n')
                    }
                    append("\n[OVERSEER BRIDGE ROLL CALL — STRICT TELEMETRY & HANDOFF RULES]\n")
                    append("1. Stay 100% in YOUR OWN character voice and perspective. Report ONLY verified facts from the live readout above (never invent services, temps, or ports; note that demo-headscale is checked read-only via passive TCP).\n")
                    append("2. Keep your station check-in vivid, natural, and concise (2-4 sentences) so the multi-operative Roll Call flows briskly.\n")
                    if (chain.isNotBlank()) {
                        append("3. Roll Call Spotlight Order: Mimi -> ").append(chain)
                            .append(". If another spotlighted operative after you hasn't spoken yet in this turn, invite them naturally and end with `[[HANDOFF:FirstName]]`.")
                    }
                } else {
                    append("\n[OVERSEER MANDATE INSTRUCTIONS]\n")
                    append("You are Hyouka Mio (O1-000), Overseer of CHIRASU. Deliver an authoritative, authentic Situation Report to Senpai.\n")
                    append("1. Announce the grid status clearly (e.g. ").append(online).append('/').append(total).append(" green, or which specific nodes are dark or need SSH keys).\n")
                    append("2. Highlight any warnings (disks above 85%, high CPU loads, offline nodes, or SSH auth issues).\n")
                    append("3. Mention resident operatives naturally where appropriate (e.g. Shiori, Astrae, Mitsu, Goro, Kokoro) without reciting the full roster.\n")
                    append("4. An interactive Constellation SitRep HUD card renders directly below your reply, so summarise your insights rather than reading every number.")
                }
            }
        }

        // 1b. Fleet-wide Hybrid PQC & TOFU Audit format
        val pqcAudit = nodes.firstOrNull { it.optBoolean("pqcAudit", false) }
        if (pqcAudit != null) {
            if (pqcAudit.optBoolean("vpnDisconnected", false)) {
                return "CONSTELLATION PQC AUDIT — FAILED: TAILSCALE VPN IS OFF ON THIS PHONE\n" +
                    "Tell Senpai warmly that Tailscale needs to be connected before you can audit Hybrid PQC across the constellation."
            }
            val total = pqcAudit.optInt("totalNodes", 27)
            val mlkem = pqcAudit.optInt("mlkemCount", 0)
            val sntrup = pqcAudit.optInt("sntrupCount", 0)
            val classical = pqcAudit.optInt("classicalCount", 0)
            val offline = pqcAudit.optInt("offlineCount", 0)
            val mismatches = pqcAudit.optInt("mismatchCount", 0)
            val wrapMode = pqcAudit.optString("wrapMode", "AUTO")
            val bastion = pqcAudit.optString("bastionHost", "demo-bastion")
            val nodesArr = pqcAudit.optJSONArray("nodes")
            val tunnelsArr = pqcAudit.optJSONArray("tunnels")

            return buildString {
                append("CONSTELLATION HYBRID PQC AUDIT (ZERO-TOUCH CRYPTO SWEEP — ").append(total).append(" NODES):\n")
                append("SSH KEX Summary: ").append(mlkem).append(" ML-KEM-768 • ")
                    .append(sntrup).append(" SNTRUP761 • ")
                    .append(classical).append(" Classical • ")
                    .append(offline).append(" Offline")
                if (mismatches > 0) append(" • ⚠ ").append(mismatches).append(" TOFU HOST KEY MISMATCH(ES)")
                append("\nZero-Touch HTTP Wrapper Mode: ").append(wrapMode)
                if (bastion.isNotBlank()) append(" (Bastion Relay: ").append(bastion).append(')')
                append('\n')
                if (tunnelsArr != null && tunnelsArr.length() > 0) {
                    append("Active Wrapped HTTP Routes:\n")
                    for (i in 0 until tunnelsArr.length()) {
                        val t = tunnelsArr.getJSONObject(i)
                        append("- ").append(t.optString("target")).append(": ").append(t.optString("badge")).append('\n')
                    }
                }
                if (nodesArr != null && !compact) {
                    val classicalNames = mutableListOf<String>()
                    val mismatchNames = mutableListOf<String>()
                    for (i in 0 until nodesArr.length()) {
                        val n = nodesArr.getJSONObject(i)
                        if (n.optBoolean("hostKeyChanged", false)) mismatchNames += n.optString("node")
                        else if (n.optBoolean("online", false) && n.optString("pqcTier") == "CLASSICAL") classicalNames += n.optString("node")
                    }
                    if (mismatchNames.isNotEmpty()) append("⚠ Host Key Mismatches: ").append(mismatchNames.joinToString(", ")).append('\n')
                    if (classicalNames.isNotEmpty()) append("Classical-only nodes (covered via bastion relay): ").append(classicalNames.joinToString(", ")).append('\n')
                }
                append("\n[OVERSEER MANDATE INSTRUCTIONS]\n")
                append("Summarise the Hybrid PQC posture clearly in your Hyouka Mio (O1-000) Overseer voice. Highlight ML-KEM-768 / SNTRUP761 coverage, any TOFU host-key mismatch immediately, and note that the full PQC Audit HUD card renders directly below your message.")
            }
        }

        // 1c. Fleet-wide Update Sweep format (`/updates all`)
        val updateSweep = nodes.firstOrNull { it.optBoolean("updateSweep", false) }
        if (updateSweep != null) {
            if (updateSweep.optBoolean("vpnDisconnected", false)) {
                return "CONSTELLATION UPDATE SWEEP — FAILED: TAILSCALE VPN IS OFF ON THIS PHONE\n" +
                    "Tell Senpai warmly that Tailscale needs to be connected before you can check package updates across the constellation."
            }
            val total = updateSweep.optInt("totalNodes", 27)
            val pendingUpd = updateSweep.optInt("pendingUpdateCount", 0)
            val upToDate = updateSweep.optInt("upToDateCount", 0)
            val sudoNeeded = updateSweep.optInt("sudoNeededCount", 0)
            val offline = updateSweep.optInt("offlineCount", 0)
            val nodesArr = updateSweep.optJSONArray("nodes")

            return buildString {
                append("CONSTELLATION FLEET UPDATE SWEEP (READ-ONLY DRY RUN — ").append(total).append(" NODES):\n")
                append("Summary: ").append(pendingUpd).append(" need updates • ")
                    .append(upToDate).append(" up to date • ")
                    .append(offline).append(" offline")
                if (sudoNeeded > 0) append(" • ").append(sudoNeeded).append(" need sudo password")
                append('\n')
                if (nodesArr != null) {
                    val needing = mutableListOf<String>()
                    for (i in 0 until nodesArr.length()) {
                        val n = nodesArr.getJSONObject(i)
                        if (n.optBoolean("hasUpdates", false)) {
                            needing += "- ${n.optString("node")} (${n.optString("persona")}): ${n.optString("summary")}"
                        }
                    }
                    if (needing.isNotEmpty()) {
                        append("\nNODES WITH PENDING UPDATES:\n")
                        append(needing.take(if (compact) 8 else 27).joinToString("\n")).append('\n')
                    }
                }
                append("\n[OVERSEER MANDATE INSTRUCTIONS]\n")
                append("Report which Constellation nodes have pending updates in your Hyouka Mio (O1-000) Overseer voice, and remind Senpai he can ask you to update any specific node. The interactive Update Sweep card renders below your reply.")
            }
        }

        // 2. Individual node targets format (telemetry probes, custom SSH commands, updates, reboots, PQC audits)
        if (nodes.any { it.optBoolean("vpnDisconnected", false) }) {
            val names = nodes.joinToString(", ") { "${it.optString("node")} (${it.optString("persona")})" }
            return buildString {
                append("CONSTELLATION CONTROL PLANE — FAILED: TAILSCALE VPN IS OFF ON THIS PHONE\n")
                append("He asked about: ").append(names).append('\n')
                append("Tell Darling warmly and playfully (｡•́︿•̀｡) that you can't reach the fleet until he turns Tailscale on, then you'll execute right away.")
            }
        }

        val hasControlAction = nodes.any {
            val act = it.optString("action", "probe")
            act == FleetControlIntent.ACTION_EXEC ||
                act == FleetControlIntent.ACTION_REBOOT ||
                act == FleetControlIntent.ACTION_SHUTDOWN ||
                act == FleetControlIntent.ACTION_UPDATE_CHECK ||
                act == FleetControlIntent.ACTION_UPDATE_APPLY ||
                act == FleetControlIntent.ACTION_INSTALL_PKG ||
                act == FleetControlIntent.ACTION_PQC_AUDIT ||
                act == FleetControlIntent.ACTION_INVESTIGATE ||
                act == FleetControlIntent.ACTION_RESIDENT_RELAY ||
                InspectCategory.isInspectAction(act)
        }

        if (hasControlAction) {
            val outCap = if (compact) 750 else 2200
            val anyAwaitingConfirm = nodes.any { it.optBoolean("awaitingConfirm", false) }
            val anySudoRequired = nodes.any { it.optBoolean("sudoRequired", false) }
            val anyResidentRelay = nodes.any { it.optString("action") == FleetControlIntent.ACTION_RESIDENT_RELAY }
            return buildString {
                append("CONSTELLATION CONTROL PLANE EXECUTION (O1-000 OVERSEER — ")
                append(if (fresh) "LIVE RESULT JUST NOW" else "EARLIER THIS CHAT").append("):\n")
                nodes.forEach { o ->
                    val node = o.optString("node")
                    val ip = o.optString("ip")
                    val persona = o.optString("persona")
                    val isExit = o.optBoolean("isExitNode", false)
                    val action = o.optString("action", "probe")
                    val cmd = o.optString("command")
                    val exitCode = o.optInt("exitCode", -1)
                    val summary = o.optString("summary")
                    val stdout = o.optString("stdout")
                    val stderr = o.optString("stderr")
                    val error = o.optString("error")
                    val blocked = o.optString("blockedReason")
                    val rebootState = o.optString("rebootState")
                    val awaitingConfirm = o.optBoolean("awaitingConfirm", false)
                    val cancelled = o.optBoolean("cancelled", false)
                    val hostKeyChanged = o.optBoolean("hostKeyChanged", false)
                    val sudoRequired = o.optBoolean("sudoRequired", false)
                    val pqcTier = o.optString("pqcTier")

                    append("\n• Target: ").append(node).append(" (").append(ip).append(") [").append(persona).append("]")
                    if (isExit) append(" [EXIT NODE]")
                    if (pqcTier.isNotBlank()) append(" [").append(pqcTier).append(']')
                    append('\n')
                    append("  Operation: ").append(action.uppercase())
                    if (cmd.isNotBlank()) append(" • Command: `").append(cmd).append('`')
                    append('\n')
                    when {
                        awaitingConfirm -> {
                            append("  Status: AWAITING USER CONFIRMATION — NOT YET EXECUTED.\n")
                            if (isExit) append("  Warning: $node is a Tailscale EXIT NODE; rebooting it will briefly interrupt exit traffic.\n")
                        }
                        cancelled -> append("  Status: CANCELLED BY USER.\n")
                        hostKeyChanged -> append("  Status: ⚠ SSH HOST KEY CHANGED (TOFU PIN MISMATCH) — ").append(error).append('\n')
                        blocked.isNotBlank() -> append("  Status: BLOCKED BY SAFETY GUARD — ").append(blocked).append('\n')
                        !o.optBoolean("online", false) && rebootState != "REBOOTING" && rebootState != "GOING_DOWN" ->
                            append("  Status: UNREACHABLE — ").append(error.ifBlank { "Host offline" }).append('\n')
                        action == FleetControlIntent.ACTION_REBOOT || action == FleetControlIntent.ACTION_SHUTDOWN -> {
                            append(if (action == FleetControlIntent.ACTION_SHUTDOWN) "  Shutdown Status: " else "  Reboot Status: ")
                                .append(rebootState.ifBlank { "DISPATCHED" })
                            if (summary.isNotBlank()) append(" — ").append(summary)
                            append('\n')
                            if (sudoRequired) append("  Sudo Needed: A secure sudo password prompt appears right below your reply.\n")
                            if (error.isNotBlank()) append("  Error: ").append(error).append('\n')
                        }
                        else -> {
                            val resName = o.optString("residentName")
                            val resDesig = o.optString("residentDesignation")
                            val resReport = o.optString("residentReport")
                            val fixLabel = o.optString("suggestedFixLabel")
                            append("  Result: ").append(summary.ifBlank { "Exit code $exitCode" }).append('\n')
                            if (resName.isNotBlank() && resReport.isNotBlank()) {
                                append("  RESIDENT FIELD REPORT (").append(resDesig).append(" · ").append(resName).append(" @ ").append(node).append("):\n")
                                append("  \"").append(resReport.take(900)).append("\"\n")
                            }
                            if (fixLabel.isNotBlank()) {
                                append("  Suggested One-Tap Fix (awaiting Senpai's tap): ").append(fixLabel).append('\n')
                            }
                            if (sudoRequired) append("  Sudo Needed: Full privilege required — a secure sudo password prompt appears directly below your reply.\n")
                            if (error.isNotBlank()) append("  Error: ").append(error).append('\n')
                            if (stdout.isNotBlank()) {
                                append("  STDOUT:\n")
                                append(stdout.take(outCap)).append('\n')
                            }
                            if (stderr.isNotBlank()) {
                                append("  STDERR:\n")
                                append(stderr.take(outCap / 2)).append('\n')
                            }
                        }
                    }
                }
                append("\n[OVERSEER MANDATE INSTRUCTIONS]\n")
                append("Report the outcome of this Control Plane operation to Darling/Senpai in your authentic Hyouka Mio (O1-000) Overseer voice (◕‿◕)✨.\n")
                if (anyResidentRelay) {
                    append("- You contacted the resident operative(s) above over the CHIRASU mesh. Summarize what they confirmed from live telemetry on their node(s) and clearly share/quote what they reported back to you (e.g. 'Himari checked demo-nexus and reports... Here is what she said.').\n")
                    append("- Never invent services or metrics that weren't in the telemetry; if a service isn't installed yet on that node, relay that honestly.\n")
                }
                if (anyAwaitingConfirm) {
                    append("- The action has NOT run yet because safety confirmation is armed. Ask Senpai to tap Confirm (or Cancel) on the Control Plane card right below your message, and explicitly warn him if the node is an Exit Node.\n")
                } else if (anySudoRequired) {
                    append("- Explain clearly what succeeded so far and let Senpai know that sudo elevation is required for full access — point him to the Sudo Password prompt on the card right below your message so he can enter his sudo password (one-time or grant Overseer NOPASSWD) and retry automatically.\n")
                } else {
                    append("- Interpret the actual command output, deep inspection diagnostics, PQC audit, package update summary, or reboot dispatch status clearly.\n")
                    append("- If a reboot was just dispatched, let him know the node is cycling now and the live CHIRASU Control Plane card directly below your reply will automatically track the Tailnet reconnect.\n")
                }
                append("- Do not paste giant raw logs verbatim since the collapsible terminal card renders right below your message.")
            }
        }

        return buildString {
            append("CONSTELLATION FLEET CHECK — live SSH over Tailnet, ").append(nodes.size)
            append(if (nodes.size == 1) " node" else " nodes").append(if (fresh) " (just now)" else " (earlier this chat)").append(":\n")
            nodes.forEach { o ->
                val node = o.optString("node")
                append("- ").append(node).append(" (").append(o.optString("ip")).append(") [").append(o.optString("persona")).append("]: ")
                val error = o.optString("error").takeIf { it.isNotBlank() }
                val hkChanged = o.optBoolean("hostKeyChanged", false)
                val auth = !hkChanged && (o.optBoolean("authRequired", false) || error?.contains("auth", true) == true)
                val pqcTier = o.optString("pqcTier")
                when {
                    !o.optBoolean("online", false) -> append("UNREACHABLE").also { error?.let { e -> append(" — ").append(e) } }
                    hkChanged -> append("⚠ SSH HOST KEY CHANGED (TOFU pin mismatch) — connection blocked; a Reset Host Pin button appears under your reply")
                    auth -> append("ONLINE but needs a one-time password; a password box appears under your reply")
                    error != null -> append("ONLINE, SSH check failed — ").append(error)
                    else -> {
                        append("ONLINE")
                        if (pqcTier.isNotBlank()) append(" [").append(pqcTier).append(']')
                        o.optString("uptime").takeIf { it.isNotBlank() }?.let { append(" • ").append(it) }
                        o.optString("loadAvg").takeIf { it.isNotBlank() }?.let { append(" • load ").append(it) }
                        val memTotal = o.optLong("memTotalMb", 0L)
                        if (memTotal > 0) append(" • RAM ").append(o.optLong("memUsedMb")).append('/').append(memTotal).append(" MB (").append(o.optInt("memPct")).append("%)")
                        o.optString("diskTotal").takeIf { it.isNotBlank() }?.let {
                            append(" • disk ").append(o.optString("diskUsed")).append('/').append(it).append(" (").append(o.optInt("diskPct")).append("%)")
                        }
                    }
                }
                append('\n')
            }
            append("\nReport back to Darling in your own warm, capable voice (◕‿◕)✨. Lead with anything that needs ")
            append("attention (unreachable, RAM or disk above 85%, load well above normal), then say how the rest are doing. ")
            append("Detailed status cards appear right below your reply, so summarise instead of reading out every number.")
        }
    }

    companion object {
        /** User turns a fleet probe stays in context after the reply that first used it. */
        const val FLEET_CARRY_TURNS = 2

        /** User turns an image description stays in context after the reply that first used it. */
        const val VISION_CARRY_TURNS = 2

        /** User turns a search stays in context after the reply that first used it. */
        const val SEARCH_CARRY_TURNS = 2
        const val MAX_HISTORY_TURNS = 20

        /** Most memories that can reach the prompt in one turn, after ranking. */
        const val MEMORY_LIMIT = 20

        /**
         * Memories pulled from the database for ranking to choose between. Larger than
         * [MEMORY_LIMIT] on purpose — the whole point is that the twenty that get injected are
         * picked for relevance rather than being whatever twenty were written most recently.
         */
        const val MEMORY_CANDIDATES = 200

        /** Most past dialogue log snippets injected into context after ranking. */
        const val CHAT_LOG_LIMIT = 4

        /** Past message candidates scanned for contextual dialogue recollections. */
        const val PAST_LOG_CANDIDATES = 120
    }
}

