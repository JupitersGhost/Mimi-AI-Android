package com.chirasu.mimiai

import com.chirasu.mimiai.agent.AgentToolEngine
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.NetworkNodeKind
import com.chirasu.mimiai.network.FleetHostKeyStore
import com.chirasu.mimiai.network.FleetKeyManager
import com.chirasu.mimiai.network.FleetOverseer2
import com.chirasu.mimiai.network.HeadscaleController
import com.chirasu.mimiai.network.HealthResult
import com.chirasu.mimiai.network.NetworkDiscoveryEngine
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.SmartRouteSelector
import com.chirasu.mimiai.worker.FleetWatchdogWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests verifying all Pixel 11 Pro XL + Galaxy S25 Ultra Network Overseer upgrades:
 * - AMD DRM sysfs & rocm-smi GPU vitals parsing
 * - 2-strike flap-debounced Watchdog transition detection
 * - Least-privilege vs opt-in full-root Overseer sudoers generation
 * - Thermal offload awareness in SmartRouteSelector
 * - TOFU host-key TSV export/merge round-trip
 * - Headscale route/node JSON parsing & LAN ARP neighbor discovery parsing
 * - Structured read-only agentic `[[TOOL:...]]` parsing
 */
class OverseerUpgradesTest {

    @Test
    fun fleetOverseer2_parsesAmdDrmSysfsVitals() {
        val rogNode = FleetNode("demo-handheld", "100.64.99.17", "Linux", listOf("Mimi"), "mimi")
        val stdout = """
            ===GPU===
            AMD_DRM|card0|AMD Radeon (card0)|68|3412|8192|64
            ===TEMP===
            58000
            ===SVC===
            SVC|llama-server|active
            SVC|tailscaled|active
        """.trimIndent()

        val vitals = FleetOverseer2.parseDeepVitals(rogNode, stdout)
        assertTrue(vitals.isOnline)
        assertEquals(58, vitals.cpuTempC)
        assertEquals(1, vitals.gpus.size)
        val gpu = vitals.gpus.first()
        assertEquals("AMD", gpu.vendor)
        assertEquals(68, gpu.utilPct)
        assertEquals(3412, gpu.vramUsedMb)
        assertEquals(8192, gpu.vramTotalMb)
        assertEquals(64, gpu.tempC)
        assertEquals(2, vitals.services.size)
        assertTrue(vitals.services.all { it.isHealthy })
    }

    @Test
    fun fleetWatchdog_debouncedDiffRequiresTwoStrikesForOffline_andImmediateRecovery() {
        val baseline = FleetWatchdogWorker.diffNodeStatesDebounced(
            confirmedPrevious = emptyMap(),
            pendingFlaps = emptyMap(),
            current = mapOf("demo-lab" to true, "demo-pi5" to true),
        )
        assertTrue(baseline.isBaseline)
        assertTrue(baseline.wentOffline.isEmpty())

        // Strike 1 offline -> should NOT alert yet, only record pending flap
        val strike1 = FleetWatchdogWorker.diffNodeStatesDebounced(
            confirmedPrevious = baseline.confirmedStates,
            pendingFlaps = baseline.nextPendingFlaps,
            current = mapOf("demo-lab" to false, "demo-pi5" to true),
        )
        assertFalse(strike1.isBaseline)
        assertTrue(strike1.wentOffline.isEmpty())
        assertEquals(false, strike1.nextPendingFlaps["demo-lab"])
        assertEquals(true, strike1.confirmedStates["demo-lab"])

        // Transient recovery after Strike 1 -> clears pending flap, zero alerts
        val healed = FleetWatchdogWorker.diffNodeStatesDebounced(
            confirmedPrevious = strike1.confirmedStates,
            pendingFlaps = strike1.nextPendingFlaps,
            current = mapOf("demo-lab" to true, "demo-pi5" to true),
        )
        assertTrue(healed.wentOffline.isEmpty())
        assertTrue(healed.cameOnline.isEmpty())
        assertTrue(healed.nextPendingFlaps.isEmpty())

        // Genuine outage: Strike 1 + Strike 2 -> triggers alert on Strike 2
        val s1 = FleetWatchdogWorker.diffNodeStatesDebounced(
            confirmedPrevious = healed.confirmedStates,
            pendingFlaps = emptyMap(),
            current = mapOf("demo-lab" to false, "demo-pi5" to true),
        )
        val s2 = FleetWatchdogWorker.diffNodeStatesDebounced(
            confirmedPrevious = s1.confirmedStates,
            pendingFlaps = s1.nextPendingFlaps,
            current = mapOf("demo-lab" to false, "demo-pi5" to true),
        )
        assertEquals(listOf("demo-lab"), s2.wentOffline)
        assertEquals(false, s2.confirmedStates["demo-lab"])

        // Recovery confirms immediately
        val recovered = FleetWatchdogWorker.diffNodeStatesDebounced(
            confirmedPrevious = s2.confirmedStates,
            pendingFlaps = s2.nextPendingFlaps,
            current = mapOf("demo-lab" to true, "demo-pi5" to true),
        )
        assertEquals(listOf("demo-lab"), recovered.cameOnline)
        assertEquals(true, recovered.confirmedStates["demo-lab"])
    }

    @Test
    fun fleetKeyManager_defaultsToScopedLeastPrivilegeSudoers() {
        val scoped = FleetKeyManager.buildOverseerGrantScript("mimi", fullRoot = false)
        assertTrue(scoped.contains("/usr/bin/systemctl"))
        assertFalse(scoped.contains("NOPASSWD: ALL"))

        val full = FleetKeyManager.buildOverseerGrantScript("mimi", fullRoot = true)
        assertTrue(full.contains("NOPASSWD: ALL"))
    }

    @Test
    fun smartRouteSelector_annotatesThermalOffloadWhenDeviceWarm() {
        val statuses = mapOf(
            BuiltIns.ROUTE_ROG to RouteMonitor.Status.ONLINE,
            BuiltIns.ROUTE_LOCAL_GGUF to RouteMonitor.Status.ONLINE,
        )
        val decision = SmartRouteSelector.selectBestRoute(
            prompt = "hi",
            effortRequested = false,
            routes = BuiltIns.routes,
            statuses = statuses,
            details = mapOf(BuiltIns.ROUTE_ROG to HealthResult(true, latencyMs = 24L)),
            deviceThermalElevated = true,
        )
        assertNotNull(decision)
        assertEquals(BuiltIns.ROUTE_ROG, decision!!.route.id)
        assertTrue(decision.reason.contains("offloaded to Tailnet", ignoreCase = true))
    }

    @Test
    fun hostKeyStore_exportAndMergeTsv_preservesLocalPins() {
        val pixelStore = FleetHostKeyStore(null)
        val keyA = byteArrayOf(0, 0, 0, 11) + "ssh-ed25519".toByteArray() + byteArrayOf(1, 2, 3, 4)
        val keyB = byteArrayOf(0, 0, 0, 11) + "ssh-ed25519".toByteArray() + byteArrayOf(9, 8, 7, 6)
        pixelStore.check("100.64.99.7", keyA)
        pixelStore.check("100.64.99.17", keyB)

        val tsv = pixelStore.exportTsv()
        val s25Store = FleetHostKeyStore(null)
        // S25 already has its own pin for 100.64.99.7
        s25Store.check("100.64.99.7", keyB)
        val added = s25Store.mergeTsv(tsv)

        assertEquals(1, added) // only 100.64.99.17 added; existing 100.64.99.7 untouched
        assertNotNull(s25Store.getPin("100.64.99.17"))
        assertEquals(FleetHostKeyStore.sha256Fingerprint(keyB), s25Store.getPin("100.64.99.7")?.sha256Fingerprint)
    }

    @Test
    fun headscaleController_parsesRoutesAndNodesJson() {
        val routesJson = """
            {"routes":[
              {"id":"1","node":{"given_name":"demo-nexus"},"prefix":"0.0.0.0/0","advertised":true,"enabled":true,"isPrimary":true},
              {"id":"2","node":{"given_name":"demo-lab"},"prefix":"192.168.1.0/24","advertised":true,"enabled":false}
            ]}
        """.trimIndent()
        val routes = HeadscaleController.parseRoutesJson(routesJson)
        assertEquals(2, routes.size)
        assertEquals("demo-nexus", routes[0].nodeName)
        assertTrue(routes[0].enabled)
        assertEquals("192.168.1.0/24", routes[1].prefix)
        assertFalse(routes[1].enabled)

        val nodesJson = """
            [{"id":1,"given_name":"demo-headscale","ip_addresses":["100.64.99.1"],"online":true,"user":{"name":"jupiter"}}]
        """.trimIndent()
        val nodes = HeadscaleController.parseNodesJson(nodesJson)
        assertEquals(1, nodes.size)
        assertEquals("demo-headscale", nodes[0].name)
        assertTrue(nodes[0].online)
    }

    @Test
    fun networkDiscoveryEngine_parsesGatewayAndLanNeighbors() {
        val stdout = """
            ===GW===
            default via 192.168.1.1 dev eth0 proto dhcp
            ===NEIGH===
            192.168.1.1 dev eth0 lladdr aa:bb:cc:dd:ee:01 REACHABLE
            192.168.1.42 dev eth0 lladdr aa:bb:cc:dd:ee:42 STALE
            192.168.1.99 dev eth0 lladdr aa:bb:cc:dd:ee:99 FAILED
            100.64.99.7 dev tailscale0 lladdr 00:00:00:00:00:01 REACHABLE
        """.trimIndent()
        val devices = NetworkDiscoveryEngine.parseLanNeighbors(stdout, jumpHost = "demo-nexus")
        assertEquals(2, devices.size)
        assertEquals(NetworkNodeKind.ROUTER_GATEWAY, devices[0].kind)
        assertEquals("192.168.1.1", devices[0].ip)
        assertEquals(NetworkNodeKind.LAN_DEVICE, devices[1].kind)
        assertEquals("192.168.1.42", devices[1].ip)
    }

    @Test
    fun agentToolEngine_parsesAndStripsStructuredToolCalls() {
        val text = "Checking the cluster now.\n[[TOOL:inspect_node(demo-lab)]]\n[[TOOL:tail_logs(demo-lab:ollama)]]"
        val calls = AgentToolEngine.parseToolCalls(text)
        assertEquals(2, calls.size)
        assertEquals("inspect_node", calls[0].name)
        assertEquals("demo-lab", calls[0].argument)
        assertEquals("tail_logs", calls[1].name)
        assertEquals("demo-lab:ollama", calls[1].argument)
        assertEquals("Checking the cluster now.", AgentToolEngine.stripToolCalls(text))
    }
}
