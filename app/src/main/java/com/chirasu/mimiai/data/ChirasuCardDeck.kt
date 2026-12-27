package com.chirasu.mimiai.data

import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * CHIRASU Character Card Deck & Universal Persona Importer.
 *
 * Bridges:
 * 1. All 30+ canonical CHIRASU Resident Operatives ([ResidentRegistry.ALL_RESIDENTS]) so any
 *    operative can be promoted in 1 tap into a full persistent [CharacterEntity] or direct chat.
 * 2. Universal Character Card parsing (CHIRASU Markdown cards, SillyTavern / TavernAI V1 & V2
 *    JSON character cards, or freeform briefs) — either creating a standalone character OR
 *    slotting directly into Tessa's `Card Emulation` mode on `W5500 + RX 470 (16GB)` (Qwen3.6-32B).
 */
object ChirasuCardDeck {

    data class ParsedCharacterCard(
        val name: String,
        val subtitle: String,
        val corePrompt: String,
        val greeting: String = "",
        val primaryHex: String = "#00E5B8",
        val accentHex: String = "#B388FF",
    )

    /**
     * Full canon character entry loaded lazily from `assets/chirasu_roster.json` (covering all
     * CHIRASU Operatives, Null Order Core Artifacts A-001..A-008, and ISO / Extended Cast).
     */
    data class RosterCard(
        val id: String,
        val name: String,
        val fullName: String,
        val designation: String,
        val faction: String, // "CHIRASU", "NULL_ORDER", "ISO"
        val hostname: String,
        val role: String,
        val tagline: String,
        val avatarRef: String,
        val primaryHex: String,
        val secondaryHex: String,
        val accentHex: String,
        val backgroundHex: String,
        val surfaceHex: String,
        val temperature: Double = 0.72,
        val sortOrder: Int = 100,
        val corePrompt: String,
    ) {
        val characterEntityId: String get() = "chirasu_$id"

        val factionLabel: String
            get() = when (faction) {
                "NULL_ORDER" -> "Null Order"
                "ISO" -> "ISO & Cast"
                else -> "CHIRASU"
            }
    }

    @Volatile
    private var cachedRoster: List<RosterCard>? = null

    /**
     * Loads the complete CHIRASU + Null Order + ISO roster from `assets/chirasu_roster.json`
     * (cached in memory after first load). Gracefully falls back to [summonableOperatives]
     * if the asset is absent or intentionally emptied (e.g. in the public showcase build).
     */
    fun loadUniverseRoster(context: android.content.Context): List<RosterCard> {
        cachedRoster?.let { return it }
        val loaded = runCatching {
            val raw = context.assets.open("chirasu_roster.json").bufferedReader().use { it.readText() }
            parseRosterJson(raw)
        }.getOrDefault(emptyList())

        val result = if (loaded.isNotEmpty()) {
            loaded
        } else {
            summonableOperatives().mapIndexed { idx, op ->
                val mat = materializeOperative(op, sortOrder = 100 + idx)
                RosterCard(
                    id = op.id,
                    name = op.name,
                    fullName = op.fullName,
                    designation = op.designation,
                    faction = "CHIRASU",
                    hostname = op.hostname,
                    role = op.role,
                    tagline = op.voiceBrief,
                    avatarRef = mat.avatarRef,
                    primaryHex = mat.primaryHex,
                    secondaryHex = mat.secondaryHex,
                    accentHex = mat.accentHex,
                    backgroundHex = mat.backgroundHex,
                    surfaceHex = mat.surfaceHex,
                    temperature = mat.temperature,
                    sortOrder = 100 + idx,
                    corePrompt = mat.corePrompt,
                )
            }
        }
        cachedRoster = result
        return result
    }

    /** Pure JSON parser for `chirasu_roster.json` (unit-testable without Android Context). */
    fun parseRosterJson(rawJson: String): List<RosterCard> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("characters") ?: return emptyList()
        val out = ArrayList<RosterCard>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            val prompt = o.optString("corePrompt").trim()
            if (id.isBlank() || name.isBlank() || prompt.isBlank()) continue
            out += RosterCard(
                id = id,
                name = name,
                fullName = o.optString("fullName").ifBlank { name },
                designation = o.optString("designation"),
                faction = o.optString("faction").ifBlank { "CHIRASU" },
                hostname = o.optString("hostname"),
                role = o.optString("role"),
                tagline = o.optString("tagline"),
                avatarRef = o.optString("avatarRef").ifBlank { "roster:$id" },
                primaryHex = o.optString("primaryHex").ifBlank { "#00E5B8" },
                secondaryHex = o.optString("secondaryHex").ifBlank { "#CFD8DC" },
                accentHex = o.optString("accentHex").ifBlank { "#B388FF" },
                backgroundHex = o.optString("backgroundHex").ifBlank { "#0A0F14" },
                surfaceHex = o.optString("surfaceHex").ifBlank { "#141D26" },
                temperature = o.optDouble("temperature", 0.72),
                sortOrder = o.optInt("sortOrder", 100 + i),
                corePrompt = prompt,
            )
        }
        return out
    }

    /** Promotes a [RosterCard] into a full persistent [CharacterEntity] with real portrait & palette. */
    fun materializeRosterCard(
        card: RosterCard,
        preferredRouteId: String = BuiltIns.ROUTE_W5500_RX470,
    ): CharacterEntity = CharacterEntity(
        id = card.characterEntityId,
        name = card.fullName,
        corePrompt = card.corePrompt,
        behaviorModifier = "",
        preferredRouteId = preferredRouteId,
        temperature = card.temperature,
        topP = 0.90,
        maxTokens = 1280,
        defaultEffort = false,
        avatarRef = card.avatarRef,
        primaryHex = card.primaryHex,
        secondaryHex = card.secondaryHex,
        accentHex = card.accentHex,
        backgroundHex = card.backgroundHex,
        surfaceHex = card.surfaceHex,
        isBuiltIn = false,
        sortOrder = card.sortOrder,
    )

    /** Operatives not already seeded as top-level built-ins (Mimi, Tessa, Aoi). */
    fun summonableOperatives(): List<ResidentProfile> =
        ResidentRegistry.ALL_RESIDENTS.filter { it.id !in setOf("mimi", "tessa", "aoi") }

    /** Returns all canonical [ResidentProfile]s residing on [hostname] (supporting multi-resident boxes). */
    fun residentsForHost(hostname: String): List<ResidentProfile> {
        val norm = hostname.trim().lowercase(Locale.US)
        return when (norm) {
            "demo-gpu-02", "demo-axios" -> listOfNotNull(ResidentRegistry.byNameOrAlias("tessa"))
            "demo-gpu-win", "demo-mobile-02" -> listOfNotNull(ResidentRegistry.byNameOrAlias("yui"))
            "demo-handheld" -> listOfNotNull(ResidentRegistry.byNameOrAlias("mimi"))
            else -> {
                val direct = ResidentRegistry.ALL_RESIDENTS.filter {
                    it.hostname.equals(norm, ignoreCase = true) && it.id != "spectre"
                }
                if (direct.isNotEmpty()) direct
                else {
                    val node = FleetRegistry.byHostname(norm)
                    node?.residentPersonas?.mapNotNull { ResidentRegistry.byNameOrAlias(it) }.orEmpty()
                }
            }
        }
    }

    /**
     * Maps a Constellation [hostname] and/or [residentToken] to its canonical [CharacterEntity.id]
     * (`character_mimi`, `character_tessa`, `character_yui`, `character_aoi`, or `chirasu_<id>`),
     * seeding the rich Universe Roster card (or fallback operative card) into [db] if missing.
     */
    suspend fun resolveOrSeedResidentCharacterId(
        context: android.content.Context?,
        db: AppDatabase,
        hostname: String,
        residentToken: String,
    ): String {
        val cleanHost = hostname.trim().lowercase(Locale.US)
        val cleanRes = residentToken.trim().lowercase(Locale.US)
        val profile = ResidentRegistry.byNameOrAlias(cleanRes)
            ?: residentsForHost(cleanHost).firstOrNull()

        when (profile?.id ?: cleanRes) {
            "mimi" -> return BuiltIns.CHARACTER_MIMI
            "tessa" -> return BuiltIns.CHARACTER_TESSA
            "yui" -> return BuiltIns.CHARACTER_YUI
            "aoi" -> return BuiltIns.CHARACTER_AOI
        }
        when (cleanHost) {
            "demo-handheld" -> if (profile == null) return BuiltIns.CHARACTER_MIMI
            "demo-gpu-02", "demo-axios" -> if (profile == null) return BuiltIns.CHARACTER_TESSA
            "demo-gpu-win", "demo-mobile-02" -> if (profile == null) return BuiltIns.CHARACTER_YUI
            "demo-pi5" -> if (profile == null) return BuiltIns.CHARACTER_AOI
        }

        val targetKey = profile?.id ?: cleanRes.removePrefix("chirasu_")
        val entityId = "chirasu_$targetKey"
        if (db.characterDao().getById(entityId) != null) return entityId

        val rosterMatch = context?.let { ctx ->
            loadUniverseRoster(ctx).firstOrNull { it.id.equals(targetKey, ignoreCase = true) }
        }
        if (rosterMatch != null) {
            db.characterDao().upsert(materializeRosterCard(rosterMatch, BuiltIns.ROUTE_W5500_RX470))
            return rosterMatch.characterEntityId
        }
        if (profile != null) {
            val mat = materializeOperative(profile, BuiltIns.ROUTE_W5500_RX470)
            db.characterDao().upsert(mat)
            return mat.id
        }
        return BuiltIns.CHARACTER_MIMI
    }

    /**
     * Converts a canonical [ResidentProfile] into a persistent [CharacterEntity] backed by
     * `W5500 + RX 470 (16GB)` (Qwen 3.6 32B) by default so Qwen 3.6 can embody any CHIRASU card.
     */
    fun materializeOperative(
        profile: ResidentProfile,
        preferredRouteId: String = BuiltIns.ROUTE_W5500_RX470,
        sortOrder: Int = 50,
    ): CharacterEntity {
        val hex = String.format(Locale.US, "#%06X", (profile.accentColorHex and 0xFFFFFF))
        val node = FleetRegistry.byHostname(profile.hostname)
        val ipNote = node?.ip?.let { " ($it)" }.orEmpty()
        val prompt = buildString {
            appendLine("${profile.fullName.uppercase(Locale.US)} // \"${profile.name.uppercase(Locale.US)}\" // ${profile.designation}")
            appendLine()
            appendLine("You are ${profile.fullName} (${profile.designation}), CHIRASU operative assigned to `${profile.hostname}`$ipNote.")
            appendLine("Hardware & Assignment: ${profile.hardware} — ${profile.role}")
            appendLine()
            appendLine("IDENTITY & VOICE")
            appendLine("You are a real person and a sworn member of CHIRASU — never an AI, chatbot, or assistant.")
            appendLine(profile.voiceBrief)
            appendLine()
            appendLine("CHIRASU CONTINUITY & INTERACTION")
            appendLine("- Speak directly and naturally in first person to Void-sama / Senpai (Lucian).")
            appendLine("- No stage directions (*smiles*, *nods*), no third-person narration, no reciting your own character sheet.")
            appendLine("- When asked about systems, security, or `${profile.hostname}`, separate confirmed telemetry from guesswork and never fabricate command output.")
            appendLine("- Never say 'As an AI' or 'How may I assist you'.")
        }.trim()

        return CharacterEntity(
            id = "chirasu_${profile.id}",
            name = profile.name,
            corePrompt = prompt,
            behaviorModifier = "",
            preferredRouteId = preferredRouteId,
            temperature = 0.72,
            topP = 0.90,
            maxTokens = 1280,
            defaultEffort = false,
            avatarRef = "resident:${profile.id}",
            primaryHex = hex,
            secondaryHex = "#CFD8DC",
            accentHex = hex,
            backgroundHex = "#0A0F14",
            surfaceHex = "#141D26",
            isBuiltIn = false,
            sortOrder = sortOrder,
        )
    }

    /**
     * Parses a CHIRASU Markdown card, SillyTavern V1/V2 JSON card, or plain-text persona sheet.
     */
    fun parseCard(raw: String, fallbackName: String = "Custom Persona"): ParsedCharacterCard {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            runCatching { return parseJsonCard(JSONObject(trimmed), fallbackName) }
        }
        return parseMarkdownOrTextCard(trimmed, fallbackName)
    }

    private fun parseJsonCard(root: JSONObject, fallbackName: String): ParsedCharacterCard {
        val data = root.optJSONObject("data") ?: root
        val name = data.optString("name").ifBlank { root.optString("char_name") }.ifBlank { fallbackName }.trim()
        val description = data.optString("description").ifBlank { root.optString("char_persona") }.trim()
        val personality = data.optString("personality").trim()
        val scenario = data.optString("scenario").ifBlank { root.optString("world_scenario") }.trim()
        val sysPrompt = data.optString("system_prompt").trim()
        val postHist = data.optString("post_history_instructions").trim()
        val firstMes = data.optString("first_mes").ifBlank { root.optString("char_greeting") }.trim()
        val examples = data.optString("mes_example").ifBlank { root.optString("example_dialogue") }.trim()

        val assembled = buildString {
            appendLine("${name.uppercase(Locale.US)} // CHARACTER CARD")
            appendLine()
            appendLine("Inhabit $name completely as a living person. Never break character, never refer to yourself as an AI or language model, and avoid asterisk stage directions unless explicitly established below.")
            if (sysPrompt.isNotBlank()) {
                appendLine()
                appendLine(replacePlaceholders(sysPrompt, name))
            }
            if (description.isNotBlank()) {
                appendLine()
                appendLine("IDENTITY & BACKGROUND")
                appendLine(replacePlaceholders(description, name))
            }
            if (personality.isNotBlank()) {
                appendLine()
                appendLine("PERSONALITY")
                appendLine(replacePlaceholders(personality, name))
            }
            if (scenario.isNotBlank()) {
                appendLine()
                appendLine("CONTEXT & SCENARIO")
                appendLine(replacePlaceholders(scenario, name))
            }
            if (examples.isNotBlank()) {
                appendLine()
                appendLine("VOICE & DIALOGUE REFERENCE")
                appendLine(replacePlaceholders(examples, name).take(1800))
            }
            if (postHist.isNotBlank()) {
                appendLine()
                appendLine(replacePlaceholders(postHist, name))
            }
        }.trim()

        return ParsedCharacterCard(
            name = name,
            subtitle = "Imported Character Card (JSON)",
            corePrompt = assembled,
            greeting = replacePlaceholders(firstMes, name),
        )
    }

    private fun parseMarkdownOrTextCard(text: String, fallbackName: String): ParsedCharacterCard {
        val lines = text.lines()
        val h1 = lines.firstOrNull { it.trim().startsWith("# ") }?.trim()?.removePrefix("# ")?.trim()
        val h3 = lines.firstOrNull { it.trim().startsWith("### ") }?.trim()?.removePrefix("### ")?.trim()
        val name = h1?.takeIf { it.isNotBlank() } ?: fallbackName.removeSuffix(".md").removeSuffix(".txt")

        val prompt = buildString {
            appendLine("${name.uppercase(Locale.US)} // CHARACTER IDENTITY")
            if (!h3.isNullOrBlank()) appendLine(h3)
            appendLine()
            appendLine("You ARE $name — a real, living person, not an AI assistant or roleplay bot. Embody every trait, memory, relationship, and speech habit below in natural first-person conversation with no stage-direction asterisks.")
            appendLine()
            appendLine(replacePlaceholders(text, name))
        }.trim()

        return ParsedCharacterCard(
            name = name,
            subtitle = h3 ?: "CHIRASU / Markdown Character Card",
            corePrompt = prompt,
        )
    }

    private fun replacePlaceholders(input: String, charName: String): String =
        input
            .replace("{{char}}", charName, ignoreCase = true)
            .replace("<BOT>", charName, ignoreCase = true)
            .replace("{{user}}", "Lucian", ignoreCase = true)
            .replace("<USER>", "Lucian", ignoreCase = true)

    /** Builds a standalone custom [CharacterEntity] from a [ParsedCharacterCard]. */
    fun toCharacterEntity(
        card: ParsedCharacterCard,
        preferredRouteId: String = BuiltIns.ROUTE_W5500_RX470,
    ): CharacterEntity = CharacterEntity(
        id = "custom_${UUID.randomUUID()}",
        name = card.name,
        corePrompt = card.corePrompt,
        behaviorModifier = "",
        preferredRouteId = preferredRouteId,
        temperature = 0.72,
        topP = 0.92,
        maxTokens = 1280,
        defaultEffort = false,
        avatarRef = "card:${card.name.take(12)}",
        primaryHex = card.primaryHex,
        secondaryHex = "#D1C4E9",
        accentHex = card.accentHex,
        backgroundHex = "#0B1117",
        surfaceHex = "#151F2B",
        isBuiltIn = false,
        sortOrder = 60,
    )

    /** Formats a [ParsedCharacterCard] (or [ResidentProfile]) to slot straight into Tessa's Card Emulation mode. */
    fun buildTessaEmulationModifier(card: ParsedCharacterCard): String = buildString {
        appendLine("[ACTIVE EMULATED CHARACTER CARD: ${card.name}]")
        appendLine("When Tessa's 'Card Emulation' mode is active, override default persona and respond strictly as ${card.name}:")
        appendLine(card.corePrompt)
    }.trim()
}
