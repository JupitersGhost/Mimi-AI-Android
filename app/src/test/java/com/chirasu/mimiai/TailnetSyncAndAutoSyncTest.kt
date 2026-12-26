package com.chirasu.mimiai

import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.SyncedTailnetNode
import com.chirasu.mimiai.network.TailnetAutoSync
import com.chirasu.mimiai.util.TailnetSyncManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TailnetSyncAndAutoSyncTest {

    @After
    fun tearDown() {
        FleetRegistry.resetSyncedNodes(clearFile = false)
    }

    @Test
    fun parseTailscaleStatusJson_extractsSelfAndPeers() {
        val sample = """
            {
              "Self": {
                "HostName": "demo-headscale",
                "DNSName": "demo-headscale.chirasu.lan.",
                "OS": "linux",
                "TailscaleIPs": ["100.64.99.1", "fd7a:115c:a1e0::1"],
                "Online": true,
                "ExitNodeOption": false
              },
              "Peer": {
                "nodekey:aaa": {
                  "HostName": "demo-lab",
                  "DNSName": "demo-lab.chirasu.lan.",
                  "OS": "linux",
                  "TailscaleIPs": ["100.64.99.77"],
                  "Online": true,
                  "ExitNodeOption": true
                },
                "nodekey:bbb": {
                  "HostName": "jupiteredge",
                  "DNSName": "jupiteredge.chirasu.lan.",
                  "OS": "linux",
                  "TailscaleIPs": ["100.64.99.42"],
                  "Online": true,
                  "ExitNodeOption": false
                },
                "nodekey:ccc": {
                  "HostName": "pixel11",
                  "DNSName": "pixel11.chirasu.lan.",
                  "OS": "android",
                  "TailscaleIPs": ["100.64.99.28"],
                  "Online": true
                }
              }
            }
        """.trimIndent()

        val (format, peers) = TailnetAutoSync.parseMeshJson(sample)
        assertEquals("tailscale", format)
        assertEquals(4, peers.size)

        val lab = peers.first { it.hostname == "demo-lab" }
        assertEquals("100.64.99.77", lab.ip)
        assertTrue(lab.isExitNode)

        val merge = FleetRegistry.applySyncedNodes(peers, persist = false)
        assertEquals("100.64.99.7" to "100.64.99.77", merge.updatedIpByHost["demo-lab"])
        assertEquals(listOf("jupiteredge"), merge.addedHosts)

        val updatedLab = FleetRegistry.byHostname("demo-lab")
        assertNotNull(updatedLab)
        assertEquals("100.64.99.77", updatedLab!!.ip)
        // Personas & defaultUser preserved from static registry
        assertEquals("ayatoki", updatedLab.defaultUser)
        assertTrue("Ayatoki" in updatedLab.residentPersonas)

        // New Linux node added, Android peer excluded
        assertNotNull(FleetRegistry.byHostname("jupiteredge"))
        assertNull(FleetRegistry.byHostname("pixel11"))
    }

    @Test
    fun parseHeadscaleNodesJson_extractsNodesAndExitRoutes() {
        val sample = """
            [
              {
                "id": 1,
                "name": "demo-nexus",
                "given_name": "demo-nexus",
                "ip_addresses": ["100.64.99.3"],
                "online": true,
                "approved_routes": ["0.0.0.0/0", "::/0"]
              },
              {
                "id": 2,
                "name": "jupiternewbox",
                "given_name": "jupiternewbox",
                "ip_addresses": ["100.64.99.55"],
                "online": true,
                "approved_routes": []
              }
            ]
        """.trimIndent()

        val (format, peers) = TailnetAutoSync.parseMeshJson(sample)
        assertEquals("headscale", format)
        assertEquals(2, peers.size)
        assertTrue(peers.first { it.hostname == "demo-nexus" }.isExitNode)
        assertFalse(peers.first { it.hostname == "jupiternewbox" }.isExitNode)
    }

    @Test
    fun fleetSyncTsv_roundTrip() {
        val input = listOf(
            SyncedTailnetNode("demo-lab", "100.64.99.77", "linux", isExitNode = true),
            SyncedTailnetNode("jupiteredge", "100.64.99.42", "linux", isExitNode = false),
        )
        val tsv = FleetRegistry.formatSyncTsv(input)
        val parsed = FleetRegistry.parseSyncTsv(tsv)
        assertEquals(2, parsed.size)
        assertEquals("demo-lab", parsed[0].hostname)
        assertEquals("100.64.99.77", parsed[0].ip)
        assertTrue(parsed[0].isExitNode)
        assertEquals("jupiteredge", parsed[1].hostname)
        assertFalse(parsed[1].isExitNode)
    }

    @Test
    fun tailnetSyncEncryption_roundTripAndAuthChecks() {
        val payload = "Mimi-AI encrypted snapshot payload — S25 Ultra <-> Pixel 11 Pro XL".toByteArray(Charsets.UTF_8)
        val pass = "chirasu-sync-secret-2026"

        val encrypted = TailnetSyncManager.encryptBlob(payload, pass)
        assertTrue(encrypted.size > payload.size + 40)

        val decrypted = TailnetSyncManager.decryptBlob(encrypted, pass)
        assertArrayEquals(payload, decrypted)

        // Wrong passphrase must fail cleanly
        val wrongPassFailed = runCatching {
            TailnetSyncManager.decryptBlob(encrypted, "wrong-passphrase-123")
        }.isFailure
        assertTrue(wrongPassFailed)

        // Tampered ciphertext must fail GCM tag verification
        val tamperedBody = encrypted.copyOf()
        tamperedBody[tamperedBody.lastIndex] = (tamperedBody[tamperedBody.lastIndex].toInt() xor 0xFF).toByte()
        assertTrue(runCatching { TailnetSyncManager.decryptBlob(tamperedBody, pass) }.isFailure)

        // Tampered header (salt/IV) must fail AAD verification
        val tamperedHeader = encrypted.copyOf()
        tamperedHeader[15] = (tamperedHeader[15].toInt() xor 0x01).toByte()
        assertTrue(runCatching { TailnetSyncManager.decryptBlob(tamperedHeader, pass) }.isFailure)
    }

    @Test
    fun tailnetSyncMeta_parsesCorrectly() {
        val meta = TailnetSyncManager.parseMeta("Pixel 11 Pro XL|1760000000000|123456|123520\n")
        assertNotNull(meta)
        assertEquals("Pixel 11 Pro XL", meta!!.sourceDevice)
        assertEquals(1760000000000L, meta.timestampMs)
        assertEquals(123456L, meta.plainBytes)
        assertEquals(123520L, meta.encryptedBytes)
    }
}
