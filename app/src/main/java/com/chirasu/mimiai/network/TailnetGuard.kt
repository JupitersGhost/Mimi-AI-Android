package com.chirasu.mimiai.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.chirasu.mimiai.data.FleetRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

enum class TailnetState {
    /** Active VPN transport, TUN/WireGuard adapter, MagicDNS 100.100.100.100, or 100.64.99.0/10 route detected. */
    CONNECTED_VPN,
    /** Android hid the VPN interface or Tailnet is routed via LAN subnet router, and a Tailnet host answered live. */
    REACHABLE_DIRECT,
    /** No Android VPN flag seen yet and no active Tailnet probe has been run yet. */
    UNKNOWN_UNPROBED,
    /** No Android VPN flag seen AND active Tailnet probes failed. */
    DISCONNECTED,
}

data class TailnetStatus(
    val state: TailnetState = TailnetState.UNKNOWN_UNPROBED,
    val vpnTransportDetected: Boolean = false,
    val interfaceName: String = "",
    val localTailnetIp: String = "",
    val magicDnsDetected: Boolean = false,
    val lastVerifiedEndpoint: String = "",
    val lastVerifiedAt: Long = 0L,
    val detail: String = "Checking Tailnet status…",
) {
    val isConnectedOrReachable: Boolean
        get() = state == TailnetState.CONNECTED_VPN || state == TailnetState.REACHABLE_DIRECT
}

/**
 * Connectivity detector, URL/host normalizer, and Tailnet address validator for Tailscale / Headscale.
 *
 * Key design principle on Android 14/15+ (including Samsung One UI 7):
 * - SELinux netlink restrictions and split-tunnel / subnet-router setups can hide `tun0` from
 *   untrusted apps even when Tailnet traffic routes fine.
 * - Therefore, `TailnetGuard` combines Android `ConnectivityManager` callbacks, `LinkProperties`
 *   route/DNS/address inspection, and **live learned reachability** — and callers should never
 *   hard-refuse a user's connection attempt solely because Android didn't report a VPN flag.
 */
object TailnetGuard {

    private const val LEARNED_REACHABLE_TTL_MS = 120_000L

    private val _status = MutableStateFlow(TailnetStatus())
    val status: StateFlow<TailnetStatus> = _status

    private val callbackRegistered = AtomicBoolean(false)
    @Volatile private var lastReachableEndpoint: String = ""
    @Volatile private var lastReachableAt: Long = 0L

    /**
     * Checks if [ip] is a valid Tailscale / Headscale CGNAT IPv4 (100.64.99.0 - 100.127.255.255).
     */
    fun isTailnetIp(ip: String): Boolean {
        val clean = ip.trim().substringBefore('%')
        val parts = clean.split(".")
        if (parts.size != 4) return false
        val p0 = parts[0].toIntOrNull() ?: return false
        val p1 = parts[1].toIntOrNull() ?: return false
        val p2 = parts[2].toIntOrNull() ?: return false
        val p3 = parts[3].toIntOrNull() ?: return false

        // 100.64.99.0 to 100.127.255.255
        return p0 == 100 && (p1 in 64..127) && (p2 in 0..255) && (p3 in 0..255)
    }

    /**
     * Checks if [ip] is a Tailscale / Headscale ULA IPv6 address (`fd7a:115c:a1e0::/48`).
     */
    fun isTailnetIpv6(ip: String): Boolean {
        val clean = ip.trim().removeSurrounding("[", "]").substringBefore('%').lowercase()
        return clean.startsWith("fd7a:115c:a1e0:")
    }

    /**
     * Checks if [host] is a Tailscale MagicDNS / Headscale domain name or a known Constellation hostname.
     */
    fun isTailnetHostname(host: String): Boolean {
        val clean = host.trim().trimEnd('.').lowercase()
        if (clean.isBlank() || clean.contains('/') || clean.contains(' ')) return false
        if (clean.endsWith(".ts.net") ||
            clean.endsWith(".tailscale.net") ||
            clean.contains(".headscale") ||
            clean.contains(".tailnet") ||
            clean.endsWith(".chirasu.lan") ||
            clean.endsWith(".chirasu.internal") ||
            clean.endsWith(".chirasu.local")
        ) {
            return true
        }
        return FleetRegistry.ALL_NODES.any { it.hostname.equals(clean, ignoreCase = true) }
    }

    /**
     * True when [ifName] is a mobile carrier data interface (e.g. Verizon `rmnet_data1`, `ccmni0`, `clat4`).
     * Mobile carriers also allocate RFC 6598 CGNAT (`100.64.99.0/10`, such as `100.95.x.x`) on cellular interfaces,
     * which must NEVER be mistaken for a Tailscale / Headscale tunnel!
     */
    internal fun isCellularCarrierInterface(ifName: String): Boolean {
        val lower = ifName.trim().lowercase()
        return lower.startsWith("rmnet") ||
            lower.startsWith("wwan") ||
            lower.startsWith("ccmni") ||
            lower.startsWith("pdp") ||
            lower.startsWith("clat") ||
            lower.startsWith("v4-rmnet") ||
            lower.startsWith("v4-wwan") ||
            lower.startsWith("epdg")
    }

    /**
     * True if [host] is any valid Tailnet target: CGNAT IPv4, Tailscale IPv6, MagicDNS, or Fleet hostname.
     */
    fun isTailnetHost(host: String): Boolean {
        val normalized = normalizeHostAndPort(host, 0).first
        return isTailnetIp(normalized) || isTailnetIpv6(normalized) || isTailnetHostname(normalized)
    }

    /**
     * Normalizes user-entered route hosts so accidental schemes, paths, brackets, or inline `:port`
     * suffixes (e.g. `http://100.64.99.24:8081/` or `[fd7a:115c:a1e0::1]:11434`) never produce
     * malformed `http://http://...` URLs.
     */
    fun normalizeHostAndPort(rawHost: String, fallbackPort: Int): Pair<String, Int> {
        var working = rawHost.trim()
        if (working.startsWith("http://", ignoreCase = true)) {
            working = working.substring(7)
        } else if (working.startsWith("https://", ignoreCase = true)) {
            working = working.substring(8)
        }
        working = working.substringBefore('/').substringBefore('?').trim()

        if (working.startsWith("[")) {
            val closeIdx = working.indexOf(']')
            if (closeIdx > 1) {
                val ipv6 = working.substring(1, closeIdx)
                val after = working.substring(closeIdx + 1)
                val parsedPort = if (after.startsWith(":")) {
                    after.substring(1).toIntOrNull() ?: fallbackPort
                } else {
                    fallbackPort
                }
                return ipv6 to parsedPort
            }
        }

        // Bare IPv6 has multiple colons; host:port has exactly one colon.
        val firstColon = working.indexOf(':')
        val lastColon = working.lastIndexOf(':')
        if (firstColon > 0 && firstColon == lastColon) {
            val hostPart = working.substring(0, firstColon).trim()
            val portPart = working.substring(firstColon + 1).trim().toIntOrNull()
            if (portPart != null && portPart in 1..65535) {
                return hostPart to portPart
            }
        }
        return working to fallbackPort
    }

    /** Wraps bare IPv6 addresses in `[...]` so `http://$host:$port` is always valid RFC 3986 syntax. */
    fun formatUrlHost(host: String): String {
        val clean = host.trim().removeSurrounding("[", "]")
        return if (clean.contains(':')) "[$clean]" else clean
    }

    /**
     * Records live proof that a Tailnet endpoint just answered a TCP or HTTP connection.
     * Immediately marks Tailnet reachable even if Android hid the VPN interface.
     */
    fun recordReachable(endpoint: String) {
        val now = System.currentTimeMillis()
        lastReachableEndpoint = endpoint
        lastReachableAt = now
        val cur = _status.value
        if (cur.state == TailnetState.CONNECTED_VPN) {
            _status.value = cur.copy(
                lastVerifiedEndpoint = endpoint,
                lastVerifiedAt = now,
            )
        } else {
            _status.value = cur.copy(
                state = TailnetState.REACHABLE_DIRECT,
                lastVerifiedEndpoint = endpoint,
                lastVerifiedAt = now,
                detail = "Tailnet reachable (verified via $endpoint)",
            )
        }
    }

    /**
     * Registers live Android network callbacks so toggling Tailscale immediately updates [status]
     * and triggers [onNetworkChanged] (e.g. re-checking AI routes without waiting 20s).
     */
    fun register(context: Context, onNetworkChanged: () -> Unit = {}) {
        refreshStatus(context)
        if (!callbackRegistered.compareAndSet(false, true)) return
        runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val req = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(
                req,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val prev = _status.value.isConnectedOrReachable
                        val next = refreshStatus(context)
                        if (!prev && next.isConnectedOrReachable) onNetworkChanged()
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        val prev = _status.value.isConnectedOrReachable
                        val next = refreshStatus(context)
                        if (prev != next.isConnectedOrReachable) onNetworkChanged()
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                        val prev = _status.value.isConnectedOrReachable
                        val next = refreshStatus(context)
                        if (!prev && next.isConnectedOrReachable) onNetworkChanged()
                    }

                    override fun onLost(network: Network) {
                        refreshStatus(context)
                        onNetworkChanged()
                    }
                },
            )
        }
    }

    /**
     * Inspects Android's active networks, link properties, DNS servers, routes, and interfaces,
     * combined with recent live reachability evidence.
     */
    fun refreshStatus(context: Context): TailnetStatus {
        var vpnDetected = false
        var detectedIface = ""
        var localTailIp = ""
        var magicDns = false
        var searchDomain = ""

        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val networks = buildList {
                    cm.activeNetwork?.let { add(it) }
                    @Suppress("DEPRECATION")
                    runCatching { cm.allNetworks }.getOrNull()?.forEach { if (it !in this) add(it) }
                }
                for (network in networks) {
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    val isVpnNet = caps != null && (
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        )
                    val isCellularNotVpn = caps != null &&
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

                    val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
                    val ifName = lp?.interfaceName.orEmpty()
                    val lowerIf = ifName.lowercase()
                    val isCarrierCellIf = isCellularNotVpn || isCellularCarrierInterface(lowerIf)
                    val isTunnelIf = !isCarrierCellIf && (
                        lowerIf.startsWith("tun") ||
                            lowerIf.startsWith("tap") ||
                            lowerIf.startsWith("utun") ||
                            lowerIf.contains("tailscale") ||
                            lowerIf.startsWith("wg")
                        )

                    if (isVpnNet || isTunnelIf) {
                        vpnDetected = true
                        if (ifName.isNotBlank() && (detectedIface.isBlank() || isTunnelIf)) {
                            detectedIface = ifName
                        }
                    }

                    val dom = lp?.domains?.trim().orEmpty()
                    if (dom.contains("chirasu.lan", true) || dom.contains("ts.net", true) || dom.contains("headscale", true)) {
                        vpnDetected = true
                        magicDns = true
                        searchDomain = dom
                    }

                    // Never treat Verizon/carrier RFC 6598 CGNAT (100.64.99.0/10 on rmnet_data*) as Tailscale!
                    if (!isCarrierCellIf) {
                        lp?.linkAddresses?.forEach { la ->
                            val addr = la.address?.hostAddress?.substringBefore('%').orEmpty()
                            if ((isVpnNet || isTunnelIf) && isTailnetIp(addr)) {
                                vpnDetected = true
                                localTailIp = addr
                                if (ifName.isNotBlank()) detectedIface = ifName
                            } else if (isTailnetIpv6(addr)) {
                                vpnDetected = true
                                if (localTailIp.isBlank()) localTailIp = addr
                                if (detectedIface.isBlank() && ifName.isNotBlank()) detectedIface = ifName
                            }
                        }

                        lp?.dnsServers?.forEach { dns ->
                            val addr = dns.hostAddress?.substringBefore('%').orEmpty()
                            if (addr == "100.100.100.100" || isTailnetIpv6(addr)) {
                                magicDns = true
                                vpnDetected = true
                            }
                        }

                        lp?.routes?.forEach { routeInfo ->
                            val dest = runCatching { routeInfo.destination.address.hostAddress?.substringBefore('%').orEmpty() }
                                .getOrDefault("")
                            if (isTailnetIp(dest) || isTailnetIpv6(dest)) {
                                vpnDetected = true
                                if (detectedIface.isBlank() && ifName.isNotBlank()) detectedIface = ifName
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Continue to interface fallback
        }

        // Secondary fallback: scan NetworkInterfaces individually (excluding rmnet/cellular carrier CGNAT).
        if (!vpnDetected || localTailIp.isBlank()) {
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val iface = runCatching { interfaces.nextElement() }.getOrNull() ?: continue
                    runCatching {
                        val name = iface.name.orEmpty()
                        val lower = name.lowercase()
                        if (isCellularCarrierInterface(lower)) return@runCatching
                        val up = runCatching { iface.isUp }.getOrDefault(true)
                        val isTun = lower.startsWith("tun") || lower.startsWith("tap") ||
                            lower.contains("tailscale") || lower.startsWith("utun") || lower.startsWith("wg")
                        if (up && isTun) {
                            vpnDetected = true
                            if (detectedIface.isBlank()) detectedIface = name
                        }
                        val addrs = iface.inetAddresses
                        while (addrs.hasMoreElements()) {
                            val hostAddr = addrs.nextElement().hostAddress?.substringBefore('%') ?: continue
                            if (isTun && isTailnetIp(hostAddr)) {
                                vpnDetected = true
                                localTailIp = hostAddr
                                if (detectedIface.isBlank()) detectedIface = name
                            } else if (isTailnetIpv6(hostAddr)) {
                                vpnDetected = true
                                if (localTailIp.isBlank()) localTailIp = hostAddr
                                if (detectedIface.isBlank()) detectedIface = name
                            }
                        }
                    }
                }
            }
        }

        val now = System.currentTimeMillis()
        val recentlyReachable = lastReachableAt > 0L && (now - lastReachableAt) < LEARNED_REACHABLE_TTL_MS

        val computed = when {
            vpnDetected -> {
                val parts = mutableListOf<String>()
                if (detectedIface.isNotBlank()) parts += detectedIface
                if (localTailIp.isNotBlank()) parts += localTailIp
                if (searchDomain.isNotBlank()) parts += searchDomain
                else if (magicDns) parts += "MagicDNS"
                val summary = if (parts.isEmpty()) "Tailnet VPN tunnel active"
                else "Tailnet active (${parts.joinToString(" • ")})"
                TailnetStatus(
                    state = TailnetState.CONNECTED_VPN,
                    vpnTransportDetected = true,
                    interfaceName = detectedIface,
                    localTailnetIp = localTailIp,
                    magicDnsDetected = magicDns,
                    lastVerifiedEndpoint = lastReachableEndpoint,
                    lastVerifiedAt = lastReachableAt,
                    detail = summary,
                )
            }
            recentlyReachable -> TailnetStatus(
                state = TailnetState.REACHABLE_DIRECT,
                vpnTransportDetected = false,
                magicDnsDetected = magicDns,
                lastVerifiedEndpoint = lastReachableEndpoint,
                lastVerifiedAt = lastReachableAt,
                detail = "Tailnet reachable via route ($lastReachableEndpoint)",
            )
            else -> {
                val prev = _status.value
                val nextState = if (prev.state == TailnetState.DISCONNECTED) {
                    TailnetState.DISCONNECTED
                } else {
                    TailnetState.UNKNOWN_UNPROBED
                }
                TailnetStatus(
                    state = nextState,
                    vpnTransportDetected = false,
                    detail = if (nextState == TailnetState.DISCONNECTED) {
                        "Tailscale / Headscale VPN not detected"
                    } else {
                        "No local VPN flag visible — tap Verify Tailnet to test route"
                    },
                )
            }
        }
        _status.value = computed
        return computed
    }

    /**
     * Active probe that tests real TCP connectivity to configured Tailnet routes and core fleet
     * anchors. Useful on Samsung One UI / Android 15 or subnet-router Wi-Fi where Android hides
     * `tun0` even though Tailnet packets flow normally.
     */
    suspend fun probeReachability(
        context: Context,
        extraEndpoints: List<Pair<String, Int>> = emptyList(),
        timeoutMs: Int = 1800,
    ): TailnetStatus = withContext(Dispatchers.IO) {
        val base = refreshStatus(context)
        val targets = buildList {
            extraEndpoints.forEach { (h, p) ->
                val (cleanHost, cleanPort) = normalizeHostAndPort(h, p)
                if (cleanHost.isNotBlank() && cleanPort > 0 && isTailnetHost(cleanHost)) {
                    add(cleanHost to cleanPort)
                }
            }
            // Core Headscale / Constellation anchors
            add("100.64.99.1" to 22)      // demo-headscale
            add("100.64.99.3" to 22)      // demo-nexus
            add("100.64.99.6" to 22)      // demo-bastion
            add("100.64.99.26" to 8080)   // W5500 + RX 470 Qwen3.6-32B
            add("100.64.99.24" to 8081)   // GTX 1080 Ti Qwen3-14B
            add("100.64.99.7" to 8211)    // demo-lab llama.cpp
            add("100.64.99.17" to 8081)   // ROG Ally
            add("100.64.99.15" to 11434)  // Raspberry Pi 5 Ollama
            add("100.64.99.27" to 8888)   // demo-search SearXNG
        }.distinct()

        val hit = coroutineScope {
            targets.take(10).map { (host, port) ->
                async {
                    val ok = try {
                        Socket().use { s ->
                            s.connect(InetSocketAddress(host, port), timeoutMs)
                            true
                        }
                    } catch (_: Exception) {
                        false
                    }
                    if (ok) "$host:$port" else null
                }
            }.awaitAll().firstOrNull { it != null }
        }

        if (hit != null) {
            recordReachable(hit)
            refreshStatus(context)
        } else if (base.vpnTransportDetected) {
            val updated = base.copy(
                detail = base.detail + " • tunnel up (no probe target answered yet)"
            )
            _status.value = updated
            updated
        } else {
            val disconnected = TailnetStatus(
                state = TailnetState.DISCONNECTED,
                vpnTransportDetected = false,
                detail = "Tailnet unreachable — connect Tailscale VPN on this phone",
            )
            _status.value = disconnected
            disconnected
        }
    }

    /**
     * Returns true when either Android reports an active VPN/Tailnet interface OR a Tailnet host
     * has recently answered live traffic.
     */
    fun isVpnActive(context: Context): Boolean = refreshStatus(context).isConnectedOrReachable
}
