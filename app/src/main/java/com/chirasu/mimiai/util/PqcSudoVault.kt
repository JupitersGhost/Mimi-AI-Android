package com.chirasu.mimiai.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Snapshot of the PQC-Encrypted Sudo Vault state for Constellation UI display. */
data class PqcVaultStatus(
    val algorithm: String = "ML-KEM-768 + HKDF-SHA256 + AES-256-GCM",
    val publicKeyFingerprint: String = "",
    val storedHosts: Set<String> = emptySet(),
    val hasFleetDefault: Boolean = false,
    val hardwareBacked: Boolean = false,
) {
    val totalEntries: Int get() = storedHosts.size + if (hasFleetDefault) 1 else 0
}

/** Wraps/unwraps the vault's ML-KEM-768 private key at rest (AndroidKeyStore in prod, AES key in JVM tests). */
interface VaultKeyWrapper {
    val isHardwareBacked: Boolean
    fun wrap(plaintext: ByteArray): ByteArray
    fun unwrap(wrapped: ByteArray): ByteArray
}

/** Android Keystore (TEE / StrongBox) AES-256-GCM wrapper for the ML-KEM-768 root private key. */
class AndroidKeystoreVaultWrapper(
    private val alias: String = "mimi_pqc_sudo_vault_root_v1",
) : VaultKeyWrapper {
    override val isHardwareBacked: Boolean = true

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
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
        require(wrapped.size > 12) { "Corrupted wrapped vault key" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, wrapped, 0, 12))
        return cipher.doFinal(wrapped, 12, wrapped.size - 12)
    }
}

/** Pure-JVM AES-256-GCM wrapper used when AndroidKeyStore is unavailable (unit tests). */
class LocalAesVaultWrapper(private val rawKey: ByteArray) : VaultKeyWrapper {
    override val isHardwareBacked: Boolean = false
    private val random = SecureRandom()

    override fun wrap(plaintext: ByteArray): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(rawKey, "AES"), GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(plaintext)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        require(wrapped.size > 12) { "Corrupted wrapped vault key" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(rawKey, "AES"), GCMParameterSpec(128, wrapped, 0, 12))
        return cipher.doFinal(wrapped, 12, wrapped.size - 12)
    }
}

private data class SealedVaultEntry(
    val version: String,
    val alg: String,
    val scope: String,
    val kemCtB64: String,
    val saltB64: String,
    val ivB64: String,
    val ctB64: String,
    val updatedAt: Long,
)

/**
 * Post-Quantum Encrypted Sudo Password Vault.
 *
 * Uses **FIPS 203 ML-KEM-768** (NIST Level 3 post-quantum KEM) via BouncyCastle 1.80 to
 * encapsulate a fresh 256-bit shared secret per entry, mixes it through **HKDF-SHA256** with
 * a random 256-bit salt and scope domain separator, and encrypts each sudo password with
 * **AES-256-GCM** using scope-bound AAD (`"v1:mlkem768:<scope>"`) so entries cannot be
 * tampered with or transplanted across hosts.
 *
 * The ML-KEM-768 private key itself is wrapped at rest by an Android Keystore (TEE/StrongBox)
 * non-exportable AES-256-GCM root key. Vault entries are never exported in cleartext backups.
 */
class PqcSudoVault internal constructor(
    private val vaultDir: File,
    private val keyWrapper: VaultKeyWrapper,
) {
    private val lock = Any()
    private val random = SecureRandom()
    private val pubFile = File(vaultDir, "mlkem768_pub.bin")
    private val privFile = File(vaultDir, "mlkem768_priv.enc")
    private val entriesFile = File(vaultDir, "entries.tsv")

    private var cachedPub: MLKEMPublicKeyParameters? = null
    private var cachedFingerprint: String = ""

    private val _status = MutableStateFlow(PqcVaultStatus(hardwareBacked = keyWrapper.isHardwareBacked))
    val status: StateFlow<PqcVaultStatus> = _status.asStateFlow()

    init {
        vaultDir.mkdirs()
        synchronized(lock) {
            ensureKeyPairLocked()
            refreshStatusLocked()
        }
    }

    /** Stores a sudo password for a specific [hostname] (or [FLEET_DEFAULT_SCOPE] if blank). */
    fun storePassword(hostname: String, password: String) {
        if (password.isBlank()) return
        val scope = normalizeScope(hostname)
        synchronized(lock) {
            val pub = ensureKeyPairLocked()
            val entry = sealEntryWithPublicKey(pub, scope, password)
            val store = readStoreLocked()
            store[scope] = entry
            writeStoreAtomicLocked(store)
            refreshStatusLocked(store)
        }
    }

    /** Stores the default fleet-wide sudo password inside the PQC vault. */
    fun storeFleetDefault(password: String) = storePassword(FLEET_DEFAULT_SCOPE, password)

    /**
     * Retrieves and decrypts the sudo password for [hostname]:
     * checks the per-node PQC vault entry first, then falls back to [FLEET_DEFAULT_SCOPE].
     * Returns `null` if no entry exists or decryption/AAD verification fails.
     */
    fun getPasswordForNode(hostname: String): String? {
        synchronized(lock) {
            val store = readStoreLocked()
            val nodeScope = normalizeScope(hostname)
            val exact = store[nodeScope]?.let { decryptEntryLocked(nodeScope, it) }
            if (!exact.isNullOrBlank()) return exact
            if (nodeScope != FLEET_DEFAULT_SCOPE) {
                return store[FLEET_DEFAULT_SCOPE]?.let { decryptEntryLocked(FLEET_DEFAULT_SCOPE, it) }
            }
            return null
        }
    }

    /** Returns true if a dedicated PQC vault entry exists for [hostname]. */
    fun hasNodeEntry(hostname: String): Boolean =
        normalizeScope(hostname) in _status.value.storedHosts

    /** Removes a single node's sudo entry (or fleet default if [FLEET_DEFAULT_SCOPE]). */
    fun removeEntry(hostname: String) {
        val scope = normalizeScope(hostname)
        synchronized(lock) {
            val store = readStoreLocked()
            store.remove(scope)
            writeStoreAtomicLocked(store)
            refreshStatusLocked(store)
        }
    }

    /** Wipes every stored sudo password from the PQC vault. */
    fun clearAll() {
        synchronized(lock) {
            writeStoreAtomicLocked(linkedMapOf())
            refreshStatusLocked(linkedMapOf())
        }
    }

    /**
     * Generates a fresh ML-KEM-768 keypair and transparently re-encapsulates all existing vault
     * entries in memory FIRST, then atomically commits the new keypair & entries so a crash
     * mid-rotation can never lose stored entries.
     */
    fun rotateKeyPair() {
        synchronized(lock) {
            val store = readStoreLocked()
            val recovered = linkedMapOf<String, String>()
            store.forEach { (scope, entry) ->
                decryptEntryLocked(scope, entry)?.let { recovered[scope] = it }
            }
            val (newPub, newPubBytes, newWrappedPriv) = generateNewKeyPair()
            val resealed = linkedMapOf<String, SealedVaultEntry>()
            recovered.forEach { (scope, pw) ->
                resealed[scope] = sealEntryWithPublicKey(newPub, scope, pw)
            }
            writeBytesAtomic(pubFile, newPubBytes)
            writeBytesAtomic(privFile, newWrappedPriv)
            writeStoreAtomicLocked(resealed)
            cachedPub = newPub
            cachedFingerprint = fingerprint(newPubBytes)
            refreshStatusLocked(resealed)
        }
    }

    private fun sealEntryWithPublicKey(pub: MLKEMPublicKeyParameters, scope: String, password: String): SealedVaultEntry {
        val kemGen = MLKEMGenerator(random)
        val encap = kemGen.generateEncapsulated(pub)
        val kemCt = encap.encapsulation
        val pqcSecret = encap.secret
        val salt = ByteArray(32).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val plainBytes = password.toByteArray(Charsets.UTF_8)
        var cek: ByteArray? = null
        try {
            cek = deriveCek(pqcSecret, salt, scope)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aadFor(scope))
            val ct = cipher.doFinal(plainBytes)

            val b64 = Base64.getEncoder()
            return SealedVaultEntry(
                version = "v1",
                alg = ALGORITHM_LABEL,
                scope = scope,
                kemCtB64 = b64.encodeToString(kemCt),
                saltB64 = b64.encodeToString(salt),
                ivB64 = b64.encodeToString(iv),
                ctB64 = b64.encodeToString(ct),
                updatedAt = System.currentTimeMillis(),
            )
        } finally {
            Arrays.fill(plainBytes, 0)
            Arrays.fill(pqcSecret, 0)
            cek?.let { Arrays.fill(it, 0) }
        }
    }

    private fun generateNewKeyPair(): Triple<MLKEMPublicKeyParameters, ByteArray, ByteArray> {
        val kpg = MLKEMKeyPairGenerator()
        kpg.init(MLKEMKeyGenerationParameters(random, MLKEMParameters.ml_kem_768))
        val pair = kpg.generateKeyPair()
        val pub = pair.public as MLKEMPublicKeyParameters
        val priv = pair.private as MLKEMPrivateKeyParameters
        val pubBytes = pub.encoded
        val privBytes = priv.encoded
        return try {
            val wrappedPriv = keyWrapper.wrap(privBytes)
            Triple(pub, pubBytes, wrappedPriv)
        } finally {
            Arrays.fill(privBytes, 0)
        }
    }

    private fun decryptEntryLocked(expectedScope: String, entry: SealedVaultEntry): String? {
        val priv = loadPrivateKeyLocked() ?: return null
        val b64 = Base64.getDecoder()
        val kemCt = runCatching { b64.decode(entry.kemCtB64) }.getOrNull() ?: return null
        val salt = runCatching { b64.decode(entry.saltB64) }.getOrNull() ?: return null
        val iv = runCatching { b64.decode(entry.ivB64) }.getOrNull() ?: return null
        val ct = runCatching { b64.decode(entry.ctB64) }.getOrNull() ?: return null
        if (kemCt.isEmpty() || salt.size != 32 || iv.size != 12 || ct.isEmpty()) return null

        var pqcSecret: ByteArray? = null
        var cek: ByteArray? = null
        var plain: ByteArray? = null
        return try {
            pqcSecret = MLKEMExtractor(priv).extractSecret(kemCt)
            cek = deriveCek(pqcSecret, salt, expectedScope)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aadFor(expectedScope))
            plain = cipher.doFinal(ct)
            String(plain, Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        } finally {
            pqcSecret?.let { Arrays.fill(it, 0) }
            cek?.let { Arrays.fill(it, 0) }
            plain?.let { Arrays.fill(it, 0) }
        }
    }

    private fun ensureKeyPairLocked(): MLKEMPublicKeyParameters {
        cachedPub?.let { cached ->
            if (loadPrivateKeyLocked() != null) return cached
            cachedPub = null
        }
        if (pubFile.exists() && privFile.exists() && loadPrivateKeyLocked() != null) {
            val loaded = runCatching {
                val pubBytes = pubFile.readBytes()
                val pub = MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, pubBytes)
                cachedPub = pub
                cachedFingerprint = fingerprint(pubBytes)
                pub
            }.getOrNull()
            if (loaded != null) return loaded
        }
        val (pub, pubBytes, wrappedPriv) = generateNewKeyPair()
        writeBytesAtomic(pubFile, pubBytes)
        writeBytesAtomic(privFile, wrappedPriv)
        cachedPub = pub
        cachedFingerprint = fingerprint(pubBytes)
        return pub
    }

    private fun loadPrivateKeyLocked(): MLKEMPrivateKeyParameters? {
        if (!privFile.exists()) return null
        var rawPriv: ByteArray? = null
        return try {
            rawPriv = keyWrapper.unwrap(privFile.readBytes())
            MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, rawPriv)
        } catch (_: Throwable) {
            null
        } finally {
            rawPriv?.let { Arrays.fill(it, 0) }
        }
    }

    private fun deriveCek(pqcSecret: ByteArray, salt: ByteArray, scope: String): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA256Digest())
        hkdf.init(HKDFParameters(pqcSecret, salt, "MIMI-PQC-SUDO-VAULT-V1|$scope".toByteArray(Charsets.UTF_8)))
        return ByteArray(32).also { hkdf.generateBytes(it, 0, it.size) }
    }

    private fun aadFor(scope: String): ByteArray = "v1:mlkem768:$scope".toByteArray(Charsets.UTF_8)

    private fun fingerprint(pubBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(pubBytes)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest).take(22)
    }

    private fun normalizeScope(hostname: String): String =
        hostname.trim().lowercase().replace(Regex("[\\t\\r\\n]"), "").ifBlank { FLEET_DEFAULT_SCOPE }

    private fun readStoreLocked(): LinkedHashMap<String, SealedVaultEntry> {
        val out = linkedMapOf<String, SealedVaultEntry>()
        if (!entriesFile.exists()) return out
        runCatching {
            entriesFile.readLines(Charsets.UTF_8).forEach { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEach
                val cols = line.split('\t')
                if (cols.size >= 8) {
                    val scope = cols[2]
                    out[scope] = SealedVaultEntry(
                        version = cols[0],
                        alg = cols[1],
                        scope = scope,
                        kemCtB64 = cols[3],
                        saltB64 = cols[4],
                        ivB64 = cols[5],
                        ctB64 = cols[6],
                        updatedAt = cols[7].toLongOrNull() ?: 0L,
                    )
                }
            }
        }
        return out
    }

    private fun writeStoreAtomicLocked(store: Map<String, SealedVaultEntry>) {
        val sb = StringBuilder("# MIMI PQC SUDO VAULT v1 (ML-KEM-768 + HKDF-SHA256 + AES-256-GCM)\n")
        store.values.forEach { e ->
            sb.append(e.version).append('\t')
                .append(e.alg).append('\t')
                .append(e.scope).append('\t')
                .append(e.kemCtB64).append('\t')
                .append(e.saltB64).append('\t')
                .append(e.ivB64).append('\t')
                .append(e.ctB64).append('\t')
                .append(e.updatedAt).append('\n')
        }
        writeBytesAtomic(entriesFile, sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesAtomic(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun refreshStatusLocked(store: Map<String, SealedVaultEntry> = readStoreLocked()) {
        val hosts = linkedSetOf<String>()
        var hasDefault = false
        store.keys.forEach { k ->
            if (k == FLEET_DEFAULT_SCOPE) hasDefault = true else hosts += k
        }
        _status.value = PqcVaultStatus(
            algorithm = ALGORITHM_LABEL,
            publicKeyFingerprint = cachedFingerprint,
            storedHosts = hosts,
            hasFleetDefault = hasDefault,
            hardwareBacked = keyWrapper.isHardwareBacked,
        )
    }

    companion object {
        const val FLEET_DEFAULT_SCOPE = "__fleet_default__"
        const val ALGORITHM_LABEL = "ML-KEM-768 + HKDF-SHA256 + AES-256-GCM"

        @Volatile
        private var instance: PqcSudoVault? = null

        fun init(context: Context): PqcSudoVault {
            instance?.let { return it }
            val dir = File(context.applicationContext.filesDir, "pqc_vault")
            return synchronized(this) {
                instance ?: PqcSudoVault(dir, AndroidKeystoreVaultWrapper()).also { instance = it }
            }
        }

        fun sharedOrNull(): PqcSudoVault? = instance

        /** Creates an isolated vault backed by a local AES wrapper (for pure-JVM unit tests). */
        internal fun createForTest(dir: File): PqcSudoVault {
            val testKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return PqcSudoVault(dir, LocalAesVaultWrapper(testKey))
        }
    }
}
