package com.chirasu.mimiai.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.chirasu.mimiai.util.DevicePlatform
import com.chirasu.mimiai.util.LocalAesVaultWrapper
import com.chirasu.mimiai.util.VaultKeyWrapper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Trusted paired peer device (e.g., Galaxy S25 Ultra <-> Pixel 11 Pro XL). */
data class TrustedPqcPeer(
    val deviceId: String,
    val displayName: String,
    val mlKemPublicB64: String,
    val x25519PublicB64: String,
    val mlDsaPublicB64: String,
    val slhDsaPublicB64: String,
    val fingerprint: String,
    val pairedAtMs: Long,
) {
    fun hybridKemPublic(): PqcCryptoEngine.HybridKemPublicKey = PqcCryptoEngine.HybridKemPublicKey(
        mlKemPublic = PqcCryptoEngine.b64Decode(mlKemPublicB64),
        x25519Public = PqcCryptoEngine.b64Decode(x25519PublicB64),
    )

    fun mlDsaPublicBytes(): ByteArray = PqcCryptoEngine.b64Decode(mlDsaPublicB64)
    fun slhDsaPublicBytes(): ByteArray = PqcCryptoEngine.b64Decode(slhDsaPublicB64)
}

/** Live audit report of every post-quantum cryptographic layer in Mimi-AI. */
data class PqcSecurityAudit(
    val deviceId: String = "",
    val kemFingerprint: String = "",
    val mlDsaFingerprint: String = "",
    val slhDsaFingerprint: String = "",
    val keyCreatedAtMs: Long = 0L,
    val hardwareBacked: Boolean = false,
    val strongBoxBacked: Boolean = false,
    val dbEncryptedSqlCipher: Boolean = false,
    val dbEncryptionDetail: String = "Checking…",
    val trustedPeersCount: Int = 0,
    val verifiedManifestsCount: Int = 0,
    val kemAlgorithm: String = "ML-KEM-1024 + X25519 (NIST FIPS 203 Hybrid)",
    val sigAlgorithm: String = "ML-DSA-65 (NIST FIPS 204)",
    val rootSigAlgorithm: String = "SLH-DSA-SHA2-128f (NIST FIPS 205)",
    val symmetricAlgorithm: String = "AES-256-GCM + HKDF-SHA3-256",
)

/** StrongBox-preferred Android Keystore wrapper with graceful TEE fallback. */
class StrongBoxPreferredKeyWrapper(
    private val context: Context,
    private val alias: String = "mimi_pqc_identity_root_v2",
) : VaultKeyWrapper {
    override val isHardwareBacked: Boolean = true
    var isStrongBoxBacked: Boolean = false
        private set

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let {
            isStrongBoxBacked = Build.VERSION.SDK_INT >= 28 &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
            return it
        }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val hasStrongBox = Build.VERSION.SDK_INT >= 28 &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

        if (hasStrongBox) {
            val strongBoxKey = runCatching {
                gen.init(
                    KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setIsStrongBoxBacked(true)
                        .build()
                )
                gen.generateKey()
            }.getOrNull()
            if (strongBoxKey != null) {
                isStrongBoxBacked = true
                return strongBoxKey
            }
        }
        isStrongBoxBacked = false
        gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    override fun wrap(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        require(wrapped.size > 12) { "Corrupted wrapped PQC identity blob." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, wrapped, 0, 12))
        return cipher.doFinal(wrapped, 12, wrapped.size - 12)
    }
}

/**
 * Manages this device's permanent NIST PQC identity (ML-KEM-1024 + X25519 + ML-DSA-65 + SLH-DSA),
 * trusted paired peer devices (S25 Ultra <-> Pixel 11 Pro XL), self-encryption for local RAG/pins,
 * and manifest signature verification.
 */
class PqcIdentityStore(
    private val storageDir: File,
    private val wrapper: VaultKeyWrapper,
    private val deviceLabel: String = "Mimi-Device",
) {
    private val identityFile = File(storageDir, "pqc_identity_v2.enc")
    private val peersFile = File(storageDir, "pqc_trusted_peers_v2.json")
    private val lock = Any()

    private var deviceId: String = ""
    private var keyCreatedAtMs: Long = 0L
    private lateinit var hybridKem: PqcCryptoEngine.HybridKemKeyPair
    private lateinit var mlDsa: PqcCryptoEngine.MlDsaKeyPair
    private lateinit var slhDsa: PqcCryptoEngine.SlhDsaKeyPair
    private val peers = mutableMapOf<String, TrustedPqcPeer>()
    private var verifiedManifests = 0
    private var dbEncrypted = false
    private var dbDetail = "Initializing…"

    private val _audit = MutableStateFlow(PqcSecurityAudit())
    val audit: StateFlow<PqcSecurityAudit> = _audit.asStateFlow()

    private val _trustedPeers = MutableStateFlow<List<TrustedPqcPeer>>(emptyList())
    val trustedPeers: StateFlow<List<TrustedPqcPeer>> = _trustedPeers.asStateFlow()

    init {
        storageDir.mkdirs()
        loadOrCreateIdentity()
        loadPeers()
        publishState()
    }

    fun updateDbStatus(encrypted: Boolean, detail: String) = synchronized(lock) {
        dbEncrypted = encrypted
        dbDetail = detail
        publishState()
    }

    fun recordManifestVerified() = synchronized(lock) {
        verifiedManifests += 1
        publishState()
    }

    fun myDeviceId(): String = synchronized(lock) { deviceId }
    fun myHybridKemKeyPair(): PqcCryptoEngine.HybridKemKeyPair = synchronized(lock) { hybridKem }
    fun myMlDsaKeyPair(): PqcCryptoEngine.MlDsaKeyPair = synchronized(lock) { mlDsa }
    fun mySlhDsaKeyPair(): PqcCryptoEngine.SlhDsaKeyPair = synchronized(lock) { slhDsa }

    /** Encrypts local data (RAG docs, private map pin notes, etc.) to THIS device's Hybrid ML-KEM-1024 key. */
    fun encryptForSelf(plaintext: ByteArray, aad: String = "self"): ByteArray = synchronized(lock) {
        PqcCryptoEngine.hybridEncrypt(plaintext, hybridKem.publicKey, aad.toByteArray(Charsets.UTF_8))
    }

    /** Decrypts local data previously encrypted with [encryptForSelf]. */
    fun decryptForSelf(envelope: ByteArray, aad: String = "self"): ByteArray = synchronized(lock) {
        PqcCryptoEngine.hybridDecrypt(envelope, hybridKem, aad.toByteArray(Charsets.UTF_8))
    }

    /** Signs a payload (beacon, manifest, sync bundle) with this device's ML-DSA-65 key. */
    fun signMlDsa(data: ByteArray): ByteArray = synchronized(lock) {
        PqcCryptoEngine.signMlDsa(data, mlDsa.privateKey)
    }

    /** Signs an archival root manifest with this device's FIPS 205 SLH-DSA-SHA2-128f key. */
    fun signSlhDsa(data: ByteArray): ByteArray = synchronized(lock) {
        PqcCryptoEngine.signSlhDsa(data, slhDsa.privateKey)
    }

    /** Verifies a manifest signature against this device OR any paired trusted peer. */
    fun verifyAnyTrustedSignature(data: ByteArray, signature: ByteArray, isSlhDsa: Boolean = false): String? =
        synchronized(lock) {
            if (!isSlhDsa) {
                if (PqcCryptoEngine.verifyMlDsa(data, signature, mlDsa.publicKey)) {
                    verifiedManifests += 1
                    publishState()
                    return deviceLabel
                }
                for (peer in peers.values) {
                    if (PqcCryptoEngine.verifyMlDsa(data, signature, peer.mlDsaPublicBytes())) {
                        verifiedManifests += 1
                        publishState()
                        return peer.displayName
                    }
                }
            } else {
                if (PqcCryptoEngine.verifySlhDsa(data, signature, slhDsa.publicKey)) {
                    verifiedManifests += 1
                    publishState()
                    return deviceLabel
                }
                for (peer in peers.values) {
                    if (PqcCryptoEngine.verifySlhDsa(data, signature, peer.slhDsaPublicBytes())) {
                        verifiedManifests += 1
                        publishState()
                        return peer.displayName
                    }
                }
            }
            null
        }

    /** Seals (ML-DSA-65 sign + Hybrid ML-KEM-1024 + X25519 encrypt) a payload for a paired peer. */
    fun sealForPeer(peerId: String, payload: ByteArray): ByteArray = synchronized(lock) {
        val peer = peers[peerId] ?: error("Peer '$peerId' is not paired yet.")
        PqcCryptoEngine.sealForPeer(
            payload = payload,
            senderId = deviceId,
            senderMlDsaPrivateKey = mlDsa.privateKey,
            recipientPublic = peer.hybridKemPublic(),
        )
    }

    /** Opens and verifies a PQC peer envelope sent by any paired device (or self). */
    fun openFromPeer(envelope: ByteArray): PqcCryptoEngine.VerifiedPeerPayload = synchronized(lock) {
        PqcCryptoEngine.openFromPeer(envelope, hybridKem) { senderId ->
            if (senderId == deviceId) mlDsa.publicKey
            else peers[senderId]?.mlDsaPublicBytes()
        }
    }

    /**
     * Exports this device's shareable public PQC Identity Card (`MIMI_ID_V1:<base64-json>`).
     * Safe to share via QR code, clipboard, or Tailnet between Galaxy S25 Ultra and Pixel 11 Pro XL.
     */
    fun exportIdentityCard(): String = synchronized(lock) {
        val json = JSONObject().apply {
            put("v", 2)
            put("id", deviceId)
            put("name", deviceLabel)
            put("kem", PqcCryptoEngine.b64Encode(hybridKem.publicKey.mlKemPublic))
            put("x25519", PqcCryptoEngine.b64Encode(hybridKem.publicKey.x25519Public))
            put("mldsa", PqcCryptoEngine.b64Encode(mlDsa.publicKey))
            put("slhdsa", PqcCryptoEngine.b64Encode(slhDsa.publicKey))
        }
        "MIMI_ID_V1:" + Base64.getEncoder().encodeToString(json.toString().toByteArray(Charsets.UTF_8))
    }

    /** Imports and trusts a peer device's `MIMI_ID_V1:` Identity Card. */
    fun importPeerCard(card: String): TrustedPqcPeer = synchronized(lock) {
        val trimmed = card.trim()
        require(trimmed.startsWith("MIMI_ID_V1:")) { "Invalid PQC Identity Card (expected MIMI_ID_V1: prefix)." }
        val jsonText = String(Base64.getDecoder().decode(trimmed.removePrefix("MIMI_ID_V1:")), Charsets.UTF_8)
        val obj = JSONObject(jsonText)
        val id = obj.getString("id")
        val name = obj.optString("name", id)
        val kem = obj.getString("kem")
        val x25519 = obj.getString("x25519")
        val mldsa = obj.getString("mldsa")
        val slhdsa = obj.getString("slhdsa")

        // Validate key lengths before trusting
        val kemPub = PqcCryptoEngine.b64Decode(kem)
        val xPub = PqcCryptoEngine.b64Decode(x25519)
        require(kemPub.size == 1568) { "Invalid ML-KEM-1024 public key length (${kemPub.size})." }
        require(xPub.size == 32) { "Invalid X25519 public key length (${xPub.size})." }
        val fp = PqcCryptoEngine.sha3Fingerprint(kemPub + xPub)

        val peer = TrustedPqcPeer(
            deviceId = id,
            displayName = name,
            mlKemPublicB64 = kem,
            x25519PublicB64 = x25519,
            mlDsaPublicB64 = mldsa,
            slhDsaPublicB64 = slhdsa,
            fingerprint = fp,
            pairedAtMs = System.currentTimeMillis(),
        )
        peers[id] = peer
        savePeers()
        publishState()
        peer
    }

    fun removePeer(deviceId: String) = synchronized(lock) {
        peers.remove(deviceId)
        savePeers()
        publishState()
    }

    /** Rotates all device PQC keypairs (ML-KEM-1024, X25519, ML-DSA-65, SLH-DSA-SHA2-128f). */
    fun rotateIdentityKeys() = synchronized(lock) {
        generateAndPersistIdentity()
        publishState()
    }

    private fun loadOrCreateIdentity() {
        if (identityFile.exists()) {
            val loaded = runCatching {
                val wrapped = identityFile.readBytes()
                val json = JSONObject(String(wrapper.unwrap(wrapped), Charsets.UTF_8))
                deviceId = json.getString("deviceId")
                keyCreatedAtMs = json.optLong("createdAt", System.currentTimeMillis())
                hybridKem = PqcCryptoEngine.HybridKemKeyPair(
                    publicKey = PqcCryptoEngine.HybridKemPublicKey(
                        mlKemPublic = PqcCryptoEngine.b64Decode(json.getString("kemPub")),
                        x25519Public = PqcCryptoEngine.b64Decode(json.getString("xPub")),
                    ),
                    mlKemPrivate = PqcCryptoEngine.b64Decode(json.getString("kemPriv")),
                    x25519Private = PqcCryptoEngine.b64Decode(json.getString("xPriv")),
                )
                mlDsa = PqcCryptoEngine.MlDsaKeyPair(
                    publicKey = PqcCryptoEngine.b64Decode(json.getString("mlDsaPub")),
                    privateKey = PqcCryptoEngine.b64Decode(json.getString("mlDsaPriv")),
                )
                slhDsa = PqcCryptoEngine.SlhDsaKeyPair(
                    publicKey = PqcCryptoEngine.b64Decode(json.getString("slhDsaPub")),
                    privateKey = PqcCryptoEngine.b64Decode(json.getString("slhDsaPriv")),
                )
                true
            }.getOrDefault(false)
            if (loaded) return
        }
        generateAndPersistIdentity()
    }

    private fun generateAndPersistIdentity() {
        hybridKem = PqcCryptoEngine.generateHybridKemKeyPair()
        mlDsa = PqcCryptoEngine.generateMlDsaKeyPair()
        slhDsa = PqcCryptoEngine.generateSlhDsaKeyPair()
        keyCreatedAtMs = System.currentTimeMillis()
        deviceId = "${deviceLabel.lowercase().replace(Regex("[^a-z0-9]+"), "-")}-${hybridKem.publicKey.fingerprint.takeLast(4).lowercase()}"

        val json = JSONObject().apply {
            put("deviceId", deviceId)
            put("createdAt", keyCreatedAtMs)
            put("kemPub", PqcCryptoEngine.b64Encode(hybridKem.publicKey.mlKemPublic))
            put("kemPriv", PqcCryptoEngine.b64Encode(hybridKem.mlKemPrivate))
            put("xPub", PqcCryptoEngine.b64Encode(hybridKem.publicKey.x25519Public))
            put("xPriv", PqcCryptoEngine.b64Encode(hybridKem.x25519Private))
            put("mlDsaPub", PqcCryptoEngine.b64Encode(mlDsa.publicKey))
            put("mlDsaPriv", PqcCryptoEngine.b64Encode(mlDsa.privateKey))
            put("slhDsaPub", PqcCryptoEngine.b64Encode(slhDsa.publicKey))
            put("slhDsaPriv", PqcCryptoEngine.b64Encode(slhDsa.privateKey))
        }
        val wrapped = wrapper.wrap(json.toString().toByteArray(Charsets.UTF_8))
        val tmp = File(storageDir, "pqc_identity_v2.enc.tmp")
        tmp.writeBytes(wrapped)
        tmp.renameTo(identityFile)
    }

    private fun loadPeers() {
        if (!peersFile.exists()) return
        runCatching {
            val arr = JSONArray(peersFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val peer = TrustedPqcPeer(
                    deviceId = o.getString("deviceId"),
                    displayName = o.getString("displayName"),
                    mlKemPublicB64 = o.getString("mlKemPublicB64"),
                    x25519PublicB64 = o.getString("x25519PublicB64"),
                    mlDsaPublicB64 = o.getString("mlDsaPublicB64"),
                    slhDsaPublicB64 = o.getString("slhDsaPublicB64"),
                    fingerprint = o.getString("fingerprint"),
                    pairedAtMs = o.optLong("pairedAtMs", 0L),
                )
                peers[peer.deviceId] = peer
            }
        }
    }

    private fun savePeers() {
        val arr = JSONArray()
        peers.values.sortedBy { it.displayName }.forEach { p ->
            arr.put(JSONObject().apply {
                put("deviceId", p.deviceId)
                put("displayName", p.displayName)
                put("mlKemPublicB64", p.mlKemPublicB64)
                put("x25519PublicB64", p.x25519PublicB64)
                put("mlDsaPublicB64", p.mlDsaPublicB64)
                put("slhDsaPublicB64", p.slhDsaPublicB64)
                put("fingerprint", p.fingerprint)
                put("pairedAtMs", p.pairedAtMs)
            })
        }
        peersFile.writeText(arr.toString(2), Charsets.UTF_8)
    }

    private fun publishState() {
        _trustedPeers.value = peers.values.sortedBy { it.displayName }
        _audit.value = PqcSecurityAudit(
            deviceId = deviceId,
            kemFingerprint = hybridKem.publicKey.fingerprint,
            mlDsaFingerprint = mlDsa.fingerprint,
            slhDsaFingerprint = slhDsa.fingerprint,
            keyCreatedAtMs = keyCreatedAtMs,
            hardwareBacked = wrapper.isHardwareBacked,
            strongBoxBacked = (wrapper as? StrongBoxPreferredKeyWrapper)?.isStrongBoxBacked == true,
            dbEncryptedSqlCipher = dbEncrypted,
            dbEncryptionDetail = dbDetail,
            trustedPeersCount = peers.size,
            verifiedManifestsCount = verifiedManifests,
        )
    }

    companion object {
        fun init(context: Context): PqcIdentityStore {
            val dir = File(context.applicationContext.filesDir, "pqc_identity")
            val wrapper = StrongBoxPreferredKeyWrapper(context.applicationContext)
            return PqcIdentityStore(dir, wrapper, DevicePlatform.deviceShortName)
        }

        fun createForTests(dir: File, label: String = "Test-Device"): PqcIdentityStore {
            val key = ByteArray(32) { (it * 13 + 7).toByte() }
            return PqcIdentityStore(dir, LocalAesVaultWrapper(key), label)
        }
    }
}
