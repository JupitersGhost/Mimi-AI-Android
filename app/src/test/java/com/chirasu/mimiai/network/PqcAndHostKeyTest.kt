package com.chirasu.mimiai.network

import com.jcraft.jsch.HostKeyRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

class PqcAndHostKeyTest {

    private fun fakeSshKeyBlob(alg: String, body: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        val algBytes = alg.toByteArray(Charsets.US_ASCII)
        dos.writeInt(algBytes.size)
        dos.write(algBytes)
        dos.writeInt(body.size)
        dos.write(body)
        dos.flush()
        return baos.toByteArray()
    }

    @Test
    fun `FleetHostKeyStore pins on first use, allows matches, and blocks key changes or downgrades`() {
        val tempFile = File.createTempFile("mimi_known_hosts_", ".tsv").apply { deleteOnExit() }
        tempFile.delete()
        val store = FleetHostKeyStore(tempFile)

        val edKey1 = fakeSshKeyBlob("ssh-ed25519", ByteArray(32) { (it + 1).toByte() })
        val edKey2 = fakeSshKeyBlob("ssh-ed25519", ByteArray(32) { (it + 9).toByte() })
        val rsaDowngrade = fakeSshKeyBlob("ssh-rsa", ByteArray(32) { (it + 1).toByte() })

        // First contact -> TOFU pin
        assertEquals(HostKeyRepository.OK, store.check("100.64.99.6", edKey1))
        val pin = store.getPinFor("100.64.99.6", 22)
        assertNotNull(pin)
        assertEquals("ssh-ed25519", pin?.keyType)
        assertTrue(pin!!.sha256Fingerprint.startsWith("SHA256:"))

        // Exact repeat -> OK
        assertEquals(HostKeyRepository.OK, store.check("100.64.99.6", edKey1))
        assertNull(store.getMismatchFor("100.64.99.6", 22))

        // Different key bytes -> CHANGED + mismatch recorded
        assertEquals(HostKeyRepository.CHANGED, store.check("100.64.99.6", edKey2))
        val mismatch = store.getMismatchFor("100.64.99.6", 22)
        assertNotNull(mismatch)
        assertEquals(pin.sha256Fingerprint, mismatch?.expectedFingerprint)
        assertEquals(FleetHostKeyStore.sha256Fingerprint(edKey2), mismatch?.actualFingerprint)

        // Algorithm downgrade -> CHANGED
        assertEquals(HostKeyRepository.CHANGED, store.check("100.64.99.6", rsaDowngrade))

        // Persistence round-trip to disk
        val reloaded = FleetHostKeyStore(tempFile)
        assertEquals(HostKeyRepository.OK, reloaded.check("100.64.99.6", edKey1))
        assertEquals(HostKeyRepository.CHANGED, reloaded.check("100.64.99.6", edKey2))

        // Non-22 port pin + clearPinsForIp removes both
        assertEquals(HostKeyRepository.OK, reloaded.check("[100.64.99.6]:2222", edKey1))
        assertTrue(reloaded.clearPinsForIp("100.64.99.6"))
        assertNull(reloaded.getPinFor("100.64.99.6", 22))
        assertNull(reloaded.getPinFor("100.64.99.6", 2222))
        // After reset, new key pins cleanly
        assertEquals(HostKeyRepository.OK, reloaded.check("100.64.99.6", edKey2))
    }

    @Test
    fun `SshCryptoInfo classifies ML-KEM, SNTRUP, and classical KEX tiers accurately`() {
        val mlkem = SshCryptoInfo(kex = "mlkem768x25519-sha256")
        assertTrue(mlkem.isHybridPqc)
        assertEquals("ML-KEM-768", mlkem.pqcTier)
        assertTrue(mlkem.shortBadge.contains("ML-KEM-768"))

        val sntrup = SshCryptoInfo(kex = "sntrup761x25519-sha512@openssh.com")
        assertTrue(sntrup.isHybridPqc)
        assertEquals("SNTRUP761", sntrup.pqcTier)

        val classic = SshCryptoInfo(kex = "curve25519-sha256")
        assertFalse(classic.isHybridPqc)
        assertEquals("CLASSICAL", classic.pqcTier)
    }

    @Test
    fun `PqcTunnelManager only intercepts eligible Tailnet non-SSH HTTP endpoints`() {
        val mgr = PqcTunnelManager()
        mgr.configureForTesting(PqcWrapMode.AUTO, bastionHost = "demo-bastion", port = 2222)

        // Tailnet LLM/Vision/SearXNG ports -> eligible
        assertTrue(mgr.shouldConsider("100.64.99.17", 8081))
        assertTrue(mgr.shouldConsider("100.64.99.24", 8081))
        assertTrue(mgr.shouldConsider("100.64.99.7", 11434))
        assertTrue(mgr.shouldConsider("100.64.99.27", 8888))

        // SSH ports -> NEVER intercepted (prevents recursion)
        assertFalse(mgr.shouldConsider("100.64.99.17", 22))
        assertFalse(mgr.shouldConsider("100.64.99.17", 2222))

        // Loopback, LAN, and public internet -> NEVER intercepted
        assertFalse(mgr.shouldConsider("127.0.0.1", 18089))
        assertFalse(mgr.shouldConsider("localhost", 18089))
        assertFalse(mgr.shouldConsider("192.168.1.50", 8081))
        assertFalse(mgr.shouldConsider("8.8.8.8", 443))

        // OFF mode -> nothing intercepted
        mgr.configureForTesting(PqcWrapMode.OFF)
        assertFalse(mgr.shouldConsider("100.64.99.17", 8081))
    }

    @Test
    fun `FleetSsh describe gives actionable messages for host-key mismatch and KEX errors`() {
        val hkMsg = FleetSsh.describe(RuntimeException("HostKey has been changed: 100.64.99.6"), "kagura")
        assertTrue(hkMsg.contains("TOFU", ignoreCase = true))

        val kexMsg = FleetSsh.describe(RuntimeException("Algorithm negotiation fail"), "kagura")
        assertTrue(kexMsg.contains("KEX", ignoreCase = true))
    }

    @Test
    fun `PqcWrapMode parses modes safely with AUTO default`() {
        assertEquals(PqcWrapMode.OFF, PqcWrapMode.parse("off"))
        assertEquals(PqcWrapMode.STRICT, PqcWrapMode.parse("STRICT"))
        assertEquals(PqcWrapMode.AUTO, PqcWrapMode.parse("auto"))
        assertEquals(PqcWrapMode.AUTO, PqcWrapMode.parse("invalid"))
        assertEquals(PqcWrapMode.AUTO, PqcWrapMode.parse(null))
    }

    @Test
    fun `PqcTunnelManager AUTO mode fast-skips unkeyed hosts in zero time without stalling HTTP routes`() {
        val mgr = PqcTunnelManager()
        mgr.configureForTesting(
            mode = PqcWrapMode.AUTO,
            bastionHost = "demo-bastion",
            port = 22,
            keyed = emptySet(),
            password = "saved-fleet-password",
            explicitKey = "",
        )
        val t0 = System.currentTimeMillis()
        val res = mgr.resolveLocalEndpoint("100.64.99.17", 8081)
        val elapsed = System.currentTimeMillis() - t0
        assertTrue("Expected DirectFallback but got $res", res is TunnelResolution.DirectFallback)
        assertTrue("Expected instant fast-skip (<100ms), took ${elapsed}ms", elapsed < 100L)
        assertEquals(TunnelTransportKind.DIRECT_CLASSICAL, (res as TunnelResolution.DirectFallback).status.kind)
    }

    @Test
    fun `TailnetGuard supports CGNAT IPv4, Tailscale IPv6, MagicDNS, URL normalization, and excludes carrier CGNAT interfaces`() {
        assertTrue(TailnetGuard.isTailnetHost("100.64.99.17"))
        assertTrue(TailnetGuard.isTailnetHost("100.127.255.254"))
        assertTrue(TailnetGuard.isTailnetHost("fd7a:115c:a1e0::1234"))
        assertTrue(TailnetGuard.isTailnetHost("[fd7a:115c:a1e0::1234]:11434"))
        assertTrue(TailnetGuard.isTailnetHost("demo-bastion"))
        assertTrue(TailnetGuard.isTailnetHost("demo-exit-01"))
        assertTrue(TailnetGuard.isTailnetHost("demo-lab.tail1234.ts.net"))
        assertTrue(TailnetGuard.isTailnetHost("demo-bastion.chirasu.lan"))
        assertTrue(TailnetGuard.isTailnetHost("node1.headscale.local"))

        assertTrue(TailnetGuard.isCellularCarrierInterface("rmnet_data1"))
        assertTrue(TailnetGuard.isCellularCarrierInterface("wwan3"))
        assertTrue(TailnetGuard.isCellularCarrierInterface("v4-wwan0"))
        assertTrue(TailnetGuard.isCellularCarrierInterface("ccmni0"))
        assertTrue(TailnetGuard.isCellularCarrierInterface("clat4"))
        assertFalse(TailnetGuard.isCellularCarrierInterface("tun0"))
        assertFalse(TailnetGuard.isCellularCarrierInterface("wlan0"))

        assertFalse(TailnetGuard.isTailnetHost("192.168.1.50"))
        assertFalse(TailnetGuard.isTailnetHost("10.0.0.5"))
        assertFalse(TailnetGuard.isTailnetHost("8.8.8.8"))
        assertFalse(TailnetGuard.isTailnetHost("api.openai.com"))

        assertEquals("100.64.99.24" to 8081, TailnetGuard.normalizeHostAndPort("http://100.64.99.24:8081/v1", 8080))
        assertEquals("fd7a:115c:a1e0::7" to 11434, TailnetGuard.normalizeHostAndPort("[fd7a:115c:a1e0::7]:11434", 8080))
        assertEquals("demo-lab" to 8211, TailnetGuard.normalizeHostAndPort("demo-lab", 8211))
        assertEquals("[fd7a:115c:a1e0::7]", TailnetGuard.formatUrlHost("fd7a:115c:a1e0::7"))
        assertEquals("100.64.99.17", TailnetGuard.formatUrlHost("100.64.99.17"))

        TailnetGuard.recordReachable("100.64.99.17:8081")
        assertTrue(TailnetGuard.status.value.isConnectedOrReachable)
        assertEquals("100.64.99.17:8081", TailnetGuard.status.value.lastVerifiedEndpoint)
    }

    @Test
    fun `PqcTunnelManager AUTO mode returns immediately without blocking on SSH warm-up`() {
        val mgr = PqcTunnelManager()
        mgr.configureForTesting(
            mode = PqcWrapMode.AUTO,
            bastionHost = "demo-bastion",
            keyed = setOf("demo-handheld", "demo-bastion"),
        )
        val started = System.nanoTime()
        val resolved = mgr.resolveLocalEndpoint("100.64.99.17", 8081)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("Expected non-blocking DirectFallback, got $resolved", resolved is TunnelResolution.DirectFallback)
        assertTrue("Expected <250ms non-blocking resolution, took ${elapsedMs}ms", elapsedMs < 250L)
        mgr.invalidateAll()
    }
}
