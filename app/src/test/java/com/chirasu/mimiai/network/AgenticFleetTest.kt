package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.ResidentRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgenticFleetTest {

    @After
    fun tearDown() {
        FleetRegistry.clearDetectedOsCache()
    }

    @Test
    fun `Phase 1 resolves multi-node slash inspections and role or OS groups`() {
        val multi = FleetControlPlane.parseIntent("/temps lab aegis prism", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.HARDWARE, multi.category)
        assertEquals(listOf("demo-lab", "demo-bastion", "demo-pi5"), multi.targets.map { it.hostname })

        val exitSvcs = FleetControlPlane.parseIntent("check services on all exit nodes", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(InspectCategory.SERVICES, exitSvcs.category)
        assertEquals(setOf("demo-exit-01", "demo-nexus"), exitSvcs.targets.map { it.hostname }.toSet())

        val slashExit = FleetControlPlane.parseIntent("/services exit", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.InspectNode
        assertEquals(setOf("demo-exit-01", "demo-nexus"), slashExit.targets.map { it.hostname }.toSet())

        FleetRegistry.recordDetectedOs("demo-guardian", "Void Linux")
        FleetRegistry.recordDetectedOs("demo-ci-01", "Void Linux")
        val voidUpd = FleetControlPlane.parseIntent("check updates on all void nodes", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.CheckUpdates
        assertFalse(voidUpd.allFleet)
        assertEquals(setOf("demo-guardian", "demo-ci-01"), voidUpd.targets.map { it.hostname }.toSet())
    }

    @Test
    fun `Phase 2 extracts service hints validates read-only commands and plans follow-ups`() {
        assertEquals("keycloak", FleetTroubleshooter.extractServiceHint("Himari, check on the Keycloak instance and its health"))
        assertEquals("headscale", FleetTroubleshooter.extractServiceHint("check headscale health on frita"))
        assertEquals("jellyfin", FleetTroubleshooter.extractServiceHint("check on the jellyfin container"))
        assertEquals("", FleetTroubleshooter.extractServiceHint("how is demo-nexus doing"))

        // Strict read-only allowlist
        assertTrue(FleetTroubleshooter.isSafeReadOnlyCommand("systemctl status keycloak"))
        assertTrue(FleetTroubleshooter.isSafeReadOnlyCommand("docker logs --tail 20 keycloak"))
        assertTrue(FleetTroubleshooter.isSafeReadOnlyCommand("curl -skI https://127.0.0.1:8443/health/ready"))
        assertFalse(FleetTroubleshooter.isSafeReadOnlyCommand("systemctl restart keycloak"))
        assertFalse(FleetTroubleshooter.isSafeReadOnlyCommand("docker ps && reboot"))
        assertFalse(FleetTroubleshooter.isSafeReadOnlyCommand("cat /etc/passwd > /tmp/leak"))
        assertFalse(FleetTroubleshooter.isSafeReadOnlyCommand("curl -X POST http://127.0.0.1:8080/admin"))

        // Deterministic Step 2 planning
        assertNull(FleetTroubleshooter.planDeterministicFollowUp("postfix", "NOT_FOUND_ON_HOST=postfix", hasPassword = false))

        val dockerPlan = FleetTroubleshooter.planDeterministicFollowUp(
            serviceHint = "keycloak",
            step1Body = "MATCH_CONTAINER=docker:keycloak-prod\n0.0.0.0:8443->8443/tcp",
            hasPassword = false,
        )
        assertNotNull(dockerPlan)
        assertTrue(dockerPlan!!.first.contains("keycloak-prod"))
        assertTrue(dockerPlan.second.contains("8443"))
        assertTrue(dockerPlan.second.contains("/health/ready"))

        val unitPlan = FleetTroubleshooter.planDeterministicFollowUp(
            serviceHint = "headscale",
            step1Body = "MATCH_UNIT=headscale.service\nLISTEN 0 4096 127.0.0.1:8080",
            hasPassword = false,
        )
        assertNotNull(unitPlan)
        assertTrue(unitPlan!!.first.contains("headscale.service"))
        assertTrue(unitPlan.second.contains("journalctl -u \"headscale.service\""))

        // Suggested fix detection
        val fixUnit = FleetTroubleshooter.detectSuggestedFix("● keycloak.service loaded failed failed Keycloak IAM")
        assertEquals("sudo systemctl restart keycloak.service", fixUnit?.command)

        val fixDocker = FleetTroubleshooter.detectSuggestedFix("MATCH_CONTAINER=docker:keycloak\nStatus=restarting Restarts=4")
        assertEquals("docker restart keycloak", fixDocker?.command)

        assertNull(FleetTroubleshooter.detectSuggestedFix("keycloak.service loaded active running"))
    }

    @Test
    fun `Phase 3 resolves direct resident dispatch, Mimi relay, multi-resident continuity, and anti-hallucination prompt`() {
        // Direct resident dispatch ("Himari, check on the Keycloak instance and its health")
        val direct = FleetControlPlane.parseIntent(
            "Himari, check on the Keycloak instance and its health",
            BuiltIns.CHARACTER_MIMI
        ) as FleetControlIntent.ResidentDispatch
        assertTrue(direct.directMode)
        assertEquals(listOf("demo-nexus"), direct.targets.map { it.hostname })
        assertEquals("himari", direct.residentByHost["demo-nexus"])
        assertEquals("keycloak", direct.serviceHint)

        // Overseer-orchestrated relay ("Mimi, ask Himari to check on the Keycloak strength")
        val relay = FleetControlPlane.parseIntent(
            "Mimi, ask Himari to check on the Keycloak strength",
            BuiltIns.CHARACTER_MIMI
        ) as FleetControlIntent.ResidentDispatch
        assertFalse(relay.directMode)
        assertEquals(listOf("demo-nexus"), relay.targets.map { it.hostname })
        assertEquals("himari", relay.residentByHost["demo-nexus"])
        assertEquals("keycloak", relay.serviceHint)

        // Multi-resident relay ("Mimi, ask Himari and Frita to check Keycloak and Headscale")
        val multiRelay = FleetControlPlane.parseIntent(
            "Mimi, ask Himari and Frita to check Keycloak and Headscale",
            BuiltIns.CHARACTER_MIMI
        ) as FleetControlIntent.ResidentDispatch
        assertFalse(multiRelay.directMode)
        assertEquals(listOf("demo-nexus", "demo-headscale"), multiRelay.targets.map { it.hostname })
        assertEquals("himari", multiRelay.residentByHost["demo-nexus"])
        assertEquals("frita", multiRelay.residentByHost["demo-headscale"])
        assertEquals("keycloak", multiRelay.serviceByHost["demo-nexus"])
        assertEquals("headscale", multiRelay.serviceByHost["demo-headscale"])

        // Ensure technical words like "cipher" or "echo" don't false-summon Cipher-tan / Echo-tan
        val noFalseSummon = FleetControlPlane.parseIntent(
            "Mimi, ask Shiori about cipher suites and echo packets",
            BuiltIns.CHARACTER_MIMI
        ) as FleetControlIntent.ResidentDispatch
        assertEquals(listOf("demo-exit-01"), noFalseSummon.targets.map { it.hostname })
        assertEquals("shiori", noFalseSummon.residentByHost["demo-exit-01"])

        // Ensure "tell me how Himari is doing" talks to Mimi rather than mis-triggering relay,
        // while "Mimi, ask Himari what's running on demo-nexus" and "Mimi, ask The Spectre to check demo-exit-01" DO trigger relay
        val askWhat = FleetControlPlane.parseIntent(
            "Mimi, ask Himari what's running on demo-nexus",
            BuiltIns.CHARACTER_MIMI
        ) as FleetControlIntent.ResidentDispatch
        assertEquals("himari", askWhat.residentByHost["demo-nexus"])

        val askSpectre = FleetControlPlane.parseIntent(
            "Mimi, ask The Spectre to check demo-exit-01",
            BuiltIns.CHARACTER_MIMI
        ) as FleetControlIntent.ResidentDispatch
        assertEquals("spectre", askSpectre.residentByHost["demo-exit-01"])

        assertNull(FleetControlPlane.parseIntent("Mimi, tell me how Himari is doing", BuiltIns.CHARACTER_MIMI))

        // Invariant: every single one of the 27 Constellation nodes has a real canonical ResidentProfile
        FleetRegistry.ALL_NODES.forEach { node ->
            val primary = ResidentRegistry.primaryForNode(node)
            assertFalse("Node ${node.hostname} fell back to generic O1-NODE", primary.designation == "O1-NODE")
        }

        // Verify discovery script strips leading '● ' before awk so failed systemd units are captured
        val discScript = FleetTroubleshooter.buildDiscoveryScript("keycloak", hasPassword = false)
        assertTrue(discScript.contains("sed 's/^[[:space:]]*●[[:space:]]*//'"))
        assertTrue(discScript.contains("awk -v p=\"\$\$\" -v pp=\"\$PPID\""))

        // Multi-resident host continuity: primary by default, explicit secondary when named
        val demo-exit-01 = FleetRegistry.byHostname("demo-exit-01")!!
        assertEquals("Shiori", ResidentRegistry.primaryForNode(demo-exit-01).name)
        assertEquals("Shiori", ResidentRegistry.resolveForQuery("check demo-exit-01", demo-exit-01).name)
        assertEquals("Astore", ResidentRegistry.resolveForQuery("ask Astore about mail", demo-exit-01).name)

        val astoreRelay = FleetControlPlane.parseIntent(
            "Mimi, ask Astore to check on postfix mail",
            BuiltIns.CHARACTER_MIMI
        ) as FleetControlIntent.ResidentDispatch
        assertEquals(listOf("demo-exit-01"), astoreRelay.targets.map { it.hostname })
        assertEquals("astore", astoreRelay.residentByHost["demo-exit-01"])

        // Anti-hallucination prompt check when a lore service is NOT installed yet
        val astorePrompt = ResidentRegistry.buildResidentSystemPrompt(
            profile = ResidentRegistry.byNameOrAlias("astore")!!,
            node = demo-exit-01,
            osName = "Void Linux",
            evidenceTrace = "NOT_FOUND_ON_HOST=postfix\n--- ACTUALLY RUNNING SERVICES ---\nsshd\ntailscaled",
            relayFromMimi = true,
            sudoRequired = false,
            serviceHint = "postfix",
            serviceNotInstalled = true,
        )
        assertTrue(astorePrompt.contains("NOT_FOUND_ON_HOST"))
        assertTrue(astorePrompt.contains("NEVER invent"))
        assertTrue(astorePrompt.contains("Chisato Astore"))
        assertTrue(astorePrompt.contains("O1-016"))

        // Service investigation directly by Mimi without relay
        val directInvestigate = FleetControlPlane.parseIntent(
            "check keycloak health on demo-nexus",
            BuiltIns.CHARACTER_MIMI
        ) as FleetControlIntent.InvestigateNode
        assertEquals(listOf("demo-nexus"), directInvestigate.targets.map { it.hostname })
        assertEquals("keycloak", directInvestigate.serviceHint)

        // Ensure @shiori `df -h` still parses as ExecCommand (no regression!)
        val atExec = FleetControlPlane.parseIntent("@shiori `df -h`", BuiltIns.CHARACTER_MIMI)
        assertTrue(atExec is FleetControlIntent.ExecCommand)
    }

    @Test
    fun `lifecycle controls parse shutdown, service start-stop-restart, and container controls safely`() {
        val slashShut = FleetControlPlane.parseIntent("/shutdown ward", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ShutdownNode
        assertFalse(slashShut.force)
        assertEquals(listOf("demo-guardian"), slashShut.targets.map { it.hostname })

        val forceShut = FleetControlPlane.parseIntent("/poweroff! shiori", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ShutdownNode
        assertTrue(forceShut.force)
        assertEquals(listOf("demo-exit-01"), forceShut.targets.map { it.hostname })

        val nlShut = FleetControlPlane.parseIntent("shut down demo-testbed", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ShutdownNode
        assertEquals(listOf("demo-testbed"), nlShut.targets.map { it.hostname })

        // Negative guard ("don't shut down") must NOT emit ShutdownNode
        assertNull(FleetControlPlane.parseIntent("please don't shut down demo-guardian", BuiltIns.CHARACTER_MIMI))

        // Resident-addressed shutdown still routes to gated ShutdownNode (never bypassed as read-only relay)
        val residentShut = FleetControlPlane.parseIntent("Mimi, tell Kokoro to shut down demo-guardian", BuiltIns.CHARACTER_MIMI)
        assertTrue(residentShut is FleetControlIntent.ShutdownNode)

        // Service & container lifecycle
        val stopSvc = FleetControlPlane.parseIntent("stop service ollama on lab", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-lab"), stopSvc.targets.map { it.hostname })
        assertTrue(stopSvc.command.contains("systemctl stop ollama"))

        val startSvc = FleetControlPlane.parseIntent("/start-svc nexus keycloak", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-nexus"), startSvc.targets.map { it.hostname })
        assertTrue(startSvc.command.contains("systemctl start keycloak"))

        val restartCtr = FleetControlPlane.parseIntent("restart container keycloak on demo-nexus", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-nexus"), restartCtr.targets.map { it.hostname })
        assertTrue(restartCtr.command.contains("docker restart keycloak"))

        // Safety check: "restart keycloak on demo-nexus" or "Himari, restart keycloak" (without saying "service")
        // MUST restart the keycloak service/container and NEVER reboot the entire demo-nexus host!
        val bareSvcRestart = FleetControlPlane.parseIntent("restart keycloak on demo-nexus", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-nexus"), bareSvcRestart.targets.map { it.hostname })
        assertTrue(bareSvcRestart.command.contains("systemctl restart keycloak"))

        val residentSvcRestart = FleetControlPlane.parseIntent("Himari, restart keycloak", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ExecCommand
        assertEquals(listOf("demo-nexus"), residentSvcRestart.targets.map { it.hostname })
        assertTrue(residentSvcRestart.command.contains("systemctl restart keycloak"))

        // Slash group consistency for updates, reboot, shutdown
        val updExit = FleetControlPlane.parseIntent("/updates exit", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.CheckUpdates
        assertEquals(setOf("demo-exit-01", "demo-nexus"), updExit.targets.map { it.hostname }.toSet())
        val shutExit = FleetControlPlane.parseIntent("/shutdown exit", BuiltIns.CHARACTER_MIMI) as FleetControlIntent.ShutdownNode
        assertEquals(setOf("demo-exit-01", "demo-nexus"), shutExit.targets.map { it.hostname }.toSet())
    }
}
