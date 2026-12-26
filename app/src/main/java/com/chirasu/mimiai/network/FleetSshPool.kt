package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.FleetNode
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight idle-TTL SSH session pool for Constellation commands and telemetry probes.
 *
 * Benefits:
 * - Avoids paying a full TCP + PQC KEX + auth handshake on every repeated probe or command
 *   (especially noticeable over Tailscale DERP relays).
 * - Reference-counts active callers per session so TTL eviction never disconnects a session
 *   mid-command.
 * - Automatically retries once with a fresh session if a reused session dropped between uses.
 * - Supports explicit per-host invalidation before/after reboots, key deployments, or pin resets.
 */
object FleetSshPool {

    private const val IDLE_TTL_MS = 75_000L
    private const val MAX_POOL_SIZE = 16

    private data class PoolKey(
        val ip: String,
        val port: Int,
        val user: String,
        val authMode: String,
        val pqcOnly: Boolean,
    )

    private class PooledEntry(
        val key: PoolKey,
        val session: Session,
        val crypto: SshCryptoInfo,
        @Volatile var lastUsedMs: Long = System.currentTimeMillis(),
        val activeUsers: AtomicInteger = AtomicInteger(0),
        @Volatile var retired: Boolean = false,
    )

    private val entries = ConcurrentHashMap<PoolKey, PooledEntry>()
    private val keyLocks = ConcurrentHashMap<PoolKey, Any>()

    /**
     * Borrows a connected SSH session (creating one via [connector] if none is pooled), runs [block],
     * and returns the session to the pool. If [block] fails with a transport/disconnect error on a
     * reused session, evicts that session and retries once on a fresh connection.
     */
    fun <T> withSession(
        node: FleetNode,
        user: String,
        port: Int,
        authMode: String,
        pqcOnly: Boolean = false,
        connector: () -> Session,
        block: (Session, SshCryptoInfo) -> T,
    ): T {
        evictExpired()
        val key = PoolKey(node.ip, port, user, authMode, pqcOnly)
        val (entry, wasReused) = acquire(key, node.hostname, connector)
        return try {
            block(entry.session, entry.crypto)
        } catch (e: Exception) {
            if (wasReused && isTransportDrop(e)) {
                retireAndRemove(key, entry)
                val (fresh, _) = acquire(key, node.hostname, connector)
                try {
                    block(fresh.session, fresh.crypto)
                } catch (retryErr: Exception) {
                    if (isTransportDrop(retryErr)) retireAndRemove(key, fresh)
                    throw retryErr
                } finally {
                    release(fresh)
                }
            } else {
                if (isTransportDrop(e)) retireAndRemove(key, entry)
                throw e
            }
        } finally {
            release(entry)
        }
    }

    /** Disconnects and removes all pooled sessions targeting [ip] (e.g. before reboot or key deploy). */
    fun invalidateHost(ip: String) {
        val matching = entries.entries.filter { it.key.ip == ip }
        matching.forEach { (k, entry) ->
            retireAndRemove(k, entry, forceDisconnect = true)
        }
    }

    /** Disconnects and clears every pooled session (e.g. on VPN disconnect). */
    fun invalidateAll() {
        val snapshot = entries.entries.toList()
        entries.clear()
        snapshot.forEach { (_, entry) ->
            entry.retired = true
            runCatching { entry.session.disconnect() }
        }
    }

    /** Number of currently connected pooled sessions (for diagnostics/tests). */
    fun activeSessionCount(): Int = entries.values.count { !it.retired && it.session.isConnected }

    private fun acquire(
        key: PoolKey,
        hostname: String,
        connector: () -> Session,
    ): Pair<PooledEntry, Boolean> {
        // Evict idle LRU entries before taking any per-key lock so no thread ever holds two keyLocks (deadlock-free).
        enforceCapacity(excludeKey = key)
        val lock = keyLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val existing = entries[key]
            if (existing != null && !existing.retired && existing.session.isConnected &&
                (now - existing.lastUsedMs) < IDLE_TTL_MS
            ) {
                existing.activeUsers.incrementAndGet()
                existing.lastUsedMs = now
                return existing to true
            }
            if (existing != null) {
                entries.remove(key, existing)
                existing.retired = true
                if (existing.activeUsers.get() == 0) {
                    runCatching { existing.session.disconnect() }
                }
            }

            val session = connector()
            val crypto = FleetSsh.inspectAndRecordCrypto(hostname, session)
            val created = PooledEntry(key, session, crypto, lastUsedMs = System.currentTimeMillis())
            created.activeUsers.incrementAndGet()
            entries[key] = created
            return created to false
        }
    }

    private fun release(entry: PooledEntry) {
        entry.lastUsedMs = System.currentTimeMillis()
        val remaining = entry.activeUsers.decrementAndGet().coerceAtLeast(0)
        if (entry.retired && remaining == 0) {
            runCatching { entry.session.disconnect() }
        }
    }

    private fun retireAndRemove(key: PoolKey, entry: PooledEntry, forceDisconnect: Boolean = false) {
        entries.remove(key, entry)
        entry.retired = true
        if (forceDisconnect || entry.activeUsers.get() <= 0) {
            runCatching { entry.session.disconnect() }
        }
    }

    private fun evictExpired() {
        val now = System.currentTimeMillis()
        entries.entries.toList().forEach { (k, entry) ->
            if (entry.activeUsers.get() == 0 && (!entry.session.isConnected || (now - entry.lastUsedMs) >= IDLE_TTL_MS)) {
                val lock = keyLocks.computeIfAbsent(k) { Any() }
                synchronized(lock) {
                    if (entries[k] === entry && entry.activeUsers.get() == 0 &&
                        (!entry.session.isConnected || (System.currentTimeMillis() - entry.lastUsedMs) >= IDLE_TTL_MS)
                    ) {
                        retireAndRemove(k, entry)
                    }
                }
            }
        }
    }

    private fun enforceCapacity(excludeKey: PoolKey? = null) {
        if (entries.size < MAX_POOL_SIZE) return
        val idleOldest = entries.entries
            .filter { it.key != excludeKey && it.value.activeUsers.get() == 0 }
            .minByOrNull { it.value.lastUsedMs }
        if (idleOldest != null) {
            val (k, entry) = idleOldest
            val lock = keyLocks.computeIfAbsent(k) { Any() }
            synchronized(lock) {
                if (entries[k] === entry && entry.activeUsers.get() == 0) {
                    retireAndRemove(k, entry)
                }
            }
        }
    }

    private fun isTransportDrop(e: Throwable): Boolean {
        if (e is IOException) return true
        if (e !is JSchException) return false
        val msg = e.message.orEmpty()
        return msg.contains("session is down", true) ||
            msg.contains("channel is not opened", true) ||
            msg.contains("Socket", true) ||
            msg.contains("Pipe closed", true) ||
            msg.contains("Broken pipe", true) ||
            msg.contains("EOF", true) ||
            msg.contains("Packet corrupt", true)
    }
}
