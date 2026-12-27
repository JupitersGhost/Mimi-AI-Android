package com.chirasu.mimiai

import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.ChirasuCardDeck
import com.chirasu.mimiai.network.LanNeuralTtsClient
import com.chirasu.mimiai.network.OverseerRollCallEngine
import com.chirasu.mimiai.util.CharacterVoiceRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RollCallVoiceAndBridgeLinkTest {

    @Test
    fun characterVoiceRegistryAssignsDistinctVoicesAcross53Characters() {
        assertTrue(CharacterVoiceRegistry.allProfilesCount() >= 53)

        val mimi = CharacterVoiceRegistry.profileFor(BuiltIns.CHARACTER_MIMI)
        val tessa = CharacterVoiceRegistry.profileFor(BuiltIns.CHARACTER_TESSA)
        val rena = CharacterVoiceRegistry.profileFor("chirasu_rena")
        val goro = CharacterVoiceRegistry.profileFor("chirasu_goro")
        val neptonius = CharacterVoiceRegistry.profileFor("chirasu_neptonius")
        val sterling = CharacterVoiceRegistry.profileFor("chirasu_sterling")

        assertFalse(mimi.preferMale)
        assertEquals("GB", tessa.preferredCountry)
        assertEquals("bf_emma", tessa.lanVoice)
        assertTrue(tessa.speechRate > mimi.speechRate)

        assertTrue(rena.pitch < mimi.pitch)
        assertTrue(rena.speechRate < mimi.speechRate)

        assertTrue(goro.preferMale)
        assertTrue(goro.pitch < 0.86f)
        assertEquals("Fenrir", goro.geminiVoice)

        assertTrue(neptonius.preferMale)
        assertTrue(neptonius.pitch < goro.pitch)
        assertTrue(sterling.preferMale)
        assertEquals("GB", sterling.preferredCountry)

        // Custom unknown OCs still get deterministic valid bounds
        val custom = CharacterVoiceRegistry.profileFor("custom_oc_alpha")
        assertTrue(custom.pitch in 0.80f..1.20f)
        assertTrue(custom.speechRate in 0.85f..1.15f)
    }

    @Test
    fun lanNeuralTtsResolvesEndpointsAndAudioMagicBytes() {
        assertNull(LanNeuralTtsClient.resolveEndpoint(""))
        assertNull(LanNeuralTtsClient.resolveEndpoint("100.64.99.26:8880"))
        assertEquals(
            "http://100.64.99.26:8880/v1/audio/speech",
            LanNeuralTtsClient.resolveEndpoint("http://100.64.99.26:8880/"),
        )
        assertEquals(
            "http://100.64.99.26:8880/v1/audio/speech",
            LanNeuralTtsClient.resolveEndpoint("http://100.64.99.26:8880/v1"),
        )
        assertEquals(
            "http://100.64.99.26:8880/v1/audio/speech",
            LanNeuralTtsClient.resolveEndpoint("http://100.64.99.26:8880/v1/audio/speech"),
        )

        val wavHeader = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 0, 0)
        val mp3Header = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0)
        val oggHeader = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte(), 0)
        assertEquals(".wav", LanNeuralTtsClient.detectAudioExtension(wavHeader))
        assertEquals(".mp3", LanNeuralTtsClient.detectAudioExtension(mp3Header))
        assertEquals(".ogg", LanNeuralTtsClient.detectAudioExtension(oggHeader))
    }

    @Test
    fun constellationMultiResidentHostResolutionReturnsAllOperativesOnBox() {
        val makura = ChirasuCardDeck.residentsForHost("demo-exit-01").map { it.id }
        assertTrue("shiori" in makura && "astore" in makura && "resonara" in makura)
        assertFalse("spectre" in makura) // hidden internal observer filtered out from UI chips

        val lab = ChirasuCardDeck.residentsForHost("demo-lab").map { it.id }
        assertTrue("ayatoki" in lab && "sayuri" in lab && "cipher" in lab && "echo" in lab && "aura" in lab)

        val blade = ChirasuCardDeck.residentsForHost("demo-ops-01").map { it.id }
        assertEquals(listOf("yomi", "karin"), blade)

        assertEquals(listOf("tessa"), ChirasuCardDeck.residentsForHost("demo-gpu-02").map { it.id })
        assertEquals(listOf("mimi"), ChirasuCardDeck.residentsForHost("demo-handheld").map { it.id })
    }

    @Test
    fun overseerRollCallProtectsdemo-headscaleAndPrioritizesAnomaliesAndPresentCompanions() {
        // meshadmin@demo-headscale (1 GB La Frite Headscale runner) must NEVER be SSH-probed during Roll Call
        assertFalse(OverseerRollCallEngine.isSshVitalsAllowed("demo-headscale"))
        assertFalse(OverseerRollCallEngine.isSshVitalsAllowed("demo-headscale"))
        assertTrue(OverseerRollCallEngine.isSshVitalsAllowed("demo-bastion"))
        assertTrue(OverseerRollCallEngine.isSshVitalsAllowed("demo-edge-02"))

        val cands = listOf(
            OverseerRollCallEngine.NodeRollCallCandidate(
                hostname = "demo-headscale", ip = "100.64.99.1", residentId = "frita",
                residentName = "Frita", designation = "O1-004", online = true, latencyMs = 9,
            ),
            OverseerRollCallEngine.NodeRollCallCandidate(
                hostname = "demo-bastion", ip = "100.64.99.8", residentId = "kagura",
                residentName = "Kagura", designation = "O1-026", online = true, latencyMs = 11, isPqc = true,
            ),
            OverseerRollCallEngine.NodeRollCallCandidate(
                hostname = "demo-defense", ip = "100.64.99.11", residentId = "mashu",
                residentName = "Mashu", designation = "O1-008", online = false, latencyMs = 0, // OFFLINE ALERT!
            ),
        )

        val picked = OverseerRollCallEngine.selectSpotlightOperatives(
            candidates = cands,
            tessaGpuOnline = true,
            presentCharacterIds = listOf(BuiltIns.CHARACTER_MIMI, "chirasu_rika"),
            maxCount = 2,
        )
        // Offline alert node (mashu) wins #1, and already-present Bridge companion (rika) wins #2
        assertEquals(listOf("mashu", "rika"), picked)

        val jsonStr = OverseerRollCallEngine.buildRollCallFleetJson(
            candidates = cands,
            aiRoutesSummary = "W5500 + RX 470 (16GB): ONLINE",
            handoffNames = listOf("Mashu", "Rika"),
        )
        val parsed = JSONObject(jsonStr)
        assertTrue(parsed.getBoolean("sitrep"))
        assertTrue(parsed.getBoolean("bridgeRollCall"))
        assertFalse(parsed.getBoolean("pending"))
        assertEquals(3, parsed.getInt("totalNodes"))
        assertEquals(2, parsed.getInt("onlineCount"))
        assertEquals(1, parsed.getInt("offlineCount"))
        assertEquals("Mashu -> Rika", parsed.getString("handoffChain"))
        assertEquals(1, parsed.getJSONArray("alerts").length())
    }
}
