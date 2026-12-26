package com.chirasu.mimiai.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetRegistryTest {

    private fun target(q: String) = FleetRegistry.resolveTarget(q)?.hostname

    @Test fun residentNamesResolveToTheirMachine() {
        assertEquals("demo-worker-01", target("How is Astrae doing?"))
        assertEquals("demo-exit-01", target("how's shiori"))
        assertEquals("demo-exit-01", target("check on The Spectre"))
        assertEquals("demo-bastion", target("How's Kagura?"))
        assertEquals("demo-lab", target("check on Cipher-tan"))
        assertEquals("demo-pi5", target("status of the null order bots"))
    }

    @Test fun hostnamesIpsAndAliases() {
        assertEquals("demo-worker-01", target("ping 100.64.99.12"))
        assertEquals("demo-headscale", target("ping 100.64.99.1")) // must not match 100.64.99.12 etc.
        assertEquals("demo-exit-01", target("ssh into demo-exit-01"))
        assertEquals("demo-handheld", target("check the ROG"))
        assertEquals("demo-handheld", target("check luminara"))
        assertEquals("demo-handheld", target("how is the rog ally"))
        assertEquals("demo-bastion", target("how is aegis"))
        assertEquals("demo-headscale", target("ping shroud"))
        assertEquals("demo-guardian", target("check jupiter ward"))
    }

    @Test fun aoiSelfGreetingDoesNotTriggerFleetLockout() {
        // Greeting Aoi in Aoi's own chat should not trigger a fleet query for demo-pi5
        assertFalse(FleetRegistry.isFleetQuery("How are you doing, Aoi?", BuiltIns.CHARACTER_AOI))
        assertFalse(FleetRegistry.isFleetQuery("What are you up to, Aoi?", BuiltIns.CHARACTER_AOI))
        // Explicit infrastructure query in Aoi's chat DOES trigger
        assertTrue(FleetRegistry.isFleetQuery("Check on demo-pi5 server uptime", BuiltIns.CHARACTER_AOI))
        // Checking on Aoi in Mimi's chat DOES trigger demo-pi5 probe
        assertTrue(FleetRegistry.isFleetQuery("How is Aoi doing?", BuiltIns.CHARACTER_MIMI))
    }

    @Test fun commonWordsNeverPickANode() {
        // "the" (from "The Spectre") used to route almost every message to demo-exit-01.
        assertNull(target("what do you think about the weather"))
        // Mimi is addressed by name in her own chat; that's not a request to probe luminara.
        assertNull(target("how are you doing, Mimi?"))
    }

    @Test fun fleetQueryNeedsAProbeWordAndATarget() {
        assertTrue(FleetRegistry.isFleetQuery("How is Astrae doing?"))
        assertTrue(FleetRegistry.isFleetQuery("is goro up"))
        assertFalse(FleetRegistry.isFleetQuery("how are you doing, Mimi?"))
        // "program" contains "ram" — substring matching used to count it as a probe word.
        assertFalse(FleetRegistry.isFleetQuery("Rena wrote a program for me"))
        assertFalse(FleetRegistry.isFleetQuery("Astrae is my favourite character"))
    }

    @Test fun multipleNodesInOneMessageKeepMentionOrder() {
        val hosts = FleetRegistry.resolveTargets("How are Astrae, Shiori and Goro doing?").map { it.hostname }
        assertEquals(listOf("demo-worker-01", "demo-exit-01", "demo-sensors"), hosts)
        // Two residents of the same machine count once.
        assertEquals(1, FleetRegistry.resolveTargets("check Ayatoki and Sayuri").size)
        // Capped so the prompt stays inside a 4K window.
        val many = FleetRegistry.resolveTargets("check frita shiori kagura yomi mitsu kikku maya akari")
        assertEquals(FleetRegistry.MAX_TARGETS_PER_MESSAGE, many.size)
    }

    @Test fun phonesAndWindowsAreNotInTheFleet() {
        val hosts = FleetRegistry.ALL_NODES.map { it.hostname }
        listOf("demo-mobile-01", "demo-mobile-02", "demo-mobile-03", "demo-gpu-win").forEach {
            assertFalse("$it should be excluded", it in hosts)
        }
        assertEquals(27, hosts.size)
        assertEquals("shiori", FleetRegistry.byHostname("demo-exit-01")?.defaultUser)
    }

    @Test fun sitrepQueriesAreDetectedAsWholeFleetSitReps() {
        assertTrue(FleetRegistry.isSitRepQuery("/sitrep"))
        assertTrue(FleetRegistry.isSitRepQuery("give me a sitrep"))
        assertTrue(FleetRegistry.isSitRepQuery("constellation status"))
        assertTrue(FleetRegistry.isSitRepQuery("how is the constellation"))
        assertTrue(FleetRegistry.isSitRepQuery("situation report"))
        assertTrue(FleetRegistry.isSitRepQuery("check the entire fleet"))
        assertTrue(FleetRegistry.isSitRepQuery("grid sitrep"))
        assertTrue(FleetRegistry.isSitRepQuery("how is everyone"))
        assertTrue(FleetRegistry.isSitRepQuery("how is everyone doing?"))
        assertTrue(FleetRegistry.isSitRepQuery("check on everyone"))
        assertTrue(FleetRegistry.isSitRepQuery("how are all the machines"))
        assertTrue(FleetRegistry.isSitRepQuery("are all nodes online"))
        assertTrue(FleetRegistry.isSitRepQuery("status report"))

        // Whole fleet sitrep queries are also fleet queries
        assertTrue(FleetRegistry.isFleetQuery("/sitrep"))
        assertTrue(FleetRegistry.isFleetQuery("constellation status"))

        // Unrelated prompts are not sitrep queries
        assertFalse(FleetRegistry.isSitRepQuery("hello mimi"))
        assertFalse(FleetRegistry.isSitRepQuery("how are you doing?"))
    }
}
