package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.CharacterEntity
import com.chirasu.mimiai.data.ConversationEntity
import com.chirasu.mimiai.data.MessageEntity

/**
 * Pure, unit-testable orchestration engine for the shared CHIRASU Overseer Bridge room.
 *
 * Design goals:
 * - **Mimi at the helm by default**: the Bridge starts with Mimi (`BuiltIns.CHARACTER_MIMI`),
 *   and scales seamlessly to Tessa (`O1-030`) and any future characters uploaded by the user.
 * - **Native per-speaker routing**: each speaking character uses their own persona, memories,
 *   avatar, color palette, and preferred inference hardware (e.g. Tessa -> W5500 + RX 470 16GB).
 * - **Natural cross-character dialogue without runaway loops**: supports `@Name` mentions,
 *   explicit `[[HANDOFF:Name]]` tags (stripped before display), and direct questions between
 *   present characters — strictly bounded by `conversation.banterLimit` (0..3 hops).
 */
object OverseerBridgeEngine {

    const val BRIDGE_CONVERSATION_ID = "chirasu_overseer_bridge"
    const val BRIDGE_DEFAULT_TITLE = "Overseer Bridge"
    const val MAX_BANTER_LIMIT = 3

    private val HANDOFF_REGEX = Regex("""\[\[\s*HANDOFF\s*:\s*([^\]\r\n]+?)\s*\]\]""", RegexOption.IGNORE_CASE)
    private val MENTION_REGEX = Regex("""@([A-Za-z][A-Za-z0-9_-]{1,28})""")

    /** Parses stored comma-separated participant IDs, always ensuring the room lead is included. */
    fun parseParticipantIds(raw: String, leadCharacterId: String = BuiltIns.CHARACTER_MIMI): List<String> {
        val parsed = raw.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return if (leadCharacterId in parsed) parsed else listOf(leadCharacterId) + parsed
    }

    /** Resolves active [CharacterEntity] participants present in the Bridge room, preserving order. */
    fun resolveParticipants(
        conversation: ConversationEntity,
        allCharacters: List<CharacterEntity>,
    ): List<CharacterEntity> {
        val byId = allCharacters.associateBy { it.id }
        val ids = parseParticipantIds(conversation.participantIds, conversation.characterId)
        val resolved = ids.mapNotNull { byId[it] }
        return resolved.ifEmpty { listOfNotNull(byId[conversation.characterId] ?: allCharacters.firstOrNull()) }
    }

    /** Matches a short alias, first name, or full name (e.g. "Tessa" -> "Dr. Tessa Ashcroft") to a participant. */
    fun matchCharacter(query: String, candidates: List<CharacterEntity>): CharacterEntity? {
        val q = query.trim().lowercase().removePrefix("@").trim()
        if (q.isBlank()) return null

        // 1. Exact ID or exact full name match
        candidates.firstOrNull { it.id.equals(q, ignoreCase = true) || it.name.equals(q, ignoreCase = true) }
            ?.let { return it }

        // 2. Match any meaningful token of a character's name (skipping honorifics like "dr.")
        val honorifics = setOf("dr", "dr.", "operator", "ms", "ms.", "mr", "mr.", "miss")
        candidates.firstOrNull { ch ->
            val tokens = ch.name.lowercase()
                .split(Regex("""[\s\-_()]+"""))
                .map { it.trim() }
                .filter { it.length >= 2 && it !in honorifics }
            tokens.any { it == q } || ch.id.lowercase().removePrefix("chirasu_") == q
        }?.let { return it }

        // 3. Prefix match on first meaningful token (>= 3 chars)
        if (q.length >= 3) {
            candidates.firstOrNull { ch ->
                val tokens = ch.name.lowercase()
                    .split(Regex("""[\s\-_()]+"""))
                    .map { it.trim() }
                    .filter { it.length >= 3 && it !in honorifics }
                tokens.any { it.startsWith(q) }
            }?.let { return it }
        }
        return null
    }

    /** Extracts clean searchable aliases for a character (e.g., "Dr. Tessa Ashcroft" -> ["tessa", "ashcroft"]). */
    fun characterAliases(ch: CharacterEntity): List<String> {
        val honorifics = setOf("dr", "dr.", "operator", "ms", "ms.", "mr", "mr.", "miss", "the")
        val tokens = ch.name.lowercase()
            .split(Regex("""[\s\-_()]+"""))
            .map { it.trim() }
            .filter { it.length >= 2 && it !in honorifics }
        val idAlias = ch.id.lowercase().removePrefix("chirasu_")
        return (listOf(ch.name.lowercase(), idAlias) + tokens).distinct().filter { it.length >= 2 }
    }

    /** Short display handle for chips/tags: "Dr. Tessa Ashcroft" -> "Tessa", "Mimi" -> "Mimi". */
    fun shortName(ch: CharacterEntity): String {
        val honorifics = setOf("dr", "dr.", "operator", "ms", "ms.", "mr", "mr.", "miss")
        val parts = ch.name.trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
        return parts.firstOrNull { it.lowercase() !in honorifics } ?: ch.name
    }

    /**
     * Picks who speaks FIRST when the user sends a message in the Overseer Bridge:
     * 1. Explicit `@Name` at the start (or anywhere if only one present character is `@mentioned`)
     * 2. Direct opening address like `"Tessa, how is your rig?"` or `"Hey Tessa ..."`
     *    (note: `"Mimi, ask Tessa how she's doing"` starts with Mimi, so Mimi speaks first and then hands off!)
     * 3. Default room lead (Mimi).
     */
    fun resolveInitialSpeaker(
        userText: String,
        participants: List<CharacterEntity>,
        defaultLead: CharacterEntity,
    ): CharacterEntity {
        val trimmed = userText.trim()
        if (trimmed.isBlank() || participants.size <= 1) return defaultLead

        // 1. Leading @mention always wins
        if (trimmed.startsWith("@")) {
            val firstMention = MENTION_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
            if (!firstMention.isNullOrBlank()) {
                matchCharacter(firstMention, participants)?.let { return it }
            }
        }

        // 2. Direct opening vocative: "Mimi, ...", "Hey Tessa, ...", "Yo Yui ..."
        val openingMatch = Regex("""^(?:hey|hi|yo|ok|okay|please)?\s*([A-Za-z][A-Za-z0-9_-]{1,20})\s*[,:]""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        if (openingMatch != null) {
            matchCharacter(openingMatch.groupValues[1], participants)?.let { return it }
        }

        // 3. Single @mention anywhere in the prompt (unless the user explicitly told lead to ask someone)
        val lower = trimmed.lowercase()
        val askLeadPattern = Regex("""\b(ask|tell|check\s+with|check\s+on|ping)\b""").containsMatchIn(lower)
        val mentions = MENTION_REGEX.findAll(trimmed)
            .mapNotNull { matchCharacter(it.groupValues[1], participants) }
            .distinctBy { it.id }
            .toList()
        if (mentions.size == 1 && !askLeadPattern) {
            return mentions.first()
        }

        // 4. If prompt mentions exactly one non-lead present participant by name and does NOT mention lead or ask-lead
        val leadAliases = characterAliases(defaultLead)
        val mentionsLead = leadAliases.any { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(lower) }
        if (!mentionsLead && !askLeadPattern) {
            val namedOthers = participants.filter { p ->
                p.id != defaultLead.id &&
                    characterAliases(p).any { alias -> Regex("""\b${Regex.escape(alias)}\b""").containsMatchIn(lower) }
            }
            if (namedOthers.size == 1) {
                return namedOthers.first()
            }
        }

        return defaultLead
    }

    /**
     * Inspects a completed Bridge reply to decide whether another present character should reply next
     * within the current turn's `banterLimit`.
     */
    fun detectNextSpeaker(
        rawReplyText: String,
        currentSpeakerId: String,
        participants: List<CharacterEntity>,
        spokenIdsInTurn: Set<String>,
        banterRemaining: Int,
    ): CharacterEntity? {
        if (banterRemaining <= 0 || participants.size <= 1) return null
        val others = participants.filter { it.id != currentSpeakerId }
        if (others.isEmpty()) return null

        // Helper: prefer someone who hasn't spoken yet in this turn, unless explicitly tagged with [[HANDOFF:...]]
        val freshOthers = others.filter { it.id !in spokenIdsInTurn }

        // 1. Explicit [[HANDOFF:Name]] directive emitted by the model
        val explicitTarget = HANDOFF_REGEX.findAll(rawReplyText)
            .mapNotNull { matchCharacter(it.groupValues[1], others) }
            .lastOrNull()
        if (explicitTarget != null) {
            return explicitTarget
        }

        // 2. Explicit @Name mention of another present character
        val mentioned = MENTION_REGEX.findAll(rawReplyText)
            .mapNotNull { matchCharacter(it.groupValues[1], freshOthers.ifEmpty { others }) }
            .lastOrNull()
        if (mentioned != null) {
            return mentioned
        }

        // 3. Natural direct question / vocative toward a fresh present participant
        // (e.g., "Tessa, how's your rig holding up?" or "How are you doing over there, Tessa?")
        if (freshOthers.isNotEmpty() && rawReplyText.contains("?")) {
            val lower = rawReplyText.lowercase()
            val tailWindow = lower.takeLast(320)
            val addressed = freshOthers.filter { candidate ->
                characterAliases(candidate).any { alias ->
                    val esc = Regex.escape(alias)
                    Regex("""(?:\b$esc\s*[,:?]|,\s*$esc\s*[?!.]|\bhey\s+$esc\b|\bover\s+to\s+you,?\s+$esc\b)""")
                        .containsMatchIn(tailWindow)
                }
            }
            if (addressed.size == 1) {
                return addressed.first()
            }
        }

        return null
    }

    /** Removes internal `[[HANDOFF:...]]` directives cleanly so they never appear in chat bubbles or TTS. */
    fun stripHandoffDirectives(text: String): String =
        HANDOFF_REGEX.replace(text, "").replace(Regex("""[ \t]+\n"""), "\n").trim()

    /**
     * System prompt overlay injected ONLY in Overseer Bridge rooms so each character stays
     * authentically in their own voice, knows who else is in the room, and can naturally pass the mic.
     */
    fun buildBridgeSystemDirective(
        speaker: CharacterEntity,
        participants: List<CharacterEntity>,
        banterRemaining: Int,
    ): String {
        val speakerShort = shortName(speaker)
        val companions = participants.filter { it.id != speaker.id }
        val companionList = if (companions.isEmpty()) {
            "Only Senpai (the user) is here with you right now."
        } else {
            companions.joinToString(", ") { "${it.name} (@${shortName(it)})" }
        }
        return buildString {
            append("\n\n[CHIRASU OVERSEER BRIDGE — SHARED COMMAND ROOM]\n")
            append("You are speaking as ").append(speaker.name).append(" in the shared Overseer Bridge room.\n")
            append("Other characters currently present: ").append(companionList).append(".\n")
            append("Strict room rules:\n")
            append("- Speak ONLY as ").append(speakerShort).append(". Never write dialogue or prefix lines for another character.\n")
            append("- Messages in the transcript marked `[Name]: ...` were spoken by that other character.\n")
            if (companions.isNotEmpty() && banterRemaining > 0) {
                append("- If you ask another present character a question, check in on them, or want them to weigh in right after you, end your message with `[[HANDOFF:FirstName]]` (for example `[[HANDOFF:")
                    .append(shortName(companions.first()))
                    .append("]]`). Only hand off when genuinely inviting them to speak.\n")
            } else if (companions.isNotEmpty()) {
                append("- Wrap up this exchange cleanly; do not emit a handoff tag on this turn.\n")
            }
            append("- Keep Bridge exchanges natural, vivid, and concise so multiple characters can converse smoothly.")
        }
    }

    /**
     * Converts raw room messages into role-correct [AiMessage] turns for [speakerCharacterId]:
     * - User turns stay `role="user"` prefixed with `[Senpai]` when multi-character context is present.
     * - [speakerCharacterId]'s own prior messages stay `role="assistant"` (clean text).
     * - Other characters' prior messages become `role="user"` prefixed with `[SpeakerName]: ...`
     *   so the LLM treats them as incoming speech from another person in the room rather than its own past replies.
     */
    fun formatBridgeTurn(
        message: MessageEntity,
        speakerCharacterId: String,
        leadCharacterId: String,
        charactersById: Map<String, CharacterEntity>,
    ): AiMessage {
        if (message.role == "user") {
            return AiMessage("user", "[Senpai]: ${message.content}")
        }
        val msgSpeakerId = message.speakerCharacterId ?: leadCharacterId
        val clean = stripHandoffDirectives(message.content)
        if (msgSpeakerId == speakerCharacterId) {
            return AiMessage("assistant", clean)
        }
        val otherName = charactersById[msgSpeakerId]?.let(::shortName) ?: msgSpeakerId
        return AiMessage("user", "[$otherName]: $clean")
    }

    /**
     * Compact awareness block injected into a Personal 1:1 chat ONLY when the user toggles
     * `bridgeAware = true` for that personal tab.
     */
    fun buildBridgeAwarenessBlock(
        bridgeMessages: List<MessageEntity>,
        leadCharacterId: String,
        charactersById: Map<String, CharacterEntity>,
        maxEntries: Int = 6,
    ): String {
        val recent = bridgeMessages
            .filter { (it.role == "user" || it.role == "assistant") && it.error == null && !it.isStreaming && it.content.isNotBlank() }
            .takeLast(maxEntries)
        if (recent.isEmpty()) return ""
        return buildString {
            append("RECENT OVERSEER BRIDGE HIGHLIGHTS (Shared Room Context)\n")
            append("You are in a private 1-on-1 chat with Senpai, with Bridge awareness enabled. Recent highlights from the shared Bridge room:\n")
            recent.forEach { m ->
                val who = if (m.role == "user") {
                    "Senpai"
                } else {
                    val sid = m.speakerCharacterId ?: leadCharacterId
                    charactersById[sid]?.let(::shortName) ?: sid
                }
                val snippet = stripHandoffDirectives(m.content).take(220).replace('\n', ' ')
                append("- ").append(who).append(": ").append(snippet).append('\n')
            }
            append("Reference this naturally only if relevant.")
        }
    }

    /** Formats the banter limit chip label for the Bridge UI. */
    fun banterLabel(limit: Int): String = when (limit.coerceIn(0, MAX_BANTER_LIMIT)) {
        0 -> "Manual (@only)"
        1 -> "1 reply hop"
        else -> "Banter (${limit.coerceIn(0, MAX_BANTER_LIMIT)} hops)"
    }
}
