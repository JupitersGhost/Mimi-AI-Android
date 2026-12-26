package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.data.AppPreferences
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import javax.net.SocketFactory

enum class PqcWrapMode {
    OFF,
    AUTO,
    STRICT;

    companion object {
        fun parse(raw: String?): PqcWrapMode = when (raw?.trim()?.uppercase()) {
            "OFF" -> OFF
            "STRICT" -> STRICT
            else -> AUTO
        }
    }
}

enum class TunnelTransportKind {
    DIRECT_PQC,
    BASTION_PQC,
    DIRECT_CLASSICAL,
    BLOCKED_STRICT,
    OFF,
}

/**
 * Live transport security status for a specific Tailnet `ip:port` endpoint.
 */
data class TunnelRouteStatus(
    val targetIp: String,
    val targetPort: Int,
    val kind: TunnelTransportKind,
    val viaHostname: String = "",
    val viaIp: String = "",
    val kex: String = "",
    val pqcTier: String = "",
    val localPort: Int = 0,
    val detail: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val key: String get() = "$targetIp:$targetPort"

    val isPqcProtected: Boolean
        get() = kind == TunnelTransportKind.DIRECT_PQC || kind == TunnelTransportKind.BASTION_PQC

    val shortBadge: String
        get() = when (kind) {
            TunnelTransportKind.DIRECT_PQC -> "PQC · ${pqcTier.ifBlank { "Hybrid" }}"
            TunnelTransportKind.BASTION_PQC -> "PQC via $viaHostname"
            TunnelTransportKind.DIRECT_CLASSICAL -> "WireGuard"
            TunnelTransportKind.BLOCKED_STRICT -> "PQC Blocked"
            TunnelTransportKind.OFF -> "Direct"
        }
}

sealed class TunnelResolution {
    data class Wrapped(val localPort: Int, val status: TunnelRouteStatus) : TunnelResolution()
    data class DirectFallback(val status: TunnelRouteStatus) : TunnelResolution()
    data class BlockedStrict(val reason: String, val status: TunnelRouteStatus) : TunnelResolution()
}

/**
 * Zero-touch Hybrid PQC SSH tunnel manager for Tailnet HTTP traffic (Ollama, llama.cpp, Vision, SearXNG).
 *
 * Critical non-interference guarantee in `AUTO` mode:
 * - Never attempts SSH handshakes against unkeyed hosts when no SSH credentials are configured for
 *   them, so HTTP route health checks (`RouteMonitor`) connect instantaneously over Tailscale
 *   WireGuard in 0ms instead of stalling behind failed SSH auth attempts.
 * - Shares per-carrier cooldowns (`carrierCooldownUntil[node.ip]`) and tight setup budgets so even
 *   if a keyed bastion goes offline, fallback to direct Tailnet HTTP completes in <2.5s (well
 *   inside OkHttp's 8s `callTimeout`).
 */
class PqcTunnelManager {

    private class ManagedSshCarrier(
        val viaNode: FleetNode,
        val session: Session,
        val crypto: SshCryptoInfo,
    )

    private class ForwardEntry(
        val targetIp: String,
        val targetPort: Int,
        val localPort: Int,
        val carrier: ManagedSshCarrier,
        val kind: TunnelTransportKind,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inTunnelSetup = ThreadLocal.withInitial { false }

    @Volatile private var appContext: Context? = null
    @Volatile private var wrapMode: PqcWrapMode = PqcWrapMode.AUTO
    @Volatile private var bastionHostname: String = "demo-bastion"
    @Volatile private var sshPort: Int = 22
    @Volatile private var sshPassword: String = ""
    @Volatile private var explicitPrivateKey: String = ""
    @Volatile private var keyedNodes: Set<String> = emptySet()
    @Volatile private var nodeAccounts: Map<String, String> = emptyMap()

    private val carriersByIp = ConcurrentHashMap<String, ManagedSshCarrier>()
    private val forwardsByTarget = ConcurrentHashMap<String, ForwardEntry>()
    private val targetLocks = ConcurrentHashMap<String, Any>()
    private val inFlightCarriers = ConcurrentHashMap<String, CompletableFuture<ManagedSshCarrier>>()
    private val failureCooldownUntil = ConcurrentHashMap<String, Long>()
    private val carrierCooldownUntil = ConcurrentHashMap<String, Long>()
    private val warmingTargets = ConcurrentHashMap.newKeySet<String>()

    private val _routeStatuses = MutableStateFlow<Map<String, TunnelRouteStatus>>(emptyMap())
    val routeStatuses: StateFlow<Map<String, TunnelRouteStatus>> = _routeStatuses

    /** Connects live configuration from [AppPreferences] without blocking socket calls. */
    fun bind(context: Context, preferences: AppPreferences) {
        appContext = context.applicationContext
        scope.launch {
            preferences.pqcWrapMode.collect { raw ->
                val next = PqcWrapMode.parse(raw)
                val changed = wrapMode != next
                wrapMode = next
                if (changed) {
                    clearCooldowns()
                    if (next == PqcWrapMode.OFF) {
                        invalidateAll()
                    }
                }
            }
        }
        scope.launch {
            preferences.pqcBastionHost.collect { host ->
                val clean = host.trim()
                if (bastionHostname != clean) {
                    bastionHostname = clean
                    clearCooldowns()
                    invalidateAll()
                }
            }
        }
        scope.launch {
            preferences.fleetSshPort.collect { port ->
                if (sshPort != port) {
                    sshPort = port
                    clearCooldowns()
                    invalidateAll()
                }
            }
        }
        scope.launch {
            preferences.fleetSshPassword.collect { pass ->
                if (sshPassword != pass) {
                    sshPassword = pass
                    clearCooldowns()
                }
            }
        }
        scope.launch {
            preferences.fleetSshKey.collect { key ->
                if (explicitPrivateKey != key) {
                    explicitPrivateKey = key
                    clearCooldowns()
                }
            }
        }
        scope.launch {
            preferences.fleetNodeAccounts.collect { accounts ->
                if (nodeAccounts != accounts) {
                    nodeAccounts = accounts
                    clearCooldowns()
                }
            }
        }
        scope.launch {
            preferences.fleetKeyedNodes.collect { keyed ->
                if (keyedNodes != keyed) {
                    keyedNodes = keyed
                    clearCooldowns()
                }
            }
        }
    }

    private fun clearCooldowns() {
        failureCooldownUntil.clear()
        carrierCooldownUntil.clear()
    }

    /** Programmatic config setter for tests or manual overrides. */
    fun configureForTesting(
        mode: PqcWrapMode,
        bastionHost: String = "demo-bastion",
        port: Int = 22,
        keyed: Set<String> = emptySet(),
        password: String = "",
        explicitKey: String = "",
    ) {
        wrapMode = mode
        bastionHostname = bastionHost
        sshPort = port
        keyedNodes = keyed
        sshPassword = password
        explicitPrivateKey = explicitKey
        clearCooldowns()
    }

    fun currentMode(): PqcWrapMode = wrapMode
    fun currentBastionHost(): String = bastionHostname

    /**
     * Fast predicate deciding whether an outbound socket to [hostIp]:[port] is eligible for PQC wrapping.
     * Excludes loopback, non-Tailnet hosts, SSH ports (preventing recursion), and re-entrant setup calls.
     */
    fun shouldConsider(hostIp: String, port: Int): Boolean {
        if (wrapMode == PqcWrapMode.OFF) return false
        if (inTunnelSetup.get() == true) return false
        if (port <= 0 || port == 22 || port == sshPort) return false
        if (hostIp == "127.0.0.1" || hostIp == "::1" || hostIp.equals("localhost", true)) return false
        return TailnetGuard.isTailnetHost(hostIp)
    }

    /**
     * In `AUTO` mode, only attempt opening an implicit background SSH carrier to [node] if Mimi's
     * passwordless SSH key has been verified on [node] (or an explicit private key was configured),
     * AND [node] hasn't recently failed carrier setup.
     *
     * Never attempt background password-auth SSH tunnels during automatic HTTP socket connects:
     * doing so causes multi-thread monitor contention on cold launch and risks tripping sshd
     * `MaxAuthTries` / `fail2ban` on key-only bastions like `demo-bastion`.
     */
    internal fun isAutoCarrierEligible(node: FleetNode, now: Long = System.currentTimeMillis()): Boolean {
        val coolUntil = carrierCooldownUntil[node.ip] ?: 0L
        if (now < coolUntil) return false
        return node.hostname in keyedNodes || explicitPrivateKey.isNotBlank()
    }

    /**
     * Resolves an active Hybrid-PQC local forward port for [targetIp]:[targetPort], or returns a
     * direct fallback / strict block decision.
     */
    fun resolveLocalEndpoint(targetIp: String, targetPort: Int): TunnelResolution {
        val mode = wrapMode
        val targetKey = "$targetIp:$targetPort"
        if (mode == PqcWrapMode.OFF || !shouldConsider(targetIp, targetPort)) {
            val st = TunnelRouteStatus(targetIp, targetPort, TunnelTransportKind.OFF, detail = "PQC wrap disabled")
            recordStatus(st)
            return TunnelResolution.DirectFallback(st)
        }

        // Fast path: reuse an already-established healthy forward.
        forwardsByTarget[targetKey]?.let { existing ->
            if (existing.carrier.session.isConnected) {
                val st = toStatus(existing)
                recordStatus(st)
                return TunnelResolution.Wrapped(existing.localPort, st)
            }
        }

        val now = System.currentTimeMillis()
        if (mode == PqcWrapMode.AUTO) {
            val cooldownUntil = failureCooldownUntil[targetKey] ?: 0L
            if (now < cooldownUntil) {
                val prev = _routeStatuses.value[targetKey]
                val st = prev?.takeIf { it.kind == TunnelTransportKind.DIRECT_CLASSICAL }
                    ?: TunnelRouteStatus(
                        targetIp = targetIp,
                        targetPort = targetPort,
                        kind = TunnelTransportKind.DIRECT_CLASSICAL,
                        detail = "Direct WireGuard (PQC retry cooling down)",
                    )
                return TunnelResolution.DirectFallback(st)
            }

            // Instant zero-stall path in AUTO mode:
            // Never block OkHttp's Socket.connect() waiting 1-4s for an SSH PQC handshake over
            // cellular/DERP (which steals time from RouteMonitor's health check timeout and makes
            // healthy Tailnet routes flash red). Instead, immediately use direct Tailscale
            // WireGuard for this socket and warm up the Hybrid-PQC SSH forward asynchronously in
            // the background so subsequent requests ride PQC with 0ms setup overhead.
            val directNode = FleetRegistry.ALL_NODES.firstOrNull {
                it.ip == targetIp || it.hostname.equals(targetIp, ignoreCase = true)
            }
            val bastion = resolveBastionNode(excludeIp = directNode?.ip ?: targetIp)
            val directEligible = directNode != null && isAutoCarrierEligible(directNode, now)
            val bastionEligible = bastion != null && isAutoCarrierEligible(bastion, now)
            if (directEligible || bastionEligible) {
                warmForwardAsync(targetIp, targetPort)
                val st = TunnelRouteStatus(
                    targetIp = targetIp,
                    targetPort = targetPort,
                    kind = TunnelTransportKind.DIRECT_CLASSICAL,
                    detail = "Direct WireGuard (warming PQC tunnel in background)",
                )
                recordStatus(st)
                return TunnelResolution.DirectFallback(st)
            }
            val st = TunnelRouteStatus(
                targetIp = targetIp,
                targetPort = targetPort,
                kind = TunnelTransportKind.DIRECT_CLASSICAL,
                detail = "Direct Tailnet WireGuard (deploy SSH key in Fleet to enable PQC tunnel)",
            )
            recordStatus(st)
            return TunnelResolution.DirectFallback(st)
        }

        return resolveBlocking(targetIp, targetPort, mode)
    }

    /** Establishes a Hybrid-PQC SSH forward in the background without blocking HTTP callers. */
    private fun warmForwardAsync(targetIp: String, targetPort: Int) {
        val targetKey = "$targetIp:$targetPort"
        if (!warmingTargets.add(targetKey)) return
        scope.launch {
            try {
                if (wrapMode == PqcWrapMode.AUTO) {
                    resolveBlocking(targetIp, targetPort, PqcWrapMode.AUTO)
                }
            } catch (_: Throwable) {
                // Cooldown already recorded inside resolveBlocking
            } finally {
                warmingTargets.remove(targetKey)
            }
        }
    }

    private fun resolveBlocking(targetIp: String, targetPort: Int, mode: PqcWrapMode): TunnelResolution {
        val targetKey = "$targetIp:$targetPort"

        val lock = targetLocks.computeIfAbsent(targetKey) { Any() }
        synchronized(lock) {
            forwardsByTarget[targetKey]?.let { existing ->
                if (existing.carrier.session.isConnected) {
                    val st = toStatus(existing)
                    recordStatus(st)
                    return TunnelResolution.Wrapped(existing.localPort, st)
                } else {
                    forwardsByTarget.remove(targetKey, existing)
                }
            }

            inTunnelSetup.set(true)
            try {
                val reasons = mutableListOf<String>()
                val checkNow = System.currentTimeMillis()

                // Tier 1: Zero-Touch Direct PQC SSH to the target Linux FleetNode (if it is one).
                val allowPasswordFallback = mode == PqcWrapMode.STRICT
                val directNode = FleetRegistry.ALL_NODES.firstOrNull {
                    it.ip == targetIp || it.hostname.equals(targetIp, ignoreCase = true)
                }
                if (directNode != null && (mode == PqcWrapMode.STRICT || isAutoCarrierEligible(directNode, checkNow))) {
                    val directResult = runCatching {
                        val carrier = getOrOpenCarrier(directNode, pqcOnly = true, allowPasswordFallback = allowPasswordFallback)
                        val localPort = carrier.session.setPortForwardingL("127.0.0.1", 0, directNode.ip, targetPort)
                        ForwardEntry(targetIp, targetPort, localPort, carrier, TunnelTransportKind.DIRECT_PQC)
                    }
                    directResult.getOrNull()?.let { entry ->
                        forwardsByTarget[targetKey] = entry
                        failureCooldownUntil.remove(targetKey)
                        val st = toStatus(entry)
                        recordStatus(st)
                        return TunnelResolution.Wrapped(entry.localPort, st)
                    }
                    directResult.exceptionOrNull()?.let { e ->
                        reasons += "direct(${directNode.hostname}): ${FleetSsh.describe(e, accountFor(directNode))}"
                    }
                }

                // Tier 2: Single-Bastion PQC Relay (wraps non-PQC/Windows/older nodes with zero target changes).
                val bastion = resolveBastionNode(excludeIp = directNode?.ip ?: targetIp)
                if (bastion != null && (mode == PqcWrapMode.STRICT || isAutoCarrierEligible(bastion, System.currentTimeMillis()))) {
                    val bastionResult = runCatching {
                        val carrier = getOrOpenCarrier(bastion, pqcOnly = true, allowPasswordFallback = allowPasswordFallback)
                        val localPort = carrier.session.setPortForwardingL("127.0.0.1", 0, directNode?.ip ?: targetIp, targetPort)
                        ForwardEntry(targetIp, targetPort, localPort, carrier, TunnelTransportKind.BASTION_PQC)
                    }
                    bastionResult.getOrNull()?.let { entry ->
                        forwardsByTarget[targetKey] = entry
                        failureCooldownUntil.remove(targetKey)
                        val st = toStatus(entry)
                        recordStatus(st)
                        return TunnelResolution.Wrapped(entry.localPort, st)
                    }
                    bastionResult.exceptionOrNull()?.let { e ->
                        reasons += "bastion(${bastion.hostname}): ${FleetSsh.describe(e, accountFor(bastion))}"
                    }
                } else if (bastionHostname.isBlank()) {
                    reasons += "no PQC bastion configured"
                }

                val summary = reasons.joinToString("; ").ifBlank { "No PQC SSH carrier ready" }
                if (mode == PqcWrapMode.STRICT) {
                    val blocked = TunnelRouteStatus(
                        targetIp = targetIp,
                        targetPort = targetPort,
                        kind = TunnelTransportKind.BLOCKED_STRICT,
                        detail = "Strict PQC blocked direct fallback ($summary)",
                    )
                    recordStatus(blocked)
                    return TunnelResolution.BlockedStrict(
                        "PQC Strict Mode refused un-wrapped Tailnet connection to $targetIp:$targetPort ($summary)",
                        blocked,
                    )
                }

                // AUTO mode: cool down and fall back immediately to direct WireGuard/Tailnet.
                failureCooldownUntil[targetKey] = System.currentTimeMillis() + FAILURE_COOLDOWN_MS
                val fallback = TunnelRouteStatus(
                    targetIp = targetIp,
                    targetPort = targetPort,
                    kind = TunnelTransportKind.DIRECT_CLASSICAL,
                    detail = "WireGuard fallback ($summary)",
                )
                recordStatus(fallback)
                return TunnelResolution.DirectFallback(fallback)
            } finally {
                inTunnelSetup.set(false)
            }
        }
    }

    /** Invalidates a single target forward (e.g. if connecting to the local forwarded port failed). */
    fun invalidateForward(targetIp: String, targetPort: Int) {
        val targetKey = "$targetIp:$targetPort"
        val removed = forwardsByTarget.remove(targetKey) ?: return
        runCatching {
            if (removed.carrier.session.isConnected) {
                removed.carrier.session.delPortForwardingL("127.0.0.1", removed.localPort)
            }
        }
        if (!removed.carrier.session.isConnected) {
            carriersByIp.remove(removed.carrier.viaNode.ip, removed.carrier)
        }
    }

    /** Invalidates every forward targeting [ip] OR carried through [ip] (e.g. before rebooting a host). */
    fun invalidateHost(ip: String) {
        val affectedForwards = forwardsByTarget.entries.filter { (_, f) ->
            f.targetIp == ip || f.carrier.viaNode.ip == ip
        }
        affectedForwards.forEach { (k, f) ->
            forwardsByTarget.remove(k, f)
            runCatching {
                if (f.carrier.session.isConnected) {
                    f.carrier.session.delPortForwardingL("127.0.0.1", f.localPort)
                }
            }
        }
        carriersByIp.remove(ip)?.let { carrier ->
            runCatching { carrier.session.disconnect() }
        }
        carrierCooldownUntil.remove(ip)
        failureCooldownUntil.keys.filter { it.startsWith("$ip:") }.forEach { failureCooldownUntil.remove(it) }
    }

    /** Tears down all active PQC SSH tunnels and clears failure cooldowns. */
    fun invalidateAll() {
        val fwdSnapshot = forwardsByTarget.values.toList()
        forwardsByTarget.clear()
        val carrierSnapshot = carriersByIp.values.toList()
        carriersByIp.clear()
        clearCooldowns()
        fwdSnapshot.forEach { f ->
            runCatching {
                if (f.carrier.session.isConnected) {
                    f.carrier.session.delPortForwardingL("127.0.0.1", f.localPort)
                }
            }
        }
        carrierSnapshot.forEach { c ->
            runCatching { c.session.disconnect() }
        }
        _routeStatuses.value = emptyMap()
    }

    fun activeForwardCount(): Int = forwardsByTarget.values.count { it.carrier.session.isConnected }

    private fun getOrOpenCarrier(
        node: FleetNode,
        pqcOnly: Boolean,
        allowPasswordFallback: Boolean = wrapMode == PqcWrapMode.STRICT,
    ): ManagedSshCarrier {
        // Lock-free fast path for an already-connected healthy carrier.
        carriersByIp[node.ip]?.let { existing ->
            if (existing.session.isConnected && (!pqcOnly || existing.crypto.isHybridPqc)) {
                return existing
            }
            if (carriersByIp.remove(node.ip, existing)) {
                runCatching { existing.session.disconnect() }
            }
        }

        if (wrapMode == PqcWrapMode.AUTO) {
            val coolUntil = carrierCooldownUntil[node.ip] ?: 0L
            if (System.currentTimeMillis() < coolUntil) {
                throw IOException("${node.hostname} PQC carrier cooling down")
            }
        }

        // Single-flight coalescing per node IP: never hold a JVM monitor lock across blocking
        // TCP/SSH I/O (prevents 8s ART monitor contention when multiple routes warm via the same bastion).
        val newFuture = CompletableFuture<ManagedSshCarrier>()
        val existingFuture = inFlightCarriers.putIfAbsent(node.ip, newFuture)
        if (existingFuture != null) {
            return try {
                existingFuture.get()
            } catch (ee: ExecutionException) {
                throw (ee.cause ?: IOException("Carrier setup failed for ${node.hostname}"))
            }
        }

        try {
            // Re-check cache in case another attempt finished just before putIfAbsent.
            carriersByIp[node.ip]?.let { existing ->
                if (existing.session.isConnected && (!pqcOnly || existing.crypto.isHybridPqc)) {
                    newFuture.complete(existing)
                    return existing
                }
                if (carriersByIp.remove(node.ip, existing)) {
                    runCatching { existing.session.disconnect() }
                }
            }

            // Single fast TCP check (no multi-second retry) so AUTO fallback stays well under OkHttp's 8s timeout.
            val tcpUp = try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(node.ip, sshPort), TUNNEL_TCP_TIMEOUT_MS)
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (!tcpUp) {
                throw IOException("SSH port $sshPort unreachable on ${node.hostname}")
            }
            TailnetGuard.recordReachable("${node.ip}:$sshPort")

            val user = accountFor(node)
            val canUseImplicitKey = node.hostname in keyedNodes || wrapMode == PqcWrapMode.STRICT
            val privKey = explicitPrivateKey.trim().ifBlank {
                if (canUseImplicitKey) FleetKeyManager.readExistingPrivateKey(appContext) else ""
            }
            val pass = if (allowPasswordFallback) sshPassword.takeIf { it.isNotBlank() } else null

            if (privKey.isBlank() && pass.isNullOrBlank()) {
                throw IOException("SSH key not deployed to ${node.hostname}")
            }

            val session = if (privKey.isNotBlank()) {
                runCatching {
                    FleetSsh.openSession(
                        node = node,
                        user = user,
                        port = sshPort,
                        password = null,
                        privateKey = privKey,
                        timeoutMs = TUNNEL_CONNECT_TIMEOUT_MS,
                        pqcOnly = pqcOnly,
                    )
                }.getOrElse { e ->
                    if (!pass.isNullOrBlank() && FleetSsh.isAuthFailure(e)) {
                        FleetSsh.openSession(
                            node = node,
                            user = user,
                            port = sshPort,
                            password = pass,
                            privateKey = null,
                            timeoutMs = TUNNEL_CONNECT_TIMEOUT_MS,
                            pqcOnly = pqcOnly,
                        )
                    } else {
                        throw e
                    }
                }
            } else {
                FleetSsh.openSession(
                    node = node,
                    user = user,
                    port = sshPort,
                    password = pass,
                    privateKey = null,
                    timeoutMs = TUNNEL_CONNECT_TIMEOUT_MS,
                    pqcOnly = pqcOnly,
                )
            }

            val crypto = FleetSsh.inspectAndRecordCrypto(node.hostname, session)
            if (pqcOnly && !crypto.isHybridPqc) {
                runCatching { session.disconnect() }
                throw IOException("${node.hostname} did not negotiate Hybrid PQC KEX (got '${crypto.kex}')")
            }

            carrierCooldownUntil.remove(node.ip)
            val carrier = ManagedSshCarrier(node, session, crypto)
            carriersByIp[node.ip] = carrier
            newFuture.complete(carrier)
            return carrier
        } catch (t: Throwable) {
            carrierCooldownUntil[node.ip] = System.currentTimeMillis() + CARRIER_COOLDOWN_MS
            newFuture.completeExceptionally(t)
            throw t
        } finally {
            inFlightCarriers.remove(node.ip, newFuture)
        }
    }

    private fun resolveBastionNode(excludeIp: String): FleetNode? {
        val configured = bastionHostname.trim()
        if (configured.isBlank() || configured.equals("none", ignoreCase = true)) return null
        val node = FleetRegistry.byHostname(configured) ?: return null
        return if (node.ip.equals(excludeIp, ignoreCase = true) || node.hostname.equals(excludeIp, ignoreCase = true)) null else node
    }

    private fun accountFor(node: FleetNode): String =
        nodeAccounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser

    private fun toStatus(entry: ForwardEntry): TunnelRouteStatus = TunnelRouteStatus(
        targetIp = entry.targetIp,
        targetPort = entry.targetPort,
        kind = entry.kind,
        viaHostname = entry.carrier.viaNode.hostname,
        viaIp = entry.carrier.viaNode.ip,
        kex = entry.carrier.crypto.kex,
        pqcTier = entry.carrier.crypto.pqcTier,
        localPort = entry.localPort,
        detail = when (entry.kind) {
            TunnelTransportKind.DIRECT_PQC -> "Direct ${entry.carrier.crypto.kex} via ${entry.carrier.viaNode.hostname}"
            TunnelTransportKind.BASTION_PQC -> "${entry.carrier.crypto.kex} relayed via ${entry.carrier.viaNode.hostname}"
            else -> entry.carrier.crypto.kex
        },
    )

    private fun recordStatus(status: TunnelRouteStatus) {
        _routeStatuses.update { it + (status.key to status) }
    }

    companion object {
        private const val TUNNEL_TCP_TIMEOUT_MS = 1_200
        private const val TUNNEL_CONNECT_TIMEOUT_MS = 2_600
        private const val FAILURE_COOLDOWN_MS = 45_000L
        private const val CARRIER_COOLDOWN_MS = 60_000L
    }
}

/**
 * OkHttp [SocketFactory] that transparently redirects Tailnet HTTP connections through
 * [PqcTunnelManager]'s Hybrid-PQC SSH local port forwards while keeping real [Socket] semantics
 * (timeouts, cancellation, HTTP Host headers, and TLS SNI) completely intact.
 */
class PqcTunnelSocketFactory(
    private val tunnelManager: PqcTunnelManager,
) : SocketFactory() {

    override fun createSocket(): Socket = PqcRedirectSocket(tunnelManager)

    override fun createSocket(host: String, port: Int): Socket =
        PqcRedirectSocket(tunnelManager).apply {
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        PqcRedirectSocket(tunnelManager).apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        PqcRedirectSocket(tunnelManager).apply {
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        PqcRedirectSocket(tunnelManager).apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }

    private class PqcRedirectSocket(
        private val tunnelManager: PqcTunnelManager,
    ) : Socket() {
        override fun connect(endpoint: SocketAddress?) {
            connect(endpoint, 0)
        }

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val inet = endpoint as? InetSocketAddress
            val hostTarget = inet?.address?.hostAddress ?: inet?.hostString.orEmpty()
            val port = inet?.port ?: -1

            if (inet != null && tunnelManager.shouldConsider(hostTarget, port)) {
                when (val resolved = tunnelManager.resolveLocalEndpoint(hostTarget, port)) {
                    is TunnelResolution.Wrapped -> {
                        try {
                            super.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), resolved.localPort), timeout)
                            return
                        } catch (e: IOException) {
                            // Local forward died since check; evict so next call rebuilds cleanly.
                            tunnelManager.invalidateForward(hostTarget, port)
                            if (tunnelManager.currentMode() == PqcWrapMode.AUTO) {
                                super.connect(endpoint, timeout)
                                return
                            }
                            throw e
                        }
                    }
                    is TunnelResolution.BlockedStrict -> {
                        throw IOException(resolved.reason)
                    }
                    is TunnelResolution.DirectFallback -> {
                        super.connect(endpoint, timeout)
                        return
                    }
                }
            }
            super.connect(endpoint, timeout)
        }
    }
}
