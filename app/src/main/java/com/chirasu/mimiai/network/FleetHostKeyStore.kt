package com.chirasu.mimiai.network

import android.content.Context
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * A pinned SSH host key recorded via Trust-On-First-Use (TOFU).
 */
data class PinnedHostKey(
    val host: String,
    val keyType: String,
    val base64Key: String,
    val sha256Fingerprint: String,
    val firstSeenAt: Long,
)

/**
 * Details of a detected SSH host-key mismatch (possible MITM or rebuilt node).
 */
data class HostKeyMismatch(
    val host: String,
    val expectedType: String,
    val expectedFingerprint: String,
    val actualType: String,
    val actualFingerprint: String,
    val detectedAt: Long,
)

/**
 * Trust-On-First-Use (TOFU) [HostKeyRepository] for JSch.
 *
 * - First connection to a host pins its host key and returns [HostKeyRepository.OK].
 * - Subsequent connections verify the exact key bytes in constant time; matching keys return [HostKeyRepository.OK].
 * - Any mismatch (including algorithm downgrade, e.g. ssh-ed25519 -> ssh-rsa) records a [HostKeyMismatch]
 *   and returns [HostKeyRepository.CHANGED], causing JSch to abort the handshake immediately.
 *
 * Persisted as a human-readable tab-separated file (`fleet_keys/known_hosts.tsv`) so it has zero
 * Android runtime dependencies and can be exercised directly in plain JVM unit tests.
 */
class FleetHostKeyStore(
    private val storageFile: File? = null,
) : HostKeyRepository {

    private val lock = Any()
    private val pins = ConcurrentHashMap<String, PinnedHostKey>()
    private val mismatches = ConcurrentHashMap<String, HostKeyMismatch>()

    private val _pinnedKeys = MutableStateFlow<Map<String, PinnedHostKey>>(emptyMap())
    val pinnedKeys: StateFlow<Map<String, PinnedHostKey>> = _pinnedKeys

    private val _lastMismatches = MutableStateFlow<Map<String, HostKeyMismatch>>(emptyMap())
    val lastMismatches: StateFlow<Map<String, HostKeyMismatch>> = _lastMismatches

    init {
        loadFromDisk()
    }

    override fun check(host: String?, key: ByteArray?): Int {
        if (host.isNullOrBlank() || key == null || key.isEmpty()) return HostKeyRepository.NOT_INCLUDED
        val normalizedHost = normalizeHost(host)
        val actualType = parseKeyType(key)
        val actualB64 = Base64.getEncoder().encodeToString(key)
        val actualFp = sha256Fingerprint(key)

        synchronized(lock) {
            val existing = pins[normalizedHost]
            if (existing == null) {
                val pinned = PinnedHostKey(
                    host = normalizedHost,
                    keyType = actualType,
                    base64Key = actualB64,
                    sha256Fingerprint = actualFp,
                    firstSeenAt = System.currentTimeMillis(),
                )
                pins[normalizedHost] = pinned
                mismatches.remove(normalizedHost)
                publishLocked()
                saveToDiskLocked()
                return HostKeyRepository.OK
            }

            val expectedBytes = runCatching { Base64.getDecoder().decode(existing.base64Key) }.getOrNull()
            val matches = expectedBytes != null &&
                MessageDigest.isEqual(expectedBytes, key) &&
                existing.keyType == actualType

            return if (matches) {
                mismatches.remove(normalizedHost)
                publishLocked()
                HostKeyRepository.OK
            } else {
                mismatches[normalizedHost] = HostKeyMismatch(
                    host = normalizedHost,
                    expectedType = existing.keyType,
                    expectedFingerprint = existing.sha256Fingerprint,
                    actualType = actualType,
                    actualFingerprint = actualFp,
                    detectedAt = System.currentTimeMillis(),
                )
                publishLocked()
                HostKeyRepository.CHANGED
            }
        }
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) {
        if (hostkey == null) return
        val normalizedHost = normalizeHost(hostkey.host ?: return)
        val raw = runCatching { Base64.getDecoder().decode(hostkey.key) }.getOrNull() ?: return
        synchronized(lock) {
            pins[normalizedHost] = PinnedHostKey(
                host = normalizedHost,
                keyType = hostkey.type.ifBlank { parseKeyType(raw) },
                base64Key = hostkey.key,
                sha256Fingerprint = sha256Fingerprint(raw),
                firstSeenAt = System.currentTimeMillis(),
            )
            mismatches.remove(normalizedHost)
            publishLocked()
            saveToDiskLocked()
        }
    }

    override fun remove(host: String?, type: String?) {
        if (host.isNullOrBlank()) return
        clearPin(host)
    }

    override fun remove(host: String?, type: String?, key: ByteArray?) {
        if (host.isNullOrBlank()) return
        clearPin(host)
    }

    override fun getKnownHostsRepositoryID(): String = storageFile?.absolutePath ?: "mimi-tofu-memory"

    override fun getHostKey(): Array<HostKey> = pins.values.mapNotNull { toJschHostKey(it) }.toTypedArray()

    override fun getHostKey(host: String?, type: String?): Array<HostKey> {
        if (host.isNullOrBlank()) return emptyArray()
        val entry = pins[normalizeHost(host)] ?: return emptyArray()
        if (!type.isNullOrBlank() && !entry.keyType.equals(type, ignoreCase = true)) return emptyArray()
        return toJschHostKey(entry)?.let { arrayOf(it) } ?: emptyArray()
    }

    fun getPin(host: String): PinnedHostKey? = pins[normalizeHost(host)]

    fun getPinFor(ip: String, port: Int = 22): PinnedHostKey? {
        val key = if (port == 22) normalizeHost(ip) else "[${normalizeHost(ip)}]:$port"
        return pins[key] ?: pins[normalizeHost(ip)]
    }

    fun getMismatch(host: String): HostKeyMismatch? = mismatches[normalizeHost(host)]

    fun getMismatchFor(ip: String, port: Int = 22): HostKeyMismatch? {
        val key = if (port == 22) normalizeHost(ip) else "[${normalizeHost(ip)}]:$port"
        return mismatches[key] ?: mismatches[normalizeHost(ip)]
    }

    /** Removes a pinned key so the next connection re-learns it via TOFU (e.g. after an OS reinstall). */
    fun clearPin(host: String): Boolean = synchronized(lock) {
        val norm = normalizeHost(host)
        val removed = pins.remove(norm) != null
        val clearedMismatch = mismatches.remove(norm) != null
        if (removed || clearedMismatch) {
            publishLocked()
            saveToDiskLocked()
        }
        removed
    }

    /** Removes all pins/mismatches for [ip] on any port (`ip` and `[ip]:port`). */
    fun clearPinsForIp(ip: String): Boolean = synchronized(lock) {
        val norm = normalizeHost(ip)
        val prefix = "[$norm]:"
        val pinKeys = pins.keys.filter { it == norm || it.startsWith(prefix) }
        val mismatchKeys = mismatches.keys.filter { it == norm || it.startsWith(prefix) }
        pinKeys.forEach { pins.remove(it) }
        mismatchKeys.forEach { mismatches.remove(it) }
        val changed = pinKeys.isNotEmpty() || mismatchKeys.isNotEmpty()
        if (changed) {
            publishLocked()
            saveToDiskLocked()
        }
        pinKeys.isNotEmpty()
    }

    fun clearAll() = synchronized(lock) {
        pins.clear()
        mismatches.clear()
        publishLocked()
        saveToDiskLocked()
    }

    /** Exports all TOFU SSH host key pins in TSV format for encrypted cross-device backup/sync. */
    fun exportTsv(): String = synchronized(lock) {
        buildString {
            append("# Mimi-AI TOFU SSH host key pins (host\\ttype\\tbase64\\tsha256\\tfirstSeenMs)\n")
            pins.values.sortedBy { it.host }.forEach { p ->
                append(p.host).append('\t')
                    .append(p.keyType).append('\t')
                    .append(p.base64Key).append('\t')
                    .append(p.sha256Fingerprint).append('\t')
                    .append(p.firstSeenAt).append('\n')
            }
        }
    }

    /**
     * Merges TOFU pins from [tsv] without overwriting already-pinned local hosts (preserves
     * local TOFU security guarantees while sharing known pins between Pixel and S25 Ultra).
     * Returns the number of newly added pins.
     */
    fun mergeTsv(tsv: String): Int = synchronized(lock) {
        var added = 0
        tsv.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isBlank() || trimmed.startsWith("#")) return@forEach
            val parts = trimmed.split('\t')
            if (parts.size >= 4) {
                val host = normalizeHost(parts[0])
                val type = parts[1].trim()
                val b64 = parts[2].trim()
                val fp = parts[3].trim()
                val seen = parts.getOrNull(4)?.toLongOrNull() ?: System.currentTimeMillis()
                if (host.isNotBlank() && b64.isNotBlank() && !pins.containsKey(host)) {
                    pins[host] = PinnedHostKey(host, type, b64, fp, seen)
                    added++
                }
            }
        }
        if (added > 0) {
            publishLocked()
            saveToDiskLocked()
        }
        added
    }

    private fun publishLocked() {
        _pinnedKeys.value = pins.toMap()
        _lastMismatches.value = mismatches.toMap()
    }

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.exists()) return
        synchronized(lock) {
            runCatching {
                file.readLines(Charsets.UTF_8).forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isBlank() || trimmed.startsWith("#")) return@forEach
                    val parts = trimmed.split('\t')
                    if (parts.size >= 4) {
                        val host = normalizeHost(parts[0])
                        val type = parts[1].trim()
                        val b64 = parts[2].trim()
                        val fp = parts[3].trim()
                        val seen = parts.getOrNull(4)?.toLongOrNull() ?: System.currentTimeMillis()
                        if (host.isNotBlank() && b64.isNotBlank()) {
                            pins[host] = PinnedHostKey(host, type, b64, fp, seen)
                        }
                    }
                }
            }
            publishLocked()
        }
    }

    private fun saveToDiskLocked() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val body = buildString {
                append("# Mimi-AI TOFU SSH host key pins (host\\ttype\\tbase64\\tsha256\\tfirstSeenMs)\n")
                pins.values.sortedBy { it.host }.forEach { p ->
                    append(p.host).append('\t')
                        .append(p.keyType).append('\t')
                        .append(p.base64Key).append('\t')
                        .append(p.sha256Fingerprint).append('\t')
                        .append(p.firstSeenAt).append('\n')
                }
            }
            tmp.writeText(body, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(body, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun toJschHostKey(pin: PinnedHostKey): HostKey? = runCatching {
        val raw = Base64.getDecoder().decode(pin.base64Key)
        HostKey(pin.host, raw)
    }.getOrNull()

    companion object {
        @Volatile
        private var sharedInstance: FleetHostKeyStore? = null

        /** Initializes the process-wide TOFU store backed by `filesDir/fleet_keys/known_hosts.tsv`. */
        fun init(context: Context): FleetHostKeyStore {
            val file = File(File(context.filesDir, "fleet_keys"), "known_hosts.tsv")
            val current = sharedInstance
            if (current != null && current.storageFile != null) return current
            return synchronized(this) {
                val existing = sharedInstance
                if (existing != null && existing.storageFile != null) {
                    existing
                } else {
                    val diskStore = FleetHostKeyStore(file)
                    // Preserve any pins learned before init() ran.
                    existing?.pins?.forEach { (host, pin) ->
                        diskStore.pins.putIfAbsent(host, pin)
                    }
                    if (existing != null && existing.pins.isNotEmpty()) {
                        synchronized(diskStore.lock) {
                            diskStore.publishLocked()
                            diskStore.saveToDiskLocked()
                        }
                    }
                    sharedInstance = diskStore
                    diskStore
                }
            }
        }

        /** Returns the initialized disk-backed store, or an in-memory fallback (used in JVM tests). */
        fun shared(): FleetHostKeyStore =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: FleetHostKeyStore(null).also { sharedInstance = it }
            }

        /** Normalizes `[100.64.99.6]:2222` or `100.64.99.6` consistently. */
        fun normalizeHost(raw: String): String = raw.trim().lowercase()

        /** Parses the SSH wire-format key algorithm string at the front of [keyBytes]. */
        fun parseKeyType(keyBytes: ByteArray): String {
            if (keyBytes.size < 4) return "unknown"
            val len = ByteBuffer.wrap(keyBytes, 0, 4).int
            if (len <= 0 || len > 128 || 4 + len > keyBytes.size) return "unknown"
            return String(keyBytes, 4, len, Charsets.US_ASCII)
        }

        /** Computes OpenSSH-style `SHA256:<unpadded-base64>` host-key fingerprint. */
        fun sha256Fingerprint(keyBytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
            val b64 = Base64.getEncoder().withoutPadding().encodeToString(digest)
            return "SHA256:$b64"
        }
    }
}
