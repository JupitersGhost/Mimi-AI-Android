package com.chirasu.mimiai

import com.chirasu.mimiai.agent.AutonomousSreEngine
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.ChirasuCardDeck
import com.chirasu.mimiai.data.ResidentRegistry
import com.chirasu.mimiai.network.AiClusterOrchestrator
import com.chirasu.mimiai.network.ChirasuWarRoom
import com.chirasu.mimiai.network.CollectorStreamClient
import com.chirasu.mimiai.network.FleetPowerAndHardwareBus
import com.chirasu.mimiai.network.HeadscaleController
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.SmartRouteSelector
import com.chirasu.mimiai.network.UniversalNodeController
import com.chirasu.mimiai.rag.FleetConfigRagIndexer
import com.chirasu.mimiai.util.BackupManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FurtherBeyondFleetAndTessaTest {

    @Test
    fun tessaAndDualGpuQwen36RouteAreConfiguredNextToMimi() {
        val route = BuiltIns.routes.find { it.id == BuiltIns.ROUTE_W5500_RX470 }
        assertNotNull(route)
        assertEquals("W5500 + RX 470 (16GB)", route!!.displayName)
        assertEquals("100.64.99.26", route.host)
        assertEquals(8080, route.port)
        assertEquals("LLAMA_CPP", route.backendType)
        assertTrue(route.model.contains("Qwen3.6-32B"))

        val mimi = BuiltIns.characters.find { it.id == BuiltIns.CHARACTER_MIMI }!!
        val tessa = BuiltIns.characters.find { it.id == BuiltIns.CHARACTER_TESSA }
        assertNotNull(tessa)
        assertEquals(0, mimi.sortOrder)
        assertEquals(1, tessa!!.sortOrder) // Right next to Mimi
        assertEquals(BuiltIns.ROUTE_W5500_RX470, tessa.preferredRouteId)
        assertEquals("res:tessa_avatar", tessa.avatarRef)
        assertTrue(tessa.corePrompt.contains("O1-030"))
        assertTrue(tessa.corePrompt.contains("Question everything. Measure what answers."))
        assertTrue(tessa.corePrompt.contains("Not enough certainty. Hand it here."))

        val modes = BuiltIns.modes.filter { it.characterId == BuiltIns.CHARACTER_TESSA }
        assertEquals(3, modes.size)
        assertNotNull(BuiltIns.defaultCorePrompt(BuiltIns.CHARACTER_TESSA))
        assertNotNull(BuiltIns.defaultOverlay(BuiltIns.MODE_TESSA_LOCKIN))
        assertNotNull(BuiltIns.defaultOverlay(BuiltIns.MODE_TESSA_CHAMELEON))
    }

    @Test
    fun smartRouteSelectorPrefersDualGpuQwen36ForHeavyTasks() {
        val statuses = BuiltIns.routes.associate { it.id to RouteMonitor.Status.ONLINE }
        val decision = SmartRouteSelector.selectBestRoute(
            prompt = "Architect a post-quantum ml-kem Headscale mesh refactor in Kotlin",
            effortRequested = true,
            routes = BuiltIns.routes,
            statuses = statuses,
        )
        assertNotNull(decision)
        assertEquals(BuiltIns.ROUTE_W5500_RX470, decision!!.route.id)
    }

    @Test
    fun chirasuCardDeckMaterializesOperativesAndParsesMarkdownAndJsonCards() {
        val ayatoki = ResidentRegistry.byNameOrAlias("ayatoki")
        assertNotNull(ayatoki)
        val entity = ChirasuCardDeck.materializeOperative(ayatoki!!)
        assertEquals("chirasu_ayatoki", entity.id)
        assertEquals("resident:ayatoki", entity.avatarRef)
        assertEquals(BuiltIns.ROUTE_W5500_RX470, entity.preferredRouteId)

        val mdParsed = ChirasuCardDeck.parseCard("# Dr. Tessa Ashcroft\n### CHIRASU O1-030\nHello {{user}}, I am {{char}}.")
        assertEquals("Dr. Tessa Ashcroft", mdParsed.name)
        assertTrue(mdParsed.corePrompt.contains("Lucian"))

        val jsonCard = """{"data":{"name":"Mashu","description":"{{char}} protects {{user}}'s blue team.","personality":"Warm sentinel"}}"""
        val jsonParsed = ChirasuCardDeck.parseCard(jsonCard)
        assertEquals("Mashu", jsonParsed.name)
        assertTrue(jsonParsed.corePrompt.contains("Mashu protects Lucian's blue team."))
        assertTrue(ChirasuCardDeck.buildTessaEmulationModifier(jsonParsed).contains("[ACTIVE EMULATED CHARACTER CARD: Mashu]"))
    }

    @Test
    fun closedLoopSreParsesDirectivesAndClassifiesRiskTiers() {
        val raw = "Ollama crashed.\n[[PROPOSE_PLAN:demo-lab|Restart Ollama|sudo systemctl restart ollama|systemctl is-active ollama]]"
        val plans = AutonomousSreEngine.parsePlanDirectives(raw)
        assertEquals(1, plans.size)
        assertEquals("demo-lab", plans.first().hostname)
        assertEquals("Restart Ollama", plans.first().title)
        assertEquals(AutonomousSreEngine.RISK_TIER0_AUTO, AutonomousSreEngine.classifyRiskTier(plans.first().command))
        assertEquals(AutonomousSreEngine.RISK_TIER2_DESTRUCTIVE, AutonomousSreEngine.classifyRiskTier("sudo reboot"))
        assertEquals(AutonomousSreEngine.RISK_BLOCKED, AutonomousSreEngine.classifyRiskTier("rm -rf /"))
        assertFalse(AutonomousSreEngine.stripPlanDirectives(raw).contains("PROPOSE_PLAN"))
        assertTrue(AutonomousSreEngine.buildPillar0OptimizationGuide().contains("--cache-type-k q8_0"))
    }

    @Test
    fun collector2SseParserReadsNodesAiEndpointsAndDeepVitals() {
        val pair = CollectorStreamClient.deriveEndpoints("http://100.64.99.3:8787/snapshot")
        assertEquals("http://100.64.99.3:8787/events", pair?.first)
        assertEquals("http://100.64.99.3:8787/snapshot", pair?.second)

        val snapJson = """
            {
              "version": "2.0",
              "collectorHost": "demo-nexus",
              "sequence": 42,
              "nodes": {
                "demo-gpu-02": {"ip": "100.64.99.26", "online": true, "latencyMs": 4}
              },
              "aiEndpoints": {
                "w5500_rx470_qwen36_32b": {"ip": "100.64.99.26", "port": 8080, "online": true, "latencyMs": 5}
              },
              "localVitals": {"cpuTempC": 51, "load1": 0.42, "memPct": 38, "diskPct": 24, "failedUnits": ["foo.service"]},
              "peerHealthy": true
            }
        """.trimIndent()
        val frame = CollectorStreamClient.parseSnapshotJson(snapJson, "http://100.64.99.3:8787/events")
        assertNotNull(frame)
        assertEquals("demo-nexus", frame!!.collectorHost)
        assertTrue(frame.nodes["demo-gpu-02"]?.online == true)
        assertEquals(51, frame.cpuTempC)
        assertEquals(listOf("foo.service"), frame.failedUnits)
        assertEquals(true, frame.peerHealthy)
    }

    @Test
    fun wakeOnLanMagicPacketAndEsp32ParserAreValid() {
        assertEquals("aa:bb:cc:dd:ee:ff", FleetPowerAndHardwareBus.normalizeMac("AA-BB-CC-DD-EE-FF"))
        assertNull(FleetPowerAndHardwareBus.normalizeMac("not-a-mac"))
        val pkt = FleetPowerAndHardwareBus.buildMagicPacket("AA:BB:CC:DD:EE:FF")
        assertEquals(102, pkt.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), pkt[i])
        assertEquals(0xAA.toByte(), pkt[6])
        assertEquals(0xFF.toByte(), pkt[101])

        val esp = FleetPowerAndHardwareBus.parseEsp32Json(
            "cipher-tan",
            "http://100.64.99.7:9100/status",
            """{"temp_c": 26.4, "entropy_kbps": 128.5, "relay": true}""",
        )
        assertTrue(esp.ok)
        assertEquals(true, esp.relayOn)
        assertTrue(esp.rawSummary.contains("26.4°C"))
    }

    @Test
    fun universalNodeControllerFallbacksParseCleanly() {
        assertEquals("hello world", UniversalNodeController.stripAnsi("\u001B[32mhello\u001B[0m world\r"))

        val lsOut = "/etc/headscale\n===LS===\ntotal 16\ndrwxr-xr-x 2 root root 4096 Dec 23 10:00 conf.d\n-rw-r--r-- 1 root root 1820 Dec 23 10:00 config.yaml"
        val dir = UniversalNodeController.parsePosixLsFallback(lsOut, "/etc")
        assertTrue(dir.ok)
        assertEquals("/etc/headscale", dir.path)
        assertEquals(2, dir.entries.size)
        assertTrue(dir.entries.first().isDirectory)
        assertEquals("config.yaml", dir.entries[1].name)

        val systemdFallback = "RUNTIME=systemd-fallback\nsvc|ollama.service|systemd|active running"
        val cSum = UniversalNodeController.parseContainerProbeOutput(systemdFallback)
        assertEquals("systemd-fallback", cSum.runtime)
        assertEquals(1, cSum.items.size)
        assertTrue(cSum.items.first().healthy)
    }

    @Test
    fun aiClusterOrchestratorBuildsDualGpuAndRpcShardedCommands() {
        val ggufs = AiClusterOrchestrator.parseGgufScanStdout("/models/Qwen3.6-32B-IQ4_XS.gguf|18253611008\n")
        assertEquals(1, ggufs.size)
        assertEquals("Qwen3.6-32B-IQ4_XS.gguf", ggufs.first().fileName)
        assertTrue(ggufs.first().sizeMb > 17_000)

        val cmd = AiClusterOrchestrator.buildLlamaServerCommand(
            modelPath = "/models/Qwen3.6-32B.gguf",
            bindHost = "100.64.99.26",
            port = 8080,
            contextTokens = 16384,
            kvCacheQuant = "q8_0",
            dualGpuEvenSplit = true,
            rpcEndpoints = listOf("100.64.99.24:50052", "100.64.99.17:50052"),
        )
        assertTrue(cmd.contains("--tensor-split 0.5,0.5"))
        assertTrue(cmd.contains("--cache-type-k q8_0"))
        assertTrue(cmd.contains("--rpc 100.64.99.24:50052,100.64.99.17:50052"))
    }

    @Test
    fun headscale2QuarantineAclValidatorAndZeroTouchBootstrapAreSafe() {
        val qOn = HeadscaleController.buildQuarantineFirewallScript(quarantine = true, sshPort = 22)
        assertTrue(qOn.contains("100.64.99.0/10"))
        assertTrue(qOn.contains("dport 22 accept"))

        assertTrue(HeadscaleController.validateHuJsonSyntax("// comment\n{\"acls\":[{\"action\":\"accept\"}]}"))
        assertFalse(HeadscaleController.validateHuJsonSyntax("{\"acls\":["))

        val boot = HeadscaleController.buildZeroTouchBootstrapScript(
            "https://zenith.chirasu.online",
            "preauth1234567890",
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMimiTest",
        )
        assertTrue(boot.contains("mlkem768x25519-sha256"))
        assertTrue(boot.contains("--authkey=\"preauth1234567890\""))
    }

    @Test
    fun warRoomSelectionAndConfigRagSanitizerWork() {
        val secTeam = ChirasuWarRoom.selectOperativesForTopic("firewall intrusion and pqc ssh audit").map { it.id }
        assertTrue("kagura" in secTeam && "mirai" in secTeam)

        val aiTeam = ChirasuWarRoom.selectOperativesForTopic("qwen gpu vram experiment").map { it.id }
        assertTrue("tessa" in aiTeam && "ayatoki" in aiTeam)

        val scrubbed = FleetConfigRagIndexer.sanitizeConfigText(
            "api_key=super_secret_123\nauthkey: tskey-auth-abcdef\n-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----"
        )
        assertFalse(scrubbed.contains("super_secret_123"))
        assertFalse(scrubbed.contains("tskey-auth-abcdef"))
        assertTrue(scrubbed.contains("[REDACTED_PRIVATE_KEY]"))
        assertTrue(BackupManager.BACKUP_VERSION >= 6)
    }
}
