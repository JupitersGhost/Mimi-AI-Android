package com.chirasu.mimiai.util

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.AppPreferences
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.network.FleetKeyManager
import com.chirasu.mimiai.network.FleetSsh
import com.chirasu.mimiai.network.FleetSshPool
import com.chirasu.mimiai.network.TailnetGuard
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Metadata read from `~/.mimi-ai/mimi-sync.meta` on the sync host. */
data class RemoteSyncMeta(
    val sourceDevice: String,
    val timestampMs: Long,
    val plainBytes: Long,
    val encryptedBytes: Long,
) {
    fun formatTimestamp(): String =
        SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(timestampMs))

    fun formatSize(): String {
        val kb = encryptedBytes / 1024.0
        return if (kb >= 1024.0) String.format(Locale.US, "%.1f MB", kb / 1024.0)
        else String.format(Locale.US, "%.0f KB", kb.coerceAtLeast(1.0))
    }
}

/**
 * End-to-end encrypted cross-device sync (e.g., Galaxy S25 Ultra ↔ Pixel 11 Pro XL) over
 * Hybrid-PQC Tailnet SSH/SFTP.
 *
 * - Exports the full Mimi-AI snapshot (characters, modes, memories, conversations, messages,
 *   routes, avatars, attachments, preferences — never cleartext SSH passwords or PQC Sudo Vault).
 * - Encrypts client-side with **AES-256-GCM** using a key derived from the user's Sync Passphrase
 *   via `PBKDF2WithHmacSHA256` (120,000 iterations, random 16-byte salt + 12-byte IV, header AAD).
 * - Stores `~/.mimi-ai/mimi-sync.enc` and `~/.mimi-ai/mimi-sync.meta` on a chosen Tailnet Linux host.
 */
object TailnetSyncManager {

    private val MAGIC = "MIMI_SYNC_V1".toByteArray(Charsets.US_ASCII) // 12 bytes
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val PBKDF2_ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128

    private const val REMOTE_DIR = ".mimi-ai"
    private const val REMOTE_ENC = "$REMOTE_DIR/mimi-sync.enc"
    private const val REMOTE_TMP = "$REMOTE_DIR/mimi-sync.enc.tmp"
    private const val REMOTE_META = "$REMOTE_DIR/mimi-sync.meta"

    private val rng = SecureRandom()

    /**
     * Encrypts [plainBytes] with [passphrase] into the `MIMI_SYNC_V1` authenticated envelope:
     * `[12B MAGIC][16B SALT][12B IV][AES-256-GCM ciphertext + 16B tag]`.
     */
    fun encryptBlob(plainBytes: ByteArray, passphrase: String): ByteArray {
        require(passphrase.length >= 6) { "Sync passphrase must be at least 6 characters." }
        val salt = ByteArray(SALT_LEN).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
        val key = deriveKey(passphrase, salt)
        val header = MAGIC + salt + iv

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(header)
        val ciphertext = cipher.doFinal(plainBytes)

        val out = ByteArray(header.size + ciphertext.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(ciphertext, 0, out, header.size, ciphertext.size)
        return out
    }

    /**
     * Verifies and decrypts a `MIMI_SYNC_V1` envelope with [passphrase].
     * Throws [IllegalArgumentException] on invalid format or wrong passphrase/tampered payload.
     */
    fun decryptBlob(blob: ByteArray, passphrase: String): ByteArray {
        val headerLen = MAGIC.size + SALT_LEN + IV_LEN
        require(blob.size > headerLen + 16) { "Remote sync file is corrupted or incomplete." }
        val magic = blob.copyOfRange(0, MAGIC.size)
        require(magic.contentEquals(MAGIC)) { "Unsupported sync file format." }

        val salt = blob.copyOfRange(MAGIC.size, MAGIC.size + SALT_LEN)
        val iv = blob.copyOfRange(MAGIC.size + SALT_LEN, headerLen)
        val header = blob.copyOfRange(0, headerLen)
        val ciphertext = blob.copyOfRange(headerLen, blob.size)
        val key = deriveKey(passphrase, salt)

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(header)
            cipher.doFinal(ciphertext)
        } catch (_: AEADBadTagException) {
            throw IllegalArgumentException("Decryption failed — check your sync passphrase (or file was modified).")
        } catch (e: Exception) {
            throw IllegalArgumentException("Decryption failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    /** Encrypts and pushes the local Mimi-AI snapshot to [node] over Hybrid-PQC SSH/SFTP. */
    suspend fun pushToHost(
        context: Context,
        node: FleetNode,
        passphrase: String,
        prefs: AppPreferences = AppGraph.preferences,
    ): RemoteSyncMeta = withContext(Dispatchers.IO) {
        require(TailnetGuard.isTailnetHost(node.ip)) { "Sync host ${node.ip} is outside Tailnet address space." }
        require(passphrase.length >= 6) { "Sync passphrase must be at least 6 characters." }

        val plainZip = BackupManager.exportToBytes(context)
        val encrypted = encryptBlob(plainZip, passphrase)
        val now = System.currentTimeMillis()
        val device = DevicePlatform.deviceShortName.replace('|', ' ')
        val meta = RemoteSyncMeta(
            sourceDevice = device,
            timestampMs = now,
            plainBytes = plainZip.size.toLong(),
            encryptedBytes = encrypted.size.toLong(),
        )
        val metaText = "${meta.sourceDevice}|${meta.timestampMs}|${meta.plainBytes}|${meta.encryptedBytes}\n"

        withSftp(context, node, prefs) { sftp ->
            ensureDir(sftp, REMOTE_DIR)
            ByteArrayInputStream(encrypted).use { input ->
                sftp.put(input, REMOTE_TMP, ChannelSftp.OVERWRITE)
            }
            runCatching { sftp.rm(REMOTE_ENC) }
            sftp.rename(REMOTE_TMP, REMOTE_ENC)
            ByteArrayInputStream(metaText.toByteArray(Charsets.UTF_8)).use { input ->
                sftp.put(input, REMOTE_META, ChannelSftp.OVERWRITE)
            }
        }
        prefs.setLastSyncSummary("Pushed from $device to ${node.hostname} (${meta.formatTimestamp()}, ${meta.formatSize()})")
        meta
    }

    /** Checks whether a remote encrypted snapshot exists on [node] and returns its metadata. */
    suspend fun checkRemote(
        context: Context,
        node: FleetNode,
        prefs: AppPreferences = AppGraph.preferences,
    ): RemoteSyncMeta? = withContext(Dispatchers.IO) {
        require(TailnetGuard.isTailnetHost(node.ip)) { "Sync host ${node.ip} is outside Tailnet address space." }
        withSftp(context, node, prefs) { sftp ->
            val baos = ByteArrayOutputStream()
            try {
                sftp.get(REMOTE_META, baos)
            } catch (e: SftpException) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return@withSftp null
                throw e
            }
            parseMeta(baos.toString(Charsets.UTF_8.name()))
        }
    }

    /** Downloads, decrypts, and restores the encrypted snapshot from [node] into this device. */
    suspend fun pullFromHost(
        context: Context,
        node: FleetNode,
        passphrase: String,
        prefs: AppPreferences = AppGraph.preferences,
    ): RemoteSyncMeta? = withContext(Dispatchers.IO) {
        require(TailnetGuard.isTailnetHost(node.ip)) { "Sync host ${node.ip} is outside Tailnet address space." }
        require(passphrase.length >= 6) { "Enter your sync passphrase (at least 6 characters)." }

        val (encBytes, meta) = withSftp(context, node, prefs) { sftp ->
            val encOut = ByteArrayOutputStream(64 * 1024)
            try {
                sftp.get(REMOTE_ENC, encOut)
            } catch (e: SftpException) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                    throw IllegalStateException("No encrypted sync snapshot found on ${node.hostname} yet. Push from another device first.")
                }
                throw e
            }
            val metaOut = ByteArrayOutputStream()
            val parsedMeta = runCatching {
                sftp.get(REMOTE_META, metaOut)
                parseMeta(metaOut.toString(Charsets.UTF_8.name()))
            }.getOrNull()
            encOut.toByteArray() to parsedMeta
        }

        // Decrypt and validate BEFORE touching the local database.
        val zipBytes = if (com.chirasu.mimiai.crypto.PqcCryptoEngine.isPeerEnvelope(encBytes)) {
            AppGraph.pqcIdentity.openFromPeer(encBytes).payload
        } else {
            decryptBlob(encBytes, passphrase)
        }
        BackupManager.importFromBytes(context, zipBytes)

        val summary = if (meta != null) {
            "Pulled from ${node.hostname} (saved by ${meta.sourceDevice} at ${meta.formatTimestamp()})"
        } else {
            "Pulled encrypted snapshot from ${node.hostname}"
        }
        prefs.setLastSyncSummary(summary)
        meta
    }

    /**
     * Zero-knowledge Hybrid PQC peer sync (NIST FIPS 203 ML-KEM-1024 + X25519 + FIPS 204 ML-DSA-65).
     * Signs the snapshot with this device's ML-DSA-65 identity key and hybrid-encrypts it exclusively
     * for [peerDeviceId]. Even the Tailnet relay host only ever sees opaque PQC ciphertext.
     */
    suspend fun pushPqcPeerSync(
        context: Context,
        node: FleetNode,
        peerDeviceId: String,
        prefs: AppPreferences = AppGraph.preferences,
    ): RemoteSyncMeta = withContext(Dispatchers.IO) {
        require(TailnetGuard.isTailnetHost(node.ip)) { "Sync host ${node.ip} is outside Tailnet address space." }
        val plainZip = BackupManager.exportToBytes(context)
        val sealed = AppGraph.pqcIdentity.sealForPeer(peerDeviceId, plainZip)
        val now = System.currentTimeMillis()
        val device = DevicePlatform.deviceShortName.replace('|', ' ')
        val meta = RemoteSyncMeta(
            sourceDevice = "$device [ML-KEM-1024+ML-DSA-65]",
            timestampMs = now,
            plainBytes = plainZip.size.toLong(),
            encryptedBytes = sealed.size.toLong(),
        )
        val metaText = "${meta.sourceDevice}|${meta.timestampMs}|${meta.plainBytes}|${meta.encryptedBytes}\n"
        withSftp(context, node, prefs) { sftp ->
            ensureDir(sftp, REMOTE_DIR)
            ByteArrayInputStream(sealed).use { input ->
                sftp.put(input, REMOTE_TMP, ChannelSftp.OVERWRITE)
            }
            runCatching { sftp.rm(REMOTE_ENC) }
            sftp.rename(REMOTE_TMP, REMOTE_ENC)
            ByteArrayInputStream(metaText.toByteArray(Charsets.UTF_8)).use { input ->
                sftp.put(input, REMOTE_META, ChannelSftp.OVERWRITE)
            }
        }
        prefs.setLastSyncSummary("PQC-sealed push from $device to ${node.hostname} (${meta.formatTimestamp()}, ${meta.formatSize()})")
        meta
    }

    /** Downloads, verifies ML-DSA-65 signature, decrypts ML-KEM-1024+X25519 envelope, and restores. */
    suspend fun pullPqcPeerSync(
        context: Context,
        node: FleetNode,
        prefs: AppPreferences = AppGraph.preferences,
    ): RemoteSyncMeta? = withContext(Dispatchers.IO) {
        require(TailnetGuard.isTailnetHost(node.ip)) { "Sync host ${node.ip} is outside Tailnet address space." }
        val (encBytes, meta) = withSftp(context, node, prefs) { sftp ->
            val encOut = ByteArrayOutputStream(64 * 1024)
            sftp.get(REMOTE_ENC, encOut)
            val metaOut = ByteArrayOutputStream()
            val parsedMeta = runCatching {
                sftp.get(REMOTE_META, metaOut)
                parseMeta(metaOut.toString(Charsets.UTF_8.name()))
            }.getOrNull()
            encOut.toByteArray() to parsedMeta
        }
        require(com.chirasu.mimiai.crypto.PqcCryptoEngine.isPeerEnvelope(encBytes)) {
            "Remote snapshot is passphrase-encrypted (v1); use Passphrase Pull instead."
        }
        val verified = AppGraph.pqcIdentity.openFromPeer(encBytes)
        BackupManager.importFromBytes(context, verified.payload)
        prefs.setLastSyncSummary("PQC-verified pull from ${verified.senderId} via ${node.hostname}")
        meta
    }

    data class MirrorSyncResult(
        val pulledFromPeer: Boolean,
        val senderId: String?,
        val mergeStats: BackupManager.MergeStats?,
        val pushedBytes: Long,
        val relayHost: String,
    )

    /**
     * 1-Tap Zero-Knowledge Bi-Directional PQC Mirror Sync (e.g., S25 Ultra <-> Pixel 11 Pro XL).
     *
     * Uses per-recipient mailboxes (`~/.mimi-ai/mirror-to-<deviceId>.pqc`) on the Tailnet Linux relay:
     * 1) Checks for an incoming PQC mailbox sealed for THIS device by a paired peer; if present,
     *    verifies ML-DSA-65 signature + decrypts ML-KEM-1024+X25519 and **conflict-safely merges**
     *    chats, messages, memories, and Knowledge Vault docs via [BackupManager.mergeFromBytes].
     * 2) Exports the merged local state, seals it exclusively for [peerDeviceId], and uploads it
     *    to the peer's mailbox so the other phone converges on its next sync.
     *
     * No database server is required — the relay node only ever holds opaque `MIMIPEER2` ciphertext.
     */
    suspend fun mirrorSyncPqc(
        context: Context,
        node: FleetNode,
        peerDeviceId: String,
        prefs: AppPreferences = AppGraph.preferences,
    ): MirrorSyncResult = withContext(Dispatchers.IO) {
        require(TailnetGuard.isTailnetHost(node.ip)) { "Sync host ${node.ip} is outside Tailnet address space." }
        val rawMyId = AppGraph.pqcIdentity.audit.value.deviceId.ifBlank { DevicePlatform.deviceShortName }
        val myId = rawMyId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val peerSafe = peerDeviceId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val myInbox = "$REMOTE_DIR/mirror-to-$myId.pqc"
        val peerInbox = "$REMOTE_DIR/mirror-to-$peerSafe.pqc"
        val peerInboxTmp = "$peerInbox.tmp"

        // Step 1: Pull incoming mailbox sealed for this device (if any)
        val incomingBytes: ByteArray? = withSftp(context, node, prefs) { sftp ->
            ensureDir(sftp, REMOTE_DIR)
            val baos = ByteArrayOutputStream(64 * 1024)
            try {
                sftp.get(myInbox, baos)
                baos.toByteArray()
            } catch (e: SftpException) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
            }
        }

        var pulled = false
        var senderId: String? = null
        var mergeStats: BackupManager.MergeStats? = null
        if (incomingBytes != null && com.chirasu.mimiai.crypto.PqcCryptoEngine.isPeerEnvelope(incomingBytes)) {
            val digestHex = java.security.MessageDigest.getInstance("SHA-256")
                .digest(incomingBytes)
                .joinToString("") { "%02x".format(it) }
            val lastHash = prefs.pqcLastConsumedInboxHash.first()
            if (digestHex != lastHash) {
                val verified = AppGraph.pqcIdentity.openFromPeer(incomingBytes)
                mergeStats = BackupManager.mergeFromBytes(context, verified.payload)
                prefs.setPqcLastConsumedInboxHash(digestHex)
                pulled = true
                senderId = verified.senderId
            }
        }

        // Step 2: Export merged snapshot, seal for peerDeviceId, and publish to peer mailbox
        val mergedZip = BackupManager.exportToBytes(context)
        val sealedForPeer = AppGraph.pqcIdentity.sealForPeer(peerDeviceId, mergedZip)
        withSftp(context, node, prefs) { sftp ->
            ensureDir(sftp, REMOTE_DIR)
            ByteArrayInputStream(sealedForPeer).use { input ->
                sftp.put(input, peerInboxTmp, ChannelSftp.OVERWRITE)
            }
            runCatching { sftp.rm(peerInbox) }
            sftp.rename(peerInboxTmp, peerInbox)
        }

        val summary = buildString {
            append("PQC Mirror Sync via ${node.hostname}")
            if (pulled && mergeStats != null) {
                append(" • Merged (${mergeStats.summary()})")
            }
            append(" • Pushed ${(sealedForPeer.size / 1024).coerceAtLeast(1)} KB sealed for $peerDeviceId")
        }
        prefs.setLastSyncSummary(summary)
        MirrorSyncResult(
            pulledFromPeer = pulled,
            senderId = senderId,
            mergeStats = mergeStats,
            pushedBytes = sealedForPeer.size.toLong(),
            relayHost = node.hostname,
        )
    }

    internal fun parseMeta(raw: String): RemoteSyncMeta? {
        val line = raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val parts = line.split('|')
        if (parts.size < 4) return null
        val device = parts[0].trim().ifBlank { "Unknown device" }
        val ts = parts[1].trim().toLongOrNull() ?: return null
        val plain = parts[2].trim().toLongOrNull() ?: 0L
        val enc = parts[3].trim().toLongOrNull() ?: 0L
        return RemoteSyncMeta(device, ts, plain, enc)
    }

    private fun ensureDir(sftp: ChannelSftp, dir: String) {
        try {
            sftp.stat(dir)
        } catch (_: SftpException) {
            runCatching { sftp.mkdir(dir) }
        }
    }

    internal suspend fun <T> withSftp(
        context: Context,
        node: FleetNode,
        prefs: AppPreferences = AppGraph.preferences,
        block: (ChannelSftp) -> T,
    ): T {
        val accounts = prefs.fleetNodeAccounts.first()
        val savedPass = prefs.fleetSshPassword.first()
        val explicitKey = prefs.fleetSshKey.first().trim()
        val sshPort = prefs.fleetSshPort.first().takeIf { it in 1..65535 } ?: 22
        val effectiveKey = explicitKey.ifBlank { FleetKeyManager.readExistingPrivateKey(context) }
        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val authMode = if (effectiveKey.isNotBlank()) "key" else "pass"

        if (effectiveKey.isBlank() && savedPass.isBlank()) {
            throw IllegalStateException("No SSH key or fleet password configured. Set up SSH credentials in Constellation → SSH & Keys.")
        }

        return FleetSshPool.withSession(
            node = node,
            user = user,
            port = sshPort,
            authMode = authMode,
            connector = {
                if (effectiveKey.isNotBlank()) {
                    runCatching {
                        FleetSsh.openSession(node, user, sshPort, password = null, privateKey = effectiveKey, timeoutMs = 8_000)
                    }.getOrElse { e ->
                        if (savedPass.isNotBlank() && FleetSsh.isAuthFailure(e)) {
                            FleetSsh.openSession(node, user, sshPort, password = savedPass, privateKey = null, timeoutMs = 8_000)
                        } else {
                            throw e
                        }
                    }
                } else {
                    FleetSsh.openSession(node, user, sshPort, password = savedPass, privateKey = null, timeoutMs = 8_000)
                }
            },
        ) { session, _ ->
            val sftp = session.openChannel("sftp") as ChannelSftp
            try {
                sftp.connect(10_000)
                TailnetGuard.recordReachable("${node.ip}:$sshPort")
                block(sftp)
            } finally {
                runCatching { sftp.disconnect() }
            }
        }
    }
}
