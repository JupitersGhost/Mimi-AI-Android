package com.chirasu.mimiai

import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.MemoryDeduplicator
import com.chirasu.mimiai.network.FleetOverseer2
import com.chirasu.mimiai.network.HealthResult
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.SmartRouteSelector
import com.chirasu.mimiai.rag.KnowledgeVaultEngine
import com.chirasu.mimiai.ui.components.splitFences
import com.chirasu.mimiai.util.StreamingTtsBuffer
import com.chirasu.mimiai.worker.FleetWatchdogWorker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MimiUpgradeFeaturesTest {

    // ---- 1. SmartRouteSelector ----

    @Test
    fun smartRoute_heavyCodePrompt_selectsGtx1080Ti() {
        val statuses = mapOf(
            BuiltIns.ROUTE_GTX to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_RX640 to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_ROG to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_LOCAL_GGUF to RouteMonitor.Status.ONLINE,
        )
        val decision = SmartRouteSelector.selectBestRoute(
            prompt = "Please refactor this Kotlin systemd service and debug the WireGuard stacktrace.",
            effortRequested = false,
            routes = BuiltIns.routes,
            statuses = statuses,
        )
        assertNotNull(decision)
        assertEquals(BuiltIns.ROUTE_GTX, decision!!.route.id)
        assertEquals(SmartRouteSelector.Tier.HEAVY, decision.tier)
    }

    @Test
    fun smartRoute_heavyPrompt_failsOverToRx640WhenGtxOffline() {
        val statuses = mapOf(
            BuiltIns.ROUTE_GTX to RouteMonitor.Status.OFFLINE,
            BuiltIns.ROUTE_RX640 to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_ROG to RouteMonitor.Status.ONLINE,
        )
        val decision = SmartRouteSelector.selectBestRoute(
            prompt = "Explain post-quantum ML-KEM-1024 key encapsulation step by step.",
            effortRequested = true,
            routes = BuiltIns.routes,
            statuses = statuses,
        )
        assertNotNull(decision)
        assertEquals(BuiltIns.ROUTE_RX640, decision!!.route.id)
        assertEquals(SmartRouteSelector.Tier.HEAVY, decision.tier)
    }

    @Test
    fun smartRoute_shortPrompt_prefersLowestLatencyFastNode() {
        val statuses = mapOf(
            BuiltIns.ROUTE_GTX to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_ROG to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_RX640 to RouteMonitor.Status.ONLINE,
        )
        val details = mapOf(
            BuiltIns.ROUTE_GTX to HealthResult(true, latencyMs = 120L),
            BuiltIns.ROUTE_ROG to HealthResult(true, latencyMs = 28L),
            BuiltIns.ROUTE_RX640 to HealthResult(true, latencyMs = 65L),
        )
        val decision = SmartRouteSelector.selectBestRoute(
            prompt = "Hey Mimi!",
            effortRequested = false,
            routes = BuiltIns.routes,
            statuses = statuses,
            details = details,
        )
        assertNotNull(decision)
        assertEquals(BuiltIns.ROUTE_ROG, decision!!.route.id)
        assertEquals(SmartRouteSelector.Tier.FAST, decision.tier)
    }

    @Test
    fun smartRoute_offGrid_fallsBackToLocalGguf() {
        val statuses = mapOf(
            BuiltIns.ROUTE_GTX to RouteMonitor.Status.OFFLINE,
            BuiltIns.ROUTE_RX640 to RouteMonitor.Status.OFFLINE,
            BuiltIns.ROUTE_ROG to RouteMonitor.Status.OFFLINE,
            BuiltIns.ROUTE_RPI to RouteMonitor.Status.OFFLINE,
            BuiltIns.ROUTE_LOCAL_GGUF to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_ONBOARD to RouteMonitor.Status.ONLINE,
        )
        val decision = SmartRouteSelector.selectBestRoute(
            prompt = "Write a quick python script",
            effortRequested = false,
            routes = BuiltIns.routes,
            statuses = statuses,
            hasLocalGgufModel = true,
        )
        assertNotNull(decision)
        assertEquals(BuiltIns.ROUTE_LOCAL_GGUF, decision!!.route.id)
        assertEquals(SmartRouteSelector.Tier.OFFGRID, decision.tier)
    }

    @Test
    fun smartRoute_neverReturnsMetaRoute() {
        val statuses = mapOf(
            BuiltIns.ROUTE_SMART_AUTO to RouteMonitor.Status.ONLINE,
            "route_auto_moe" to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_ONBOARD to RouteMonitor.Status.ONLINE,
        )
        val decision = SmartRouteSelector.selectBestRoute(
            prompt = "Hello",
            effortRequested = false,
            routes = BuiltIns.routes,
            statuses = statuses,
        )
        assertNotNull(decision)
        assertTrue(decision!!.route.backendType != "AUTO" && decision.route.backendType != "SMART_AUTO")
    }

    @Test
    fun telemetryJson_recordsAllMetricsCleanly() {
        val raw = SmartRouteSelector.buildTelemetryJson(
            routeName = "1080 Ti (GPU)",
            routeId = BuiltIns.ROUTE_GTX,
            model = "qwen3-14b",
            ttftMs = 300L,
            durationMs = 2300L,
            promptTokens = 450,
            completionTokens = 100,
            contextWindow = 16384,
            transport = "WireGuard + PQC Hybrid",
            autoTier = "Deep Compute",
            autoReason = "Technical task detected",
            failedOver = false,
            pinnedDocsCount = 2,
        )
        val json = JSONObject(raw)
        assertEquals("1080 Ti (GPU)", json.getString("routeName"))
        assertEquals(300L, json.getLong("ttftMs"))
        assertEquals(50.0, json.getDouble("tokPerSec"), 0.5)
        assertEquals(16384, json.getInt("contextWindow"))
        assertEquals(2, json.getInt("pinnedDocsCount"))
        assertEquals("Deep Compute", json.getString("autoTier"))
    }

    // ---- 2. StreamingTtsBuffer ----

    @Test
    fun streamingTts_doesNotSplitOnIpAddressesOrDecimalsOrAbbreviations() {
        val text = "Dr. Mimi checked node 100.64.99.24 at load 3.14 today. Everything looks great! "
        val sanitized = StreamingTtsBuffer.sanitizeForSpeech(text, isStreaming = true)

        val first = StreamingTtsBuffer.extractNextChunk(sanitized, 0, isStreaming = true)
        assertNotNull(first)
        assertEquals("Dr. Mimi checked node 100.64.99.24 at load 3.14 today.", first!!.spokenChunk)

        val second = StreamingTtsBuffer.extractNextChunk(sanitized, first.nextOffset, isStreaming = true)
        assertNotNull(second)
        assertEquals("Everything looks great!", second!!.spokenChunk)
    }

    @Test
    fun streamingTts_omitsCodeBlocksAndHoldsUnclosedFenceWhileStreaming() {
        val partial = "Here is the command.\n```bash\nsudo systemctl restart llama-server"
        val sanitizedStreaming = StreamingTtsBuffer.sanitizeForSpeech(partial, isStreaming = true)
        assertFalse(sanitizedStreaming.contains("systemctl"))

        val first = StreamingTtsBuffer.extractNextChunk(sanitizedStreaming, 0, isStreaming = true)
        assertNotNull(first)
        assertEquals("Here is the command.", first!!.spokenChunk)
        assertNull(StreamingTtsBuffer.extractNextChunk(sanitizedStreaming, first.nextOffset, isStreaming = true))
    }

    // ---- 3. MemoryDeduplicator ----

    @Test
    fun memoryDeduplicator_detectsNearDuplicatesAndKeepsDistinctFacts() {
        val existing = listOf(
            "User runs Headscale on zenith.chirasu.com with a 27-node Linux constellation.",
            "User's main phone is a Galaxy S25 Ultra.",
        )
        assertTrue(
            MemoryDeduplicator.isNearDuplicate(
                "User runs Headscale at zenith.chirasu.com with a 27-node Linux constellation",
                existing,
            )
        )
        assertFalse(
            MemoryDeduplicator.isNearDuplicate(
                "User prefers dark cyberpunk themes with cyan accents.",
                existing,
            )
        )
    }

    // ---- 4. FleetWatchdogWorker.diffNodeStates ----

    @Test
    fun fleetWatchdog_firstRunIsSilentBaseline_thenDetectsTransitions() {
        val firstRun = mapOf("demo-lab" to true, "demo-pi5" to true, "demo-nexus" to false)
        val baseline = FleetWatchdogWorker.diffNodeStates(emptyMap(), firstRun)
        assertTrue(baseline.isBaseline)
        assertTrue(baseline.wentOffline.isEmpty())
        assertTrue(baseline.cameOnline.isEmpty())

        val secondRun = mapOf("demo-lab" to false, "demo-pi5" to true, "demo-nexus" to true)
        val diff = FleetWatchdogWorker.diffNodeStates(firstRun, secondRun)
        assertFalse(diff.isBaseline)
        assertEquals(listOf("demo-lab"), diff.wentOffline)
        assertEquals(listOf("demo-nexus"), diff.cameOnline)
    }

    // ---- 5. FleetOverseer2.parseDeepVitals ----

    @Test
    fun fleetOverseer2_parsesNvidiaGpuAndServices() {
        val node = FleetNode("demo-lab", "100.64.99.7", "Linux", listOf("Ayatoki"), "ayatoki")
        val sampleOut = """
            ===GPU===
            NV|NVIDIA GeForce GTX 1080 Ti, 42, 7420, 11264, 61
            ===TEMP===
            53200
            ===SVC===
            SVC|llama-server|active
            SVC|ollama|active
            SVC|caddy|failed
        """.trimIndent()

        val vitals = FleetOverseer2.parseDeepVitals(node, sampleOut)
        assertTrue(vitals.isOnline)
        assertEquals(53, vitals.cpuTempC)
        assertEquals(1, vitals.gpus.size)
        assertEquals("NVIDIA GeForce GTX 1080 Ti", vitals.gpus.first().name)
        assertEquals(7420, vitals.gpus.first().vramUsedMb)
        assertEquals(61, vitals.gpus.first().tempC)
        assertEquals(3, vitals.services.size)
        assertTrue(vitals.services.first { it.name == "llama-server" }.isHealthy)
        assertFalse(vitals.services.first { it.name == "caddy" }.isHealthy)
    }

    // ---- 6. KnowledgeVaultEngine RAG 2.0 ZIP extraction ----

    @Test
    fun knowledgeVault_extractZipTextConfigs_readsConfigsAndSkipsBinaries() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("deploy/docker-compose.yaml"))
            zos.write("services:\n  headscale:\n    image: headscale/headscale\n".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("scripts/restart.sh"))
            zos.write("#!/bin/sh\nsystemctl restart ollama\n".toByteArray())
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("assets/logo.png"))
            zos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01))
            zos.closeEntry()
        }
        val extracted = KnowledgeVaultEngine.extractZipTextConfigs(baos.toByteArray())
        assertTrue(extracted.contains("docker-compose.yaml"))
        assertTrue(extracted.contains("headscale/headscale"))
        assertTrue(extracted.contains("restart.sh"))
        assertFalse(extracted.contains("logo.png"))
    }

    // ---- 7. Markdown code fence parser ----

    @Test
    fun markdownSplitFences_extractsLanguageAndCodeBody() {
        val md = "Run this:\n```bash\nuptime\nfree -h\n```\nDone."
        val segments = splitFences(md)
        assertEquals(3, segments.size)
        assertFalse(segments[0].code)
        assertTrue(segments[1].code)
        assertEquals("bash", segments[1].language)
        assertEquals("uptime\nfree -h", segments[1].text)
        assertFalse(segments[2].code)
    }
}
