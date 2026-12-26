package com.chirasu.mimiai.crypto

import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import org.bouncycastle.crypto.digests.SHA3Digest

/**
 * Signed manifest format for GGUF models, encrypted backups, and Fleet deploy scripts.
 *
 * Uses **SHA3-256** content hashing paired with **ML-DSA-65 (FIPS 204)** or **SLH-DSA-SHA2-128f (FIPS 205)**
 * signatures so Mimi-AI refuses tampered offline artifacts before loading them.
 */
data class SignedArtifactManifest(
    val artifactId: String,
    val artifactType: String, // "gguf", "backup", "deploy", "doc"
    val fileName: String,
    val sizeBytes: Long,
    val sha3Hex: String,
    val algorithm: String,    // "ML-DSA-65" or "SLH-DSA-SHA2-128f"
    val signatureB64: String,
    val signerId: String,
    val createdAtMs: Long,
) {
    fun toJsonString(): String = JSONObject().apply {
        put("artifactId", artifactId)
        put("artifactType", artifactType)
        put("fileName", fileName)
        put("sizeBytes", sizeBytes)
        put("sha3Hex", sha3Hex)
        put("algorithm", algorithm)
        put("signatureB64", signatureB64)
        put("signerId", signerId)
        put("createdAtMs", createdAtMs)
    }.toString(2)

    companion object {
        fun fromJsonString(jsonText: String): SignedArtifactManifest {
            val o = JSONObject(jsonText)
            return SignedArtifactManifest(
                artifactId = o.getString("artifactId"),
                artifactType = o.getString("artifactType"),
                fileName = o.getString("fileName"),
                sizeBytes = o.getLong("sizeBytes"),
                sha3Hex = o.getString("sha3Hex"),
                algorithm = o.getString("algorithm"),
                signatureB64 = o.getString("signatureB64"),
                signerId = o.getString("signerId"),
                createdAtMs = o.optLong("createdAtMs", 0L),
            )
        }
    }
}

data class ManifestVerificationResult(
    val verified: Boolean,
    val signerName: String?,
    val algorithm: String,
    val sha3Hex: String,
    val detail: String,
)

object PqcManifestVerifier {

    fun hashFileSha3(file: File): String {
        val digest = SHA3Digest(256)
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out.joinToString("") { "%02x".format(it) }
    }

    private fun canonicalSigningBytes(
        artifactId: String,
        artifactType: String,
        fileName: String,
        sizeBytes: Long,
        sha3Hex: String,
    ): ByteArray = "MIMI_MANIFEST_V1|$artifactId|$artifactType|$fileName|$sizeBytes|$sha3Hex"
        .toByteArray(Charsets.UTF_8)

    /** Signs a local file (GGUF model, backup, etc.) with this device's ML-DSA-65 or SLH-DSA key. */
    fun signFile(
        file: File,
        artifactId: String,
        artifactType: String,
        identityStore: PqcIdentityStore,
        useSlhDsaRoot: Boolean = false,
    ): SignedArtifactManifest {
        require(file.exists() && file.isFile) { "Artifact file missing: ${file.name}" }
        val sha3 = hashFileSha3(file)
        val payload = canonicalSigningBytes(artifactId, artifactType, file.name, file.length(), sha3)
        val sig = if (useSlhDsaRoot) identityStore.signSlhDsa(payload) else identityStore.signMlDsa(payload)
        return SignedArtifactManifest(
            artifactId = artifactId,
            artifactType = artifactType,
            fileName = file.name,
            sizeBytes = file.length(),
            sha3Hex = sha3,
            algorithm = if (useSlhDsaRoot) "SLH-DSA-SHA2-128f" else "ML-DSA-65",
            signatureB64 = PqcCryptoEngine.b64Encode(sig),
            signerId = identityStore.myDeviceId(),
            createdAtMs = System.currentTimeMillis(),
        )
    }

    /** Verifies both the SHA3-256 hash of [file] and the PQC signature in [manifest]. */
    fun verifyFile(
        file: File,
        manifest: SignedArtifactManifest,
        identityStore: PqcIdentityStore,
    ): ManifestVerificationResult {
        if (!file.exists()) {
            return ManifestVerificationResult(false, null, manifest.algorithm, "", "File does not exist.")
        }
        if (file.length() != manifest.sizeBytes) {
            return ManifestVerificationResult(
                false, null, manifest.algorithm, "",
                "File size mismatch (expected ${manifest.sizeBytes}, got ${file.length()}).",
            )
        }
        val actualHash = hashFileSha3(file)
        if (!actualHash.equals(manifest.sha3Hex, ignoreCase = true)) {
            return ManifestVerificationResult(
                false, null, manifest.algorithm, actualHash,
                "SHA3-256 digest mismatch — file may be corrupted or tampered.",
            )
        }
        val payload = canonicalSigningBytes(
            manifest.artifactId, manifest.artifactType, manifest.fileName, manifest.sizeBytes, actualHash,
        )
        val sigBytes = runCatching { PqcCryptoEngine.b64Decode(manifest.signatureB64) }.getOrNull()
            ?: return ManifestVerificationResult(false, null, manifest.algorithm, actualHash, "Malformed signature Base64.")
        val isSlh = manifest.algorithm.startsWith("SLH-DSA", ignoreCase = true)
        val signerName = identityStore.verifyAnyTrustedSignature(payload, sigBytes, isSlhDsa = isSlh)
        return if (signerName != null) {
            ManifestVerificationResult(
                verified = true,
                signerName = signerName,
                algorithm = manifest.algorithm,
                sha3Hex = actualHash,
                detail = "Verified (${manifest.algorithm}) by $signerName",
            )
        } else {
            ManifestVerificationResult(
                verified = false,
                signerName = null,
                algorithm = manifest.algorithm,
                sha3Hex = actualHash,
                detail = "Signature invalid or signed by untrusted key.",
            )
        }
    }
}
