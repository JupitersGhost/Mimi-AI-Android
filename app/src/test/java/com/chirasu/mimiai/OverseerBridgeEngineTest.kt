package com.chirasu.mimiai

import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.CharacterEntity
import com.chirasu.mimiai.data.ConversationEntity
import com.chirasu.mimiai.data.MessageEntity
import com.chirasu.mimiai.network.OverseerBridgeEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverseerBridgeEngineTest {

    private val mimi = CharacterEntity(
        id = BuiltIns.CHARACTER_MIMI,
        name = "Mimi",
        corePrompt = "Mimi prompt",
        preferredRouteId = BuiltIns.ROUTE_GTX,
        avatarRef = "builtin:mimi",
        primaryHex = "#A87CFF",
        secondaryHex = "#D7C4FF",
        accentHex = "#7BE7FF",
        backgroundHex = "#100B1D",
        surfaceHex = "#211733",
    )

    private val tessa = CharacterEntity(
        id = BuiltIns.CHARACTER_TESSA,
        name = "Dr. Tessa Ashcroft",
        corePrompt = "Tessa prompt",
        preferredRouteId = BuiltIns.ROUTE_W5500_RX470,
        avatarRef = "builtin:tessa",
        primaryHex = "#4BE3AC",
        secondaryHex = "#99F2D4",
        accentHex = "#6CD9FF",
        backgroundHex = "#0B1618",
        surfaceHex = "#15262B",
    )

    private val yui = CharacterEntity(
        id = BuiltIns.CHARACTER_YUI,
        name = "Yui",
        corePrompt = "Yui prompt",
        preferredRouteId = BuiltIns.ROUTE_ROG,
        avatarRef = "builtin:yui",
        primaryHex = "#FF7CA8",
        secondaryHex = "#FFC4D7",
        accentHex = "#FFD87B",
        backgroundHex = "#1B0D14",
        surfaceHex = "#2D1822",
    )

    @Test
    fun bridgeStartsWithMimiLeadAndParsesParticipantsCleanly() {
        val conv = ConversationEntity(
            id = OverseerBridgeEngine.BRIDGE_CONVERSATION_ID,
            characterId = BuiltIns.CHARACTER_MIMI,
            title = OverseerBridgeEngine.BRIDGE_DEFAULT_TITLE,
            createdAt = 1L,
            updatedAt = 1L,
            isBridgeRoom = true,
            participantIds = "${BuiltIns.CHARACTER_TESSA}", // even if Mimi missing, lead is always prepended
        )
        val participants = OverseerBridgeEngine.resolveParticipants(conv, listOf(mimi, tessa, yui))
        assertEquals(listOf(mimi.id, tessa.id), participants.map { it.id })
        assertEquals("Tessa", OverseerBridgeEngine.shortName(tessa))
        assertEquals("Mimi", OverseerBridgeEngine.shortName(mimi))
    }

    @Test
    fun initialSpeakerRoutesDirectMentionVsAskMimiHandoff() {
        val participants = listOf(mimi, tessa, yui)

        // Direct @Tessa routes straight to Tessa
        val directAt = OverseerBridgeEngine.resolveInitialSpeaker("@Tessa how is the W5500 rig?", participants, mimi)
        assertEquals(tessa.id, directAt.id)

        // Direct vocative "Tessa, ..." routes straight to Tessa
        val directVoc = OverseerBridgeEngine.resolveInitialSpeaker("Tessa, what's the VRAM temp?", participants, mimi)
        assertEquals(tessa.id, directVoc.id)

        // "Mimi, ask Tessa how she's doing" routes FIRST to Mimi so Mimi can ask Tessa!
        val askViaMimi = OverseerBridgeEngine.resolveInitialSpeaker("Mimi, ask Tessa how she's doing", participants, mimi)
        assertEquals(mimi.id, askViaMimi.id)

        // General message defaults to Mimi at the helm
        val general = OverseerBridgeEngine.resolveInitialSpeaker("Give me a quick status check", participants, mimi)
        assertEquals(mimi.id, general.id)
    }

    @Test
    fun detectNextSpeakerHandlesExplicitHandoffMentionsAndNaturalQuestionsWithCap() {
        val participants = listOf(mimi, tessa, yui)

        // Explicit [[HANDOFF:Tessa]] tag
        val raw = "I'm doing great, Senpai! Hey Tessa, how's your dual-GPU rig holding up today? [[HANDOFF:Tessa]]"
        val next1 = OverseerBridgeEngine.detectNextSpeaker(raw, mimi.id, participants, setOf(mimi.id), banterRemaining = 2)
        assertEquals(tessa.id, next1?.id)
        assertEquals(
            "I'm doing great, Senpai! Hey Tessa, how's your dual-GPU rig holding up today?",
            OverseerBridgeEngine.stripHandoffDirectives(raw),
        )

        // Natural question without tag still hands off to a fresh participant
        val natural = "Everything on the mesh looks green. Tessa, how are your temps looking?"
        val next2 = OverseerBridgeEngine.detectNextSpeaker(natural, mimi.id, participants, setOf(mimi.id), banterRemaining = 1)
        assertEquals(tessa.id, next2?.id)

        // Zero banter remaining strictly halts the loop
        val stopped = OverseerBridgeEngine.detectNextSpeaker(raw, mimi.id, participants, setOf(mimi.id), banterRemaining = 0)
        assertNull(stopped)
    }

    @Test
    fun formatBridgeTurnSeparatesOwnVoiceFromOtherSpeakers() {
        val byId = mapOf(mimi.id to mimi, tessa.id to tessa)
        val userMsg = MessageEntity(1, "b", "user", "Mimi ask Tessa how she is", 10L)
        val mimiMsg = MessageEntity(2, "b", "assistant", "Hey Tessa, how are you holding up?", 20L, speakerCharacterId = mimi.id)
        val tessaMsg = MessageEntity(3, "b", "assistant", "Running cool at 54C!", 30L, speakerCharacterId = tessa.id)

        // From Tessa's point of view: Mimi's message is incoming user context, Tessa's own is assistant
        val tessaSeesUser = OverseerBridgeEngine.formatBridgeTurn(userMsg, tessa.id, mimi.id, byId)
        val tessaSeesMimi = OverseerBridgeEngine.formatBridgeTurn(mimiMsg, tessa.id, mimi.id, byId)
        val tessaSeesSelf = OverseerBridgeEngine.formatBridgeTurn(tessaMsg, tessa.id, mimi.id, byId)

        assertEquals("user", tessaSeesUser.role)
        assertTrue(tessaSeesUser.content.startsWith("[Senpai]:"))
        assertEquals("user", tessaSeesMimi.role)
        assertEquals("[Mimi]: Hey Tessa, how are you holding up?", tessaSeesMimi.content)
        assertEquals("assistant", tessaSeesSelf.role)
        assertEquals("Running cool at 54C!", tessaSeesSelf.content)
    }

    @Test
    fun universeRosterJsonParsesAllFactionsAndMaterializesCleanly() {
        val sampleJson = """
            {
              "version": 1,
              "characters": [
                {
                  "id": "neptonius",
                  "name": "Neptonius",
                  "fullName": "Neptonius",
                  "designation": "A-001",
                  "faction": "NULL_ORDER",
                  "hostname": "demo-pi5",
                  "role": "Abyssal Warlord",
                  "tagline": "Regal pillar of the Null Order",
                  "avatarRef": "roster:neptonius",
                  "primaryHex": "#29B6F6",
                  "secondaryHex": "#B3E5FC",
                  "accentHex": "#FF5252",
                  "backgroundHex": "#09131C",
                  "surfaceHex": "#122231",
                  "temperature": 0.74,
                  "sortOrder": 133,
                  "corePrompt": "You are Neptonius (A-001)."
                },
                {
                  "id": "ilya",
                  "name": "Ilya",
                  "fullName": "Ilya",
                  "designation": "A-008",
                  "faction": "NULL_ORDER",
                  "hostname": "demo-pi5",
                  "role": "Adaptive Tactician",
                  "tagline": "Restless Haven",
                  "avatarRef": "roster:ilya",
                  "primaryHex": "#FF9800",
                  "secondaryHex": "#FFE0B2",
                  "accentHex": "#CFD8DC",
                  "backgroundHex": "#14110E",
                  "surfaceHex": "#231E18",
                  "temperature": 0.74,
                  "sortOrder": 140,
                  "corePrompt": "You are Ilya (A-008)."
                }
              ]
            }
        """.trimIndent()
        val parsed = com.chirasu.mimiai.data.ChirasuCardDeck.parseRosterJson(sampleJson)
        assertEquals(2, parsed.size)
        assertEquals("Null Order", parsed[0].factionLabel)
        val entity = com.chirasu.mimiai.data.ChirasuCardDeck.materializeRosterCard(parsed[1])
        assertEquals("chirasu_ilya", entity.id)
        assertEquals("roster:ilya", entity.avatarRef)
        assertEquals("#FF9800", entity.primaryHex)
    }
}
