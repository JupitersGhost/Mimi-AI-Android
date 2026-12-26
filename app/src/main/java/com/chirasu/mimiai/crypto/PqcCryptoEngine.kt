package com.chirasu.mimiai.crypto

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA3Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyPairGenerator
import org.bouncycastle.pqc.crypto.mldsa.MLDSAParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSASigner
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAKeyGenerationParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAKeyPairGenerator
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAPrivateKeyParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSAPublicKeyParameters
import org.bouncycastle.pqc.crypto.slhdsa.SLHDSASigner
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Arrays
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Full NIST Post-Quantum Cryptography engine (powered by BouncyCastle 1.80):
 *
 * - **FIPS 203 (ML-KEM-1024)** combined with **X25519** in a true Hybrid KEM
 *   (`ML-KEM-1024 + X25519 -> HKDF-SHA3-256 -> AES-256-GCM`) resistant to Harvest-Now-Decrypt-Later.
 * - **FIPS 204 (ML-DSA-65)** lattice digital signatures for peer authentication, sync bundles,
 *   live location beacons, and map/model manifests.
 * - **FIPS 205 (SLH-DSA-SHA2-128f)** stateless hash-based signatures for long-term root trust
 *   and archival manifest attestation.
 *
 * Pure JVM (zero Android dependencies) so every primitive is directly unit-tested.
 */
object PqcCryptoEngine {

    private val rng = SecureRandom()

    private val HYBRID_MAGIC = "MIMIPQC2".toByteArray(Charsets.US_ASCII) // 8 bytes
    private val PEER_MAGIC = "MIMIPEER2".toByteArray(Charsets.US_ASCII)  // 9 bytes
    private val HKDF_INFO = "MIMI-AI-HYBRID-MLKEM1024-X25519-SHA3-256-V2".toByteArray(Charsets.UTF_8)
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    /** Public hybrid key bundle safe to share via QR code or Tailnet identity card. */
    data class HybridKemPublicKey(
        val mlKemPublic: ByteArray,
        val x25519Public: ByteArray,
    ) {
        val fingerprint: String get() = sha3Fingerprint(mlKemPublic + x25519Public)
    }

    data class HybridKemKeyPair(
        val publicKey: HybridKemPublicKey,
        val mlKemPrivate: ByteArray,
        val x25519Private: ByteArray,
    )

    data class MlDsaKeyPair(
        val publicKey: ByteArray,
        val privateKey: ByteArray,
    ) {
        val fingerprint: String get() = sha3Fingerprint(publicKey)
    }

    data class SlhDsaKeyPair(
        val publicKey: ByteArray,
        val privateKey: ByteArray,
    ) {
        val fingerprint: String get() = sha3Fingerprint(publicKey)
    }

    data class VerifiedPeerPayload(
        val senderId: String,
        val payload: ByteArray,
        val signatureAlgorithm: String = "ML-DSA-65 (FIPS 204)",
        val kemAlgorithm: String = "ML-KEM-1024 + X25519 (FIPS 203 Hybrid)",
    )

    // ─── SHA3-256 Helpers ─────────────────────────────────────────────────────

    fun sha3_256(data: ByteArray): ByteArray {
        val digest = SHA3Digest(256)
        digest.update(data, 0, data.size)
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out
    }

    fun sha3Hex(data: ByteArray): String =
        sha3_256(data).joinToString("") { "%02x".format(it) }

    fun sha3Fingerprint(data: ByteArray): String {
        val hex = sha3Hex(data).uppercase().take(16)
        return "PQ-${hex.chunked(4).joinToString("-")}"
    }

    // ─── FIPS 203 Hybrid KEM: ML-KEM-1024 + X25519 + HKDF-SHA3-256 + AES-256-GCM ──

    fun generateHybridKemKeyPair(): HybridKemKeyPair {
        val kemGen = MLKEMKeyPairGenerator()
        kemGen.init(MLKEMKeyGenerationParameters(rng, MLKEMParameters.ml_kem_1024))
        val kemKp = kemGen.generateKeyPair()
        val kemPub = (kemKp.public as MLKEMPublicKeyParameters).encoded
        val kemPriv = (kemKp.private as MLKEMPrivateKeyParameters).encoded

        val xGen = X25519KeyPairGenerator()
        xGen.init(X25519KeyGenerationParameters(rng))
        val xKp = xGen.generateKeyPair()
        val xPub = (xKp.public as X25519PublicKeyParameters).encoded
        val xPriv = (xKp.private as X25519PrivateKeyParameters).encoded

        return HybridKemKeyPair(
            publicKey = HybridKemPublicKey(kemPub, xPub),
            mlKemPrivate = kemPriv,
            x25519Private = xPriv,
        )
    }

    /**
     * Encrypts [plaintext] for [recipient] using Hybrid ML-KEM-1024 + X25519.
     * Envelope: `[8B MAGIC][2B kemCtLen][kemCt][32B x25519EphPub][12B iv][AES-256-GCM ciphertext+tag]`
     */
    fun hybridEncrypt(
        plaintext: ByteArray,
        recipient: HybridKemPublicKey,
        aad: ByteArray = ByteArray(0),
    ): ByteArray {
        // 1. ML-KEM-1024 encapsulation
        val kemPubParams = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_1024, recipient.mlKemPublic)
        val kemEncap = MLKEMGenerator(rng).generateEncapsulated(kemPubParams)
        val kemCt = kemEncap.encapsulation
        val ssPq = kemEncap.secret

        // 2. Ephemeral X25519 ECDH
        val ephPriv = X25519PrivateKeyParameters(rng)
        val ephPubBytes = ephPriv.generatePublicKey().encoded
        val recipientXPub = X25519PublicKeyParameters(recipient.x25519Public, 0)
        val ssCl = ByteArray(X25519PrivateKeyParameters.SECRET_SIZE)
        val agreement = X25519Agreement()
        agreement.init(ephPriv)
        agreement.calculateAgreement(recipientXPub, ssCl, 0)

        // 3. Combine PQ + Classical secrets with transcript binding via HKDF-SHA3-256
        val aesKey = deriveHybridAesKey(ssPq, ssCl, ephPubBytes, recipient.x25519Public)
        Arrays.fill(ssPq, 0)
        Arrays.fill(ssCl, 0)

        val iv = ByteArray(GCM_IV_LEN).also { rng.nextBytes(it) }
        val header = ByteArrayOutputStream(HYBRID_MAGIC.size + 2 + kemCt.size + ephPubBytes.size + iv.size).apply {
            write(HYBRID_MAGIC)
            write((kemCt.size ushr 8) and 0xFF)
            write(kemCt.size and 0xFF)
            write(kemCt)
            write(ephPubBytes)
            write(iv)
        }.toByteArray()

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            if (aad.isNotEmpty()) cipher.updateAAD(aad)
            val ct = cipher.doFinal(plaintext)
            header + ct
        } finally {
            Arrays.fill(aesKey, 0)
        }
    }

    /** Decrypts a `MIMIPQC2` hybrid envelope using [recipientKeyPair]. */
    fun hybridDecrypt(
        envelope: ByteArray,
        recipientKeyPair: HybridKemKeyPair,
        aad: ByteArray = ByteArray(0),
    ): ByteArray {
        val minHeader = HYBRID_MAGIC.size + 2 + 32 + GCM_IV_LEN
        require(envelope.size > minHeader + 16) { "Truncated PQC hybrid envelope." }
        require(envelope.copyOfRange(0, HYBRID_MAGIC.size).contentEquals(HYBRID_MAGIC)) {
            "Invalid PQC hybrid envelope magic."
        }

        var pos = HYBRID_MAGIC.size
        val kemCtLen = ((envelope[pos].toInt() and 0xFF) shl 8) or (envelope[pos + 1].toInt() and 0xFF)
        pos += 2
        val headerEnd = pos + kemCtLen + 32 + GCM_IV_LEN
        require(kemCtLen in 64..4096 && envelope.size > headerEnd + 16) {
            "Malformed PQC hybrid envelope dimensions."
        }

        val kemCt = envelope.copyOfRange(pos, pos + kemCtLen)
        pos += kemCtLen
        val ephPubBytes = envelope.copyOfRange(pos, pos + 32)
        pos += 32
        val iv = envelope.copyOfRange(pos, pos + GCM_IV_LEN)
        val header = envelope.copyOfRange(0, headerEnd)
        val ciphertext = envelope.copyOfRange(headerEnd, envelope.size)

        // 1. ML-KEM-1024 decapsulation
        val kemPrivParams = MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_1024, recipientKeyPair.mlKemPrivate)
        val ssPq = MLKEMExtractor(kemPrivParams).extractSecret(kemCt)

        // 2. X25519 ECDH
        val myXPriv = X25519PrivateKeyParameters(recipientKeyPair.x25519Private, 0)
        val ephXPub = X25519PublicKeyParameters(ephPubBytes, 0)
        val ssCl = ByteArray(X25519PrivateKeyParameters.SECRET_SIZE)
        val agreement = X25519Agreement()
        agreement.init(myXPriv)
        agreement.calculateAgreement(ephXPub, ssCl, 0)

        val aesKey = deriveHybridAesKey(ssPq, ssCl, ephPubBytes, recipientKeyPair.publicKey.x25519Public)
        Arrays.fill(ssPq, 0)
        Arrays.fill(ssCl, 0)

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            if (aad.isNotEmpty()) cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } catch (_: AEADBadTagException) {
            throw SecurityException("PQC hybrid decryption failed: authentication tag mismatch or wrong key.")
        } finally {
            Arrays.fill(aesKey, 0)
        }
    }

    private fun deriveHybridAesKey(
        ssPq: ByteArray,
        ssCl: ByteArray,
        ephXPub: ByteArray,
        recipientXPub: ByteArray,
    ): ByteArray {
        val ikm = ByteArrayOutputStream(ssPq.size + ssCl.size + ephXPub.size + recipientXPub.size).apply {
            write(ssPq)
            write(ssCl)
            write(ephXPub)
            write(recipientXPub)
        }.toByteArray()
        val salt = sha3_256(ephXPub + recipientXPub)
        val hkdf = HKDFBytesGenerator(SHA3Digest(256))
        hkdf.init(HKDFParameters(ikm, salt, HKDF_INFO))
        val out = ByteArray(32)
        hkdf.generateBytes(out, 0, out.size)
        Arrays.fill(ikm, 0)
        return out
    }

    // ─── FIPS 204 Digital Signatures: ML-DSA-65 ──────────────────────────────

    fun generateMlDsaKeyPair(): MlDsaKeyPair {
        val gen = MLDSAKeyPairGenerator()
        gen.init(MLDSAKeyGenerationParameters(rng, MLDSAParameters.ml_dsa_65))
        val kp = gen.generateKeyPair()
        return MlDsaKeyPair(
            publicKey = (kp.public as MLDSAPublicKeyParameters).encoded,
            privateKey = (kp.private as MLDSAPrivateKeyParameters).encoded,
        )
    }

    fun signMlDsa(data: ByteArray, privateKey: ByteArray): ByteArray {
        val priv = MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_65, privateKey)
        val signer = MLDSASigner()
        signer.init(true, priv)
        signer.update(data, 0, data.size)
        return signer.generateSignature()
    }

    fun verifyMlDsa(data: ByteArray, signature: ByteArray, publicKey: ByteArray): Boolean = runCatching {
        val pub = MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_65, publicKey)
        val verifier = MLDSASigner()
        verifier.init(false, pub)
        verifier.update(data, 0, data.size)
        verifier.verifySignature(signature)
    }.getOrDefault(false)

    // ─── FIPS 205 Stateless Hash-Based Signatures: SLH-DSA-SHA2-128f ─────────

    fun generateSlhDsaKeyPair(): SlhDsaKeyPair {
        val gen = SLHDSAKeyPairGenerator()
        gen.init(SLHDSAKeyGenerationParameters(rng, SLHDSAParameters.sha2_128f))
        val kp = gen.generateKeyPair()
        return SlhDsaKeyPair(
            publicKey = (kp.public as SLHDSAPublicKeyParameters).encoded,
            privateKey = (kp.private as SLHDSAPrivateKeyParameters).encoded,
        )
    }

    fun signSlhDsa(data: ByteArray, privateKey: ByteArray): ByteArray {
        val priv = SLHDSAPrivateKeyParameters(SLHDSAParameters.sha2_128f, privateKey)
        val signer = SLHDSASigner()
        signer.init(true, priv)
        return signer.generateSignature(data)
    }

    fun verifySlhDsa(data: ByteArray, signature: ByteArray, publicKey: ByteArray): Boolean = runCatching {
        val pub = SLHDSAPublicKeyParameters(SLHDSAParameters.sha2_128f, publicKey)
        val verifier = SLHDSASigner()
        verifier.init(false, pub)
        verifier.verifySignature(data, signature)
    }.getOrDefault(false)

    // ─── Sign-Then-Encrypt Peer Envelopes (ML-DSA-65 + Hybrid ML-KEM-1024) ───

    fun isPeerEnvelope(bytes: ByteArray): Boolean =
        bytes.size > PEER_MAGIC.size && bytes.copyOfRange(0, PEER_MAGIC.size).contentEquals(PEER_MAGIC)

    /**
     * Signs [payload] + [senderId] with the sender's ML-DSA-65 private key, then encrypts
     * the signed frame to [recipientPublic] via Hybrid ML-KEM-1024 + X25519.
     */
    fun sealForPeer(
        payload: ByteArray,
        senderId: String,
        senderMlDsaPrivateKey: ByteArray,
        recipientPublic: HybridKemPublicKey,
    ): ByteArray {
        val senderBytes = senderId.toByteArray(Charsets.UTF_8)
        require(senderBytes.size <= 255) { "Sender ID too long." }
        val toSign = ByteArrayOutputStream(senderBytes.size + 4 + payload.size).apply {
            write(senderBytes.size)
            write(senderBytes)
            write(ByteBuffer.allocate(4).putInt(payload.size).array())
            write(payload)
        }.toByteArray()
        val sig = signMlDsa(toSign, senderMlDsaPrivateKey)

        val inner = ByteArrayOutputStream(4 + sig.size + toSign.size).apply {
            write(ByteBuffer.allocate(4).putInt(sig.size).array())
            write(sig)
            write(toSign)
        }.toByteArray()

        val encrypted = hybridEncrypt(inner, recipientPublic, aad = PEER_MAGIC)
        return PEER_MAGIC + encrypted
    }

    /**
     * Decrypts a `MIMIPEER2` envelope using [recipientKeyPair] and verifies the sender's
     * `ML-DSA-65` signature using [resolveSenderPublicKey]. Fails closed if verification fails.
     */
    fun openFromPeer(
        envelope: ByteArray,
        recipientKeyPair: HybridKemKeyPair,
        resolveSenderPublicKey: (senderId: String) -> ByteArray?,
    ): VerifiedPeerPayload {
        require(isPeerEnvelope(envelope)) { "Not a Mimi PQC peer envelope." }
        val inner = hybridDecrypt(
            envelope.copyOfRange(PEER_MAGIC.size, envelope.size),
            recipientKeyPair,
            aad = PEER_MAGIC,
        )
        require(inner.size > 10) { "Corrupted peer frame." }
        val buf = ByteBuffer.wrap(inner)
        val sigLen = buf.int
        require(sigLen in 100..16384 && inner.size > 4 + sigLen + 5) { "Malformed ML-DSA signature length." }
        val sig = ByteArray(sigLen).also { buf.get(it) }
        val signedStart = 4 + sigLen
        val toSign = inner.copyOfRange(signedStart, inner.size)

        val senderLen = buf.get().toInt() and 0xFF
        val senderBytes = ByteArray(senderLen).also { buf.get(it) }
        val senderId = String(senderBytes, Charsets.UTF_8)
        val payloadLen = buf.int
        require(payloadLen >= 0 && payloadLen == buf.remaining()) { "Malformed payload length in peer frame." }
        val payload = ByteArray(payloadLen).also { buf.get(it) }

        val senderPub = resolveSenderPublicKey(senderId)
            ?: throw SecurityException("Untrusted peer sender '$senderId' — pair device identity first.")
        if (!verifyMlDsa(toSign, sig, senderPub)) {
            throw SecurityException("ML-DSA-65 signature verification FAILED for sender '$senderId'.")
        }
        return VerifiedPeerPayload(senderId = senderId, payload = payload)
    }

    // ─── Manifest Signing & Verification (Map Packs, GGUF Models, Deploys) ───

    fun b64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun b64Decode(text: String): ByteArray = Base64.getDecoder().decode(text.trim())
}
