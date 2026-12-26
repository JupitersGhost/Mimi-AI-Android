package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.AppPreferences
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.RouteDao
import com.chirasu.mimiai.data.SyncedTailnetNode
import com.chirasu.mimiai.data.TailnetSyncMergeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Result of running a live Headscale / Tailnet mesh sync over SSH. */
data class TailnetAutoSyncResult(
    val ok: Boolean,
    val anchorHost: String,
    val sourceFormat: String, // "tailscale" | "headscale" | ""
    val peersDiscovered: Int = 0,
    val merge: TailnetSyncMergeResult? = null,
    val routesUpdated: Int = 0,
    val error: String? = null,
) {
    fun toSummary(): String = if (!ok) {
        "Tailnet sync failed${if (anchorHost.isNotBlank()) " ($anchorHost)" else ""}: ${error ?: "unknown error"}"
    } else {
        val m = merge
        val parts = mutableListOf<String>()
        parts += "Synced $peersDiscovered peer(s) via $anchorHost ($sourceFormat)"
        if (m != null) {
            if (m.updatedIpByHost.isNotEmpty()) {
                parts += "${m.updatedIpByHost.size} IP(s) updated"
            }
            if (m.addedHosts.isNotEmpty()) {
                parts += "${m.addedHosts.size} new Linux node(s): ${m.addedHosts.joinToString(", ")}"
            }
            if (routesUpdated > 0) {
                parts += "$routesUpdated AI route(s) updated"
            }
            if (m.updatedIpByHost.isEmpty() && m.addedHosts.isEmpty() && routesUpdated == 0) {
                parts += "fleet roster already up to date (${m.totalNodes} nodes)"
            }
        }
        parts.joinToString(" • ")
    }
}

/**
 * Dynamically syncs the Headscale / Tailscale mesh roster over SSH so Mimi-AI stays accurate
 * when node Tailscale IPs change, exit-node flags move, or new Linux machines join the mesh.
 *
 * Queries `tailscale status --json` (available on every Tailscale-joined Linux node) with an
 * automatic fallback to `headscale nodes list -o json` on Headscale controller hosts.
 */
object TailnetAutoSync {

    private val PREFERRED_ANCHORS = listOf(
        "demo-headscale",
        "demo-nexus",
        "demo-bastion",
        "demo-lab",
        "demo-handheld",
        "demo-pi5",
    )

    private const val SYNC_CMD =
        "(tailscale status --json 2>/dev/null || /usr/bin/tailscale status --json 2>/dev/null || " +
            "headscale nodes list -o json 2>/dev/null || /usr/local/bin/headscale nodes list -o json 2>/dev/null)"

    /**
     * Picks the best reachable & authenticated Linux anchor node, fetches the live mesh JSON over
     * Hybrid-PQC SSH, updates [FleetRegistry], persists overrides, and updates any matching
     * [com.chirasu.mimiai.data.RouteEntity] whose old IP changed.
     */
    suspend fun syncViaSsh(
        context: Context,
        prefs: AppPreferences = AppGraph.preferences,
        routeDao: RouteDao? = runCatching { AppGraph.db.routeDao() }.getOrNull(),
        preferredAnchorHost: String? = null,
    ): TailnetAutoSyncResult = withContext(Dispatchers.IO) {
        val keyedNodes = prefs.fleetKeyedNodes.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val savedPass = prefs.fleetSshPassword.first()
        val explicitKey = prefs.fleetSshKey.first().trim()
        val sshPort = prefs.fleetSshPort.first().takeIf { it in 1..65535 } ?: 22
        val effectiveKey = explicitKey.ifBlank { FleetKeyManager.readExistingPrivateKey(context) }

        if (effectiveKey.isBlank() && savedPass.isBlank()) {
            return@withContext TailnetAutoSyncResult(
                ok = false,
                anchorHost = "",
                sourceFormat = "",
                error = "No SSH key or fleet password configured. Set up SSH credentials in Constellation → SSH & Keys.",
            )
        }

        // Rank candidate anchors: explicit preference -> keyed preferred anchors -> other keyed -> preferred unkeyed
        val allNodes = FleetRegistry.ALL_NODES
        val candidates = buildList<FleetNode> {
            preferredAnchorHost?.takeIf { it.isNotBlank() }?.let { h ->
                FleetRegistry.byHostname(h)?.let { add(it) }
            }
            PREFERRED_ANCHORS.mapNotNull { FleetRegistry.byHostname(it) }
                .filter { it.hostname in keyedNodes }
                .forEach { if (it !in this) add(it) }
            allNodes.filter { it.hostname in keyedNodes }
                .forEach { if (it !in this) add(it) }
            PREFERRED_ANCHORS.mapNotNull { FleetRegistry.byHostname(it) }
                .forEach { if (it !in this) add(it) }
        }.take(6)

        var lastError = "No reachable Tailnet Linux node answered SSH."
        for (node in candidates) {
            if (!TailnetGuard.isTailnetHost(node.ip)) continue
            if (!FleetSsh.tcpReachable(node.ip, sshPort, timeoutMs = 2_000)) {
                lastError = "${node.hostname} (${node.ip}:$sshPort) unreachable"
                continue
            }
            val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
            val authMode = if (effectiveKey.isNotBlank()) "key" else "pass"
            val rawResult = runCatching {
                FleetSshPool.withSession(
                    node = node,
                    user = user,
                    port = sshPort,
                    authMode = authMode,
                    connector = {
                        if (effectiveKey.isNotBlank()) {
                            runCatching {
                                FleetSsh.openSession(node, user, sshPort, password = null, privateKey = effectiveKey, timeoutMs = 6_000)
                            }.getOrElse { e ->
                                if (savedPass.isNotBlank() && FleetSsh.isAuthFailure(e)) {
                                    FleetSsh.openSession(node, user, sshPort, password = savedPass, privateKey = null, timeoutMs = 6_000)
                                } else {
                                    throw e
                                }
                            }
                        } else {
                            FleetSsh.openSession(node, user, sshPort, password = savedPass, privateKey = null, timeoutMs = 6_000)
                        }
                    },
                ) { session, _ ->
                    val (stdout, stderr) = FleetSsh.exec(session, SYNC_CMD, timeoutMs = 10_000)
                    stdout.trim() to stderr.trim()
                }
            }
            val pair = rawResult.getOrNull()
            if (pair == null) {
                val e = rawResult.exceptionOrNull()
                lastError = "${node.hostname}: ${if (e != null) FleetSsh.describe(e, user) else "SSH error"}"
                continue
            }
            val (stdout, stderr) = pair
            if (stdout.isBlank()) {
                lastError = "${node.hostname}: empty response${if (stderr.isNotBlank()) " ($stderr)" else ""}"
                continue
            }

            TailnetGuard.recordReachable("${node.ip}:$sshPort")

            val (format, peers) = parseMeshJson(stdout)
            if (peers.isEmpty()) {
                lastError = "${node.hostname}: could not parse Tailscale/Headscale JSON"
                continue
            }

            val merge = FleetRegistry.applySyncedNodes(peers, persist = true)
            var routesUpdated = 0
            if (routeDao != null && merge.updatedIpByHost.isNotEmpty()) {
                val oldToNew = merge.updatedIpByHost.values.toMap()
                val routes = routeDao.getAll()
                routes.forEach { route ->
                    val newIp = oldToNew[route.host.trim()]
                    if (newIp != null && newIp != route.host) {
                        routeDao.upsert(route.copy(host = newIp))
                        routesUpdated++
                    }
                }
                if (routesUpdated > 0) {
                    runCatching { AppGraph.routeMonitor.checkAll() }
                }
            }
            if (merge.updatedIpByHost.isNotEmpty()) {
                merge.updatedIpByHost.values.forEach { (oldIp, _) ->
                    FleetSshPool.invalidateHost(oldIp)
                }
            }

            return@withContext TailnetAutoSyncResult(
                ok = true,
                anchorHost = node.hostname,
                sourceFormat = format,
                peersDiscovered = peers.size,
                merge = merge,
                routesUpdated = routesUpdated,
            )
        }

        TailnetAutoSyncResult(
            ok = false,
            anchorHost = candidates.firstOrNull()?.hostname.orEmpty(),
            sourceFormat = "",
            error = lastError,
        )
    }

    /**
     * Parses either `tailscale status --json` (JSON object with `Self` + `Peer`) or
     * `headscale nodes list -o json` (JSON array of node objects).
     */
    fun parseMeshJson(raw: String): Pair<String, List<SyncedTailnetNode>> {
        val trimmed = raw.trim()
        val parsed = runCatching { MiniJson.parse(trimmed) }.getOrNull() ?: return "" to emptyList()
        return when (parsed) {
            is Map<*, *> -> "tailscale" to parseTailscaleStatusMap(parsed)
            is List<*> -> "headscale" to parseHeadscaleNodesList(parsed)
            else -> "" to emptyList()
        }
    }

    fun parseTailscaleStatusJson(raw: String): List<SyncedTailnetNode> =
        parseMeshJson(raw).second

    private fun parseTailscaleStatusMap(root: Map<*, *>): List<SyncedTailnetNode> {
        val out = mutableListOf<SyncedTailnetNode>()
        fun extractPeer(obj: Any?) {
            val map = obj as? Map<*, *> ?: return
            val dnsName = (map["DNSName"] as? String).orEmpty().trim().trimEnd('.')
            val hostName = (map["HostName"] as? String).orEmpty().trim()
            val resolvedHost = when {
                dnsName.isNotBlank() -> dnsName.substringBefore('.').lowercase()
                hostName.isNotBlank() -> hostName.substringBefore('.').lowercase()
                else -> ""
            }
            if (resolvedHost.isBlank()) return
            val ips = (map["TailscaleIPs"] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
            val ipv4 = ips.firstOrNull { isTailnetIpv4(it.trim()) }?.trim() ?: return
            val os = (map["OS"] as? String).orEmpty().trim().ifBlank { "linux" }
            val online = (map["Online"] as? Boolean) ?: true
            val exitOpt = (map["ExitNodeOption"] as? Boolean) ?: false
            val exitActive = (map["ExitNode"] as? Boolean) ?: false
            out += SyncedTailnetNode(
                hostname = resolvedHost,
                ip = ipv4,
                os = os,
                isExitNode = exitOpt || exitActive,
                online = online,
            )
        }
        extractPeer(root["Self"])
        val peers = root["Peer"] as? Map<*, *>
        peers?.values?.forEach { extractPeer(it) }
        return out.distinctBy { it.hostname.lowercase() }
    }

    private fun parseHeadscaleNodesList(list: List<*>): List<SyncedTailnetNode> {
        val out = mutableListOf<SyncedTailnetNode>()
        list.forEach { item ->
            val map = item as? Map<*, *> ?: return@forEach
            val given = (map["given_name"] as? String).orEmpty().trim()
            val name = (map["name"] as? String).orEmpty().trim()
            val host = (given.ifBlank { name }).substringBefore('.').lowercase()
            if (host.isBlank()) return@forEach
            val ips = (map["ip_addresses"] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
            val ipv4 = ips.firstOrNull { isTailnetIpv4(it.trim()) }?.trim() ?: return@forEach
            val online = (map["online"] as? Boolean) ?: true
            val routes = (map["available_routes"] as? List<*>)?.mapNotNull { it as? String }.orEmpty() +
                (map["approved_routes"] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
            val isExit = routes.any { it == "0.0.0.0/0" || it == "::/0" }
            out += SyncedTailnetNode(
                hostname = host,
                ip = ipv4,
                os = "linux",
                isExitNode = isExit,
                online = online,
            )
        }
        return out.distinctBy { it.hostname.lowercase() }
    }

    private fun isTailnetIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val o0 = parts[0].toIntOrNull() ?: return false
        val o1 = parts[1].toIntOrNull() ?: return false
        val o2 = parts[2].toIntOrNull() ?: return false
        val o3 = parts[3].toIntOrNull() ?: return false
        return o0 == 100 && o1 in 64..127 && o2 in 0..255 && o3 in 0..255
    }

    /** Minimal zero-dependency JSON parser so parsing is identical on Android & JVM unit tests. */
    private class MiniJson(private val s: String) {
        private var pos = 0

        companion object {
            fun parse(input: String): Any? = MiniJson(input).parseValue()
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { pos += 4; true }
                'f' -> { pos += 5; false }
                'n' -> { pos += 4; null }
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return map }
            while (pos < s.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos < s.length && s[pos] == ':') pos++
                map[key] = parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') { pos++; continue }
                if (pos < s.length && s[pos] == '}') { pos++; break }
                break
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return list }
            while (pos < s.length) {
                list += parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') { pos++; continue }
                if (pos < s.length && s[pos] == ']') { pos++; break }
                break
            }
            return list
        }

        private fun parseString(): String {
            if (pos >= s.length || s[pos] != '"') return ""
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> if (pos < s.length) {
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> if (pos + 4 <= s.length) {
                                val hex = s.substring(pos, pos + 4)
                                pos += 4
                                hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun parseNumber(): Number {
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] in "+-.eE")) pos++
            val token = s.substring(start, pos)
            return token.toLongOrNull() ?: token.toDoubleOrNull() ?: 0
        }
    }
}
