package com.chirasu.mimiai.crypto

import com.chirasu.mimiai.rag.KnowledgeVaultEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PqcCryptoAndVaultTest {

    @Test
    fun hybridMlKem1024X25519RoundTripAndTamperDetection() {
        val kp = PqcCryptoEngine.generateHybridKemKeyPair()
        val otherKp = PqcCryptoEngine.generateHybridKemKeyPair()
        val secret = "Sovereign Mimi-AI Quantum-Safe Payload 2026".toByteArray(Charsets.UTF_8)

        val env = PqcCryptoEngine.hybridEncrypt(secret, kp.publicKey, aad = "test-aad".toByteArray())
        val plain = PqcCryptoEngine.hybridDecrypt(env, kp, aad = "test-aad".toByteArray())
        assertArrayEquals(secret, plain)

        // Tamper 1 bit in ciphertext -> must fail GCM authentication
        val tampered = env.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        var threw = false
        try {
            PqcCryptoEngine.hybridDecrypt(tampered, kp, aad = "test-aad".toByteArray())
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue("Tampered PQC ciphertext must throw SecurityException", threw)

        // Wrong recipient key -> must fail
        var wrongKeyThrew = false
        try {
            PqcCryptoEngine.hybridDecrypt(env, otherKp, aad = "test-aad".toByteArray())
        } catch (_: SecurityException) {
            wrongKeyThrew = true
        }
        assertTrue("Wrong ML-KEM-1024 key must throw SecurityException", wrongKeyThrew)
    }

    @Test
    fun mlDsa65AndSlhDsaSignaturesVerifyAndRejectTamper() {
        val data = "Signed GGUF model manifest payload".toByteArray(Charsets.UTF_8)
        val altered = "Signed GGUF model manifest payload!".toByteArray(Charsets.UTF_8)

        // FIPS 204 ML-DSA-65
        val dsa = PqcCryptoEngine.generateMlDsaKeyPair()
        val dsaSig = PqcCryptoEngine.signMlDsa(data, dsa.privateKey)
        assertTrue(PqcCryptoEngine.verifyMlDsa(data, dsaSig, dsa.publicKey))
        assertFalse(PqcCryptoEngine.verifyMlDsa(altered, dsaSig, dsa.publicKey))

        // FIPS 205 SLH-DSA-SHA2-128f
        val slh = PqcCryptoEngine.generateSlhDsaKeyPair()
        val slhSig = PqcCryptoEngine.signSlhDsa(data, slh.privateKey)
        assertTrue(PqcCryptoEngine.verifySlhDsa(data, slhSig, slh.publicKey))
        assertFalse(PqcCryptoEngine.verifySlhDsa(altered, slhSig, slh.publicKey))
    }

    @Test
    fun peerIdentityPairingSealOpenAndManifestVerification() {
        val dirPixel = Files.createTempDirectory("mimi_pixel_pqc").toFile()
        val dirS25 = Files.createTempDirectory("mimi_s25_pqc").toFile()
        try {
            val pixel = PqcIdentityStore.createForTests(dirPixel, "Pixel 11 Pro XL")
            val s25 = PqcIdentityStore.createForTests(dirS25, "Galaxy S25 Ultra")

            // Pair mutually via MIMI_ID_V1 cards
            val s25Card = s25.exportIdentityCard()
            val pixelCard = pixel.exportIdentityCard()
            val pairedS25 = pixel.importPeerCard(s25Card)
            val pairedPixel = s25.importPeerCard(pixelCard)
            assertEquals("Galaxy S25 Ultra", pairedS25.displayName)
            assertEquals("Pixel 11 Pro XL", pairedPixel.displayName)

            // Seal payload from Pixel -> S25 Ultra
            val payload = "Encrypted Chat & Memory Snapshot".toByteArray(Charsets.UTF_8)
            val sealed = pixel.sealForPeer(s25.myDeviceId(), payload)
            assertTrue(PqcCryptoEngine.isPeerEnvelope(sealed))
            val opened = s25.openFromPeer(sealed)
            assertEquals(pixel.myDeviceId(), opened.senderId)
            assertArrayEquals(payload, opened.payload)

            // Sign a model file on Pixel (both ML-DSA-65 & SLH-DSA) and verify on S25
            val fakeArtifact = File(dirPixel, "qwen3-4b.gguf").apply { writeBytes(ByteArray(4096) { it.toByte() }) }
            val mldsaManifest = PqcManifestVerifier.signFile(fakeArtifact, "model-01", "gguf", pixel, useSlhDsaRoot = false)
            val mldsaCheck = PqcManifestVerifier.verifyFile(fakeArtifact, mldsaManifest, s25)
            assertTrue(mldsaCheck.verified)

            val slhManifest = PqcManifestVerifier.signFile(fakeArtifact, "model-root", "gguf", pixel, useSlhDsaRoot = true)
            val slhCheck = PqcManifestVerifier.verifyFile(fakeArtifact, slhManifest, s25)
            assertTrue(slhCheck.verified)

            // Modify 1 byte -> verification MUST fail
            fakeArtifact.appendBytes(byteArrayOf(0x42))
            assertFalse(PqcManifestVerifier.verifyFile(fakeArtifact, mldsaManifest, s25).verified)
        } finally {
            dirPixel.deleteRecursively()
            dirS25.deleteRecursively()
        }
    }

    @Test
    fun knowledgeVaultChunkingProducesOverlappingChunks() {
        val bigText = (1..30).joinToString("\n") { "Section $it: Tailscale PQC tunnel operates over ML-KEM-1024 and WireGuard." }
        val chunks = KnowledgeVaultEngine.chunkText(bigText, chunkSize = 240, overlap = 40)
        assertTrue("Expected multiple overlapping chunks", chunks.size >= 5)
        assertTrue(chunks.all { it.isNotBlank() && it.length <= 260 })
    }
}
