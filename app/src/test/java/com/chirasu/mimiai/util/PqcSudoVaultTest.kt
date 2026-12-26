package com.chirasu.mimiai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class PqcSudoVaultTest {

    private fun tempVaultDir(): File = Files.createTempDirectory("mimi_pqc_vault_test_").toFile().apply {
        deleteOnExit()
    }

    @Test
    fun `stores and decrypts per-node and fleet-default sudo passwords with ML-KEM-768 and no plaintext on disk`() {
        val dir = tempVaultDir()
        val vault = PqcSudoVault.createForTest(dir)

        vault.storeFleetDefault("FleetMaster!2026")
        vault.storePassword("demo-nexus", "HimariSpecial#99")

        assertEquals("HimariSpecial#99", vault.getPasswordForNode("demo-nexus"))
        assertEquals("FleetMaster!2026", vault.getPasswordForNode("demo-guardian"))
        assertTrue(vault.hasNodeEntry("demo-nexus"))
        assertFalse(vault.hasNodeEntry("demo-guardian"))
        assertEquals(2, vault.status.value.totalEntries)
        assertTrue(vault.status.value.publicKeyFingerprint.startsWith("SHA256:"))

        // Verify zero plaintext leakage on disk
        val rawDisk = File(dir, "entries.tsv").readText(Charsets.UTF_8)
        assertFalse(rawDisk.contains("FleetMaster!2026"))
        assertFalse(rawDisk.contains("HimariSpecial#99"))
        assertTrue(rawDisk.contains("ML-KEM-768"))
    }

    @Test
    fun `rejects transplanted entries across scopes and tampered ciphertexts via GCM AAD`() {
        val dir = tempVaultDir()
        val vault = PqcSudoVault.createForTest(dir)
        vault.storePassword("demo-nexus", "TopSecretKeycloak!1")

        // Transplant demo-nexus's sealed envelope onto demo-guardian -> AAD + HKDF scope mismatch must fail!
        val entriesFile = File(dir, "entries.tsv")
        val lines = entriesFile.readLines(Charsets.UTF_8).toMutableList()
        val nexusLine = lines.first { !it.startsWith("#") && it.split('\t').getOrNull(2) == "demo-nexus" }
        val cols = nexusLine.split('\t').toMutableList()
        cols[2] = "demo-guardian"
        lines.add(cols.joinToString("\t"))
        entriesFile.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)

        assertNull(vault.getPasswordForNode("demo-guardian"))
        assertEquals("TopSecretKeycloak!1", vault.getPasswordForNode("demo-nexus"))

        // Tamper 1 bit of ciphertext -> GCM authentication tag must reject!
        val tampered = nexusLine.split('\t').toMutableList()
        val ctBytes = Base64.getDecoder().decode(tampered[6])
        ctBytes[0] = (ctBytes[0].toInt() xor 0x01).toByte()
        tampered[6] = Base64.getEncoder().encodeToString(ctBytes)
        entriesFile.writeText("# header\n" + tampered.joinToString("\t") + "\n", Charsets.UTF_8)

        assertNull(vault.getPasswordForNode("demo-nexus"))
    }

    @Test
    fun `rotateKeyPair generates new ML-KEM-768 key and preserves all sealed passwords`() {
        val dir = tempVaultDir()
        val vault = PqcSudoVault.createForTest(dir)
        vault.storeFleetDefault("SharedPass#1")
        vault.storePassword("demo-bastion", "KaguraRoot#2")

        val fpBefore = vault.status.value.publicKeyFingerprint
        vault.rotateKeyPair()
        val fpAfter = vault.status.value.publicKeyFingerprint

        assertNotEquals(fpBefore, fpAfter)
        assertEquals("SharedPass#1", vault.getPasswordForNode("demo-guardian"))
        assertEquals("KaguraRoot#2", vault.getPasswordForNode("demo-bastion"))

        vault.removeEntry("demo-bastion")
        assertEquals("SharedPass#1", vault.getPasswordForNode("demo-bastion"))

        vault.clearAll()
        assertEquals(0, vault.status.value.totalEntries)
        assertNull(vault.getPasswordForNode("demo-guardian"))
    }

    @Test
    fun `self-heals keypair if wrapped private key is corrupted instead of sealing under undecryptable pubkey`() {
        val dir = tempVaultDir()
        val vault = PqcSudoVault.createForTest(dir)
        vault.storePassword("demo-nexus", "OldPass#1")
        val oldFp = vault.status.value.publicKeyFingerprint

        // Simulate Android Keystore invalidation / corrupted private key file
        File(dir, "mlkem768_priv.enc").writeBytes(ByteArray(32) { 0x5A })
        assertNull(vault.getPasswordForNode("demo-nexus"))

        // Storing a new password must detect the undecryptable privFile, regenerate ML-KEM-768 keypair, and decrypt cleanly!
        vault.storePassword("demo-nexus", "RecoveredPass#2")
        assertNotEquals(oldFp, vault.status.value.publicKeyFingerprint)
        assertEquals("RecoveredPass#2", vault.getPasswordForNode("demo-nexus"))
    }
}
