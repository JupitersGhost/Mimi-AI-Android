package com.chirasu.mimiai.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Lightweight snapshot of a Tailnet peer learned from `tailscale status --json`
 * or `headscale nodes list -o json`.
 */
data class SyncedTailnetNode(
    val hostname: String,
    val ip: String,
    val os: String = "linux",
    val isExitNode: Boolean = false,
    val online: Boolean = true,
)

/** Classification for every device across the user's entire network (Linux, Windows, Mobile, Router, LAN). */
enum class NetworkNodeKind(val badge: String) {
    LINUX_SSH("Linux SSH"),
    WINDOWS_SSH("Windows"),
    MOBILE_PEER("Mobile"),
    ROUTER_GATEWAY("Gateway"),
    LAN_DEVICE("LAN Device"),
}

/**
 * Unified network inventory record covering the entire Tailnet + discovered LAN topology
 * (while keeping [FleetRegistry.ALL_NODES] strictly Linux SSH nodes for backward compatibility).
 */
data class NetworkPeer(
    val id: String,
    val hostname: String,
    val ip: String,
    val os: String,
    val kind: NetworkNodeKind,
    val online: Boolean = true,
    val isExitNode: Boolean = false,
    val macAddress: String = "",
    val detail: String = "",
    val lastSeenMs: Long = System.currentTimeMillis(),
)

/** Summary returned by [FleetRegistry.applySyncedNodes]. */
data class TailnetSyncMergeResult(
    val updatedIpByHost: Map<String, Pair<String, String>>, // hostname -> (oldIp, newIp)
    val addedHosts: List<String>,
    val totalNodes: Int,
)

/**
 * Represents a single Linux machine on the user's Headscale / Tailscale network.
 *
 * [residentPersonas] are the characters who live on this machine (e.g. demo-exit-01 -> Shiori).
 * [defaultUser] is the Linux account Mimi signs in as.
 */
data class FleetNode(
    val hostname: String,
    val ip: String,
    val os: String,
    val residentPersonas: List<String>,
    val defaultUser: String,
    val isExitNode: Boolean = false,
    val description: String = "",
    val tags: Set<String> = emptySet(),
) {
    /** Primary (first-listed) resident operative who answers by default for this host. */
    val primaryResident: String get() = residentPersonas.firstOrNull() ?: hostname

    /** "Shiori, The Spectre, Resonara, Astore" */
    val personaLabel: String get() = residentPersonas.joinToString(", ")

    /** "demo-exit-01 — Shiori, The Spectre, Resonara, Astore" */
    val displayName: String get() = if (residentPersonas.isEmpty()) hostname else "$hostname — $personaLabel"
}

/**
 * Registry of the Linux fleet across the Headscale mesh.
 *
 * Mobile devices (demo-mobile-01, demo-mobile-02, demo-mobile-03) and the Windows workstation
 * (demo-gpu-win) are intentionally excluded: Mimi only oversees the Linux machines.
 *
 * Supports dynamic IP/exit-node updates and newly joined Linux nodes discovered via
 * [com.chirasu.mimiai.network.TailnetAutoSync] and persisted in `fleet_keys/tailnet_sync.tsv`.
 */
object FleetRegistry {

    private val EXCLUDED_NON_LINUX_HOSTS = setOf(
        "demo-mobile-01", "demo-mobile-02", "demo-mobile-03", "demo-gpu-win",
    )

    val STATIC_NODES: List<FleetNode> = listOf(
        FleetNode("demo-headscale", "100.64.99.1", "Linux", listOf("Frita"), "operator", description = "Primary Shroud Node", tags = setOf("headscale", "network", "sbc", "core")),
        FleetNode("demo-exit-01", "100.64.99.4", "Linux", listOf("Shiori", "The Spectre", "Resonara", "Astore"), "operator", isExitNode = true, description = "Exit Node", tags = setOf("exit", "network", "laptop", "crypto")),
        FleetNode("demo-bastion", "100.64.99.6", "Linux", listOf("Kagura"), "operator", description = "Validation & Bastion", tags = setOf("security", "bastion", "core")),
        FleetNode("demo-ops-01", "100.64.99.16", "Linux", listOf("Yomi", "Karin"), "operator", description = "Stealth & CyberOps", tags = setOf("security", "stealth", "laptop")),
        FleetNode("demo-ci-01", "100.64.99.14", "Linux", listOf("Mitsu"), "operator", description = "CI/CD & Builds", tags = setOf("ci", "builds", "laptop")),
        FleetNode("demo-testbed", "100.64.99.21", "Linux", listOf("Kikku"), "operator", description = "Chaos Testbed", tags = setOf("security", "stealth", "sbc")),
        FleetNode("demo-edge-01", "100.64.99.30", "Linux", listOf("Maya"), "operator", tags = setOf("sbc")),
        FleetNode("demo-sentinel", "100.64.99.9", "Linux", listOf("Akari"), "operator", description = "Support Sentinel", tags = setOf("sentinel", "sbc")),
        FleetNode("demo-gateway", "100.64.99.5", "Linux", listOf("Mirai"), "operator", description = "Encrypted Gateway", tags = setOf("security", "network", "sbc")),
        FleetNode("demo-worker-01", "100.64.99.12", "Linux", listOf("Astrae"), "operator", description = "Entropy & Bots", tags = setOf("ai", "bot", "sbc")),
        FleetNode("demo-lab", "100.64.99.7", "Linux", listOf("Ayatoki", "Sayuri", "Cipher-tan", "Echo-tan", "Aura-tan"), "operator", description = "Research Lab", tags = setOf("lab", "ai", "pqc", "core")),
        FleetNode("demo-field-01", "100.64.99.11", "Linux", listOf("Kaede", "Yume"), "operator", description = "Field Navigator", tags = setOf("laptop")),
        FleetNode("demo-ledger", "100.64.99.31", "Linux", listOf("Kasumi"), "operator", description = "Ledger Host", tags = setOf("blockchain", "bot", "sbc")),
        FleetNode("demo-handheld", "100.64.99.17", "Linux", listOf("Mimi", "Yume"), "operator", description = "ROG Ally", tags = setOf("ai", "handheld", "core")),
        FleetNode("demo-diag", "100.64.99.2", "Linux", listOf("Alta"), "operator", description = "Diagnostics & Mod", tags = setOf("bot", "sbc")),
        FleetNode("demo-web", "100.64.99.23", "Linux", listOf("Aru"), "operator", description = "Web & Edge Node", tags = setOf("network", "sbc")),
        FleetNode("demo-nexus", "100.64.99.3", "Linux", listOf("Himari"), "operator", isExitNode = true, description = "Exit Node", tags = setOf("exit", "headscale", "network", "sbc", "core")),
        FleetNode("demo-mcu", "100.64.99.18", "Linux", listOf("Hibiki"), "operator", description = "Edge & MCU Node", tags = setOf("lab", "sbc")),
        FleetNode("demo-pi5", "100.64.99.15", "Linux", listOf("Aoi", "Null Order Bots"), "operator", description = "Raspberry Pi 5", tags = setOf("ai", "bot", "sbc", "core")),
        FleetNode("demo-collector", "100.64.99.8", "Linux", listOf("Mikan"), "operator", description = "Data Harvester", tags = setOf("sbc")),
        FleetNode("demo-edge-02", "100.64.99.29", "Linux", listOf("Rika"), "operator", tags = setOf("sbc")),
        FleetNode("demo-forensics", "100.64.99.13", "Linux", listOf("Rena"), "operator", description = "Stealth Forensics", tags = setOf("security", "stealth", "sbc")),
        FleetNode("demo-defense", "100.64.99.20", "Linux", listOf("Mashu"), "operator", description = "Cyber Defense", tags = setOf("security", "sbc")),
        FleetNode("demo-search", "100.64.99.27", "Linux", listOf("Hayane"), "operator", description = "SearXNG & Recon", tags = setOf("ai", "network", "stealth")),
        FleetNode("demo-edge-03", "100.64.99.25", "Linux", listOf("Shizune"), "operator", tags = setOf("sbc")),
        FleetNode("demo-sensors", "100.64.99.19", "Linux", listOf("Goro"), "operator", description = "Blockchain & Sensors", tags = setOf("blockchain", "bot", "sbc")),
        FleetNode("demo-guardian", "100.64.99.10", "Linux", listOf("Kokoro"), "operator", description = "Guardian Node", tags = setOf("security", "sbc")),
    )

    private val _nodesFlow = MutableStateFlow<List<FleetNode>>(STATIC_NODES)
    val nodesFlow: StateFlow<List<FleetNode>> = _nodesFlow.asStateFlow()

    /** Dynamic snapshot of all fleet nodes (static roster + persisted Tailnet sync overrides/additions). */
    val ALL_NODES: List<FleetNode>
        get() = _nodesFlow.value

    private val knownNonLinuxPeers = listOf(
        NetworkPeer("demo-gpu-02", "demo-gpu-02", "100.64.99.26", "Dual-GPU Rig", NetworkNodeKind.WINDOWS_SSH, detail = "tessa@demo-axios · Custom PC (32GB RAM, W5500 + RX 470 16GB · Qwen3.6-32B :8080)"),
        NetworkPeer("demo-gpu-win", "demo-gpu-win", "100.64.99.24", "Windows", NetworkNodeKind.WINDOWS_SSH, detail = "GTX 1080 Ti Workstation (port 8081)"),
        NetworkPeer("demo-mobile-01", "demo-mobile-01", "", "Android", NetworkNodeKind.MOBILE_PEER, detail = "Kisaragi Yumeka 'Yume' (O1-024 · iPhone 16 Pro Max 1TB)"),
        NetworkPeer("demo-mobile-02", "demo-mobile-02", "", "Windows / Mobile", NetworkNodeKind.MOBILE_PEER, detail = "Kuroha Yui (O1-020 · kuroha@demo-mobile-02 · W11 Ryzen PC)"),
        NetworkPeer("demo-mobile-03", "demo-mobile-03", "", "Android", NetworkNodeKind.MOBILE_PEER, detail = "Dr. Tessa Ashcroft (O1-030 · Mobile Peer)"),
    )

    /** Dedicated GPU inference workstations managed via fallback-ready SSH / HTTP Control Plane. */
    val WORKSTATION_GPU_PEERS: List<NetworkPeer>
        get() = listOf(
            NetworkPeer("demo-gpu-win", "demo-gpu-win", "100.64.99.24", "Windows", NetworkNodeKind.WINDOWS_SSH, detail = "GTX 1080 Ti Workstation (Qwen3-14B :8081)"),
            NetworkPeer("demo-gpu-02", "demo-gpu-02", "100.64.99.26", "Workstation", NetworkNodeKind.WINDOWS_SSH, detail = "tessa@demo-axios · Custom PC (32GB RAM, W5500 + RX 470 16GB · Qwen3.6-32B :8080)"),
        )

    private val syncedNonLinuxPeers = java.util.concurrent.ConcurrentHashMap<String, NetworkPeer>()
    private val discoveredLanPeers = java.util.concurrent.ConcurrentHashMap<String, NetworkPeer>()

    private val _allNetworkPeersFlow = MutableStateFlow<List<NetworkPeer>>(buildFullNetworkList())
    /** Complete network inventory: Linux SSH Fleet + Windows + Mobile Tailnet peers + Discovered LAN/Gateway devices. */
    val allNetworkPeersFlow: StateFlow<List<NetworkPeer>> = _allNetworkPeersFlow.asStateFlow()

    private fun buildFullNetworkList(): List<NetworkPeer> {
        val linuxPeers = _nodesFlow.value.map { n ->
            NetworkPeer(
                id = "linux:${n.hostname}",
                hostname = n.hostname,
                ip = n.ip,
                os = n.os,
                kind = NetworkNodeKind.LINUX_SSH,
                online = true,
                isExitNode = n.isExitNode,
                detail = n.displayName,
            )
        }
        val nonLinuxMap = linkedMapOf<String, NetworkPeer>()
        knownNonLinuxPeers.forEach { nonLinuxMap[it.hostname.lowercase()] = it }
        syncedNonLinuxPeers.forEach { (k, v) -> nonLinuxMap[k] = v }
        val lanList = discoveredLanPeers.values.sortedBy { it.ip }
        return linuxPeers + nonLinuxMap.values.sortedBy { it.hostname } + lanList
    }

    /** Records non-Linux Tailnet peers (Windows, Android, iOS, macOS) from Headscale/Tailscale sync. */
    fun updateNonLinuxTailnetPeers(peers: List<SyncedTailnetNode>) {
        val staticHosts = STATIC_NODES.map { it.hostname.lowercase() }.toSet()
        peers.forEach { p ->
            val host = p.hostname.trim().lowercase().substringBefore('.')
            if (host.isBlank() || host in staticHosts) return@forEach
            val isLinux = p.os.equals("linux", ignoreCase = true) && host !in EXCLUDED_NON_LINUX_HOSTS
            if (isLinux) return@forEach
            val kind = when {
                p.os.contains("win", ignoreCase = true) || host == "demo-gpu-win" -> NetworkNodeKind.WINDOWS_SSH
                p.os.contains("android", ignoreCase = true) || p.os.contains("ios", ignoreCase = true) ||
                    host in EXCLUDED_NON_LINUX_HOSTS -> NetworkNodeKind.MOBILE_PEER
                else -> NetworkNodeKind.LAN_DEVICE
            }
            syncedNonLinuxPeers[host] = NetworkPeer(
                id = "peer:$host",
                hostname = host,
                ip = p.ip,
                os = p.os.replaceFirstChar { it.uppercase() },
                kind = kind,
                online = p.online,
                isExitNode = p.isExitNode,
                detail = "Tailnet ${p.os} peer",
            )
        }
        _allNetworkPeersFlow.value = buildFullNetworkList()
    }

    /** Updates discovered non-Tailscale LAN devices (routers, switches, APs, NAS, ESP32s). */
    fun updateDiscoveredLanDevices(devices: List<NetworkPeer>) {
        discoveredLanPeers.clear()
        devices.forEach { d -> discoveredLanPeers[d.ip] = d }
        _allNetworkPeersFlow.value = buildFullNetworkList()
    }

    @Volatile
    private var syncFile: File? = null

    private val syncedOverrides = java.util.concurrent.ConcurrentHashMap<String, SyncedTailnetNode>()

    /** Loads any persisted Tailnet sync overrides from `filesDir/fleet_keys/tailnet_sync.tsv`. */
    fun initSyncStore(context: Context) {
        val dir = File(context.applicationContext.filesDir, "fleet_keys").apply { mkdirs() }
        val file = File(dir, "tailnet_sync.tsv")
        syncFile = file
        if (!file.exists()) return
        runCatching {
            val loaded = parseSyncTsv(file.readText(Charsets.UTF_8))
            if (loaded.isNotEmpty()) {
                applySyncedNodes(loaded, persist = false)
            }
        }
    }

    /**
     * Merges [peers] learned from Headscale / Tailscale into the live fleet roster.
     * - Known static nodes keep their personas, defaultUser, description, and tags, while updating IP and exit-node flag.
     * - Newly discovered Linux peers on `100.64.99.0/10` are appended to the roster.
     * - Non-Linux peers (Android, iOS, Windows, macOS) are ignored.
     */
    fun applySyncedNodes(
        peers: List<SyncedTailnetNode>,
        persist: Boolean = true,
    ): TailnetSyncMergeResult {
        val previousByHost = _nodesFlow.value.associateBy { it.hostname.lowercase() }
        val staticByHost = STATIC_NODES.associateBy { it.hostname.lowercase() }

        peers.forEach { raw ->
            val host = raw.hostname.trim().lowercase().substringBefore('.')
            val ip = raw.ip.trim()
            if (host.isBlank() || !isTailnetIpv4(ip)) return@forEach
            val isStatic = host in staticByHost
            if (!isStatic) {
                if (host in EXCLUDED_NON_LINUX_HOSTS) return@forEach
                if (!raw.os.equals("linux", ignoreCase = true)) return@forEach
            }
            syncedOverrides[host] = raw.copy(hostname = host, ip = ip)
        }

        val updatedIps = linkedMapOf<String, Pair<String, String>>()
        val mergedStatic = STATIC_NODES.map { base ->
            val key = base.hostname.lowercase()
            val override = syncedOverrides[key]
            if (override == null) {
                base
            } else {
                val prevIp = previousByHost[key]?.ip ?: base.ip
                if (override.ip != prevIp) {
                    updatedIps[base.hostname] = prevIp to override.ip
                }
                base.copy(
                    ip = override.ip,
                    isExitNode = base.isExitNode || override.isExitNode,
                    tags = if (override.isExitNode) base.tags + "exit" else base.tags,
                )
            }
        }

        val addedHosts = mutableListOf<String>()
        val extraNodes = syncedOverrides.values
            .filter { it.hostname.lowercase() !in staticByHost }
            .sortedBy { it.hostname }
            .map { extra ->
                val key = extra.hostname.lowercase()
                val prev = previousByHost[key]
                if (prev == null) {
                    addedHosts += extra.hostname
                } else if (prev.ip != extra.ip) {
                    updatedIps[extra.hostname] = prev.ip to extra.ip
                }
                FleetNode(
                    hostname = extra.hostname,
                    ip = extra.ip,
                    os = "Linux",
                    residentPersonas = emptyList(),
                    defaultUser = "meshadmin",
                    isExitNode = extra.isExitNode,
                    description = if (extra.isExitNode) "Exit Node (Tailnet Sync)" else "Discovered via Tailnet",
                    tags = buildSet {
                        add("synced")
                        if (extra.isExitNode) add("exit")
                    },
                )
            }

        val combined = mergedStatic + extraNodes
        _nodesFlow.value = combined
        updateNonLinuxTailnetPeers(peers)

        if (persist) {
            syncFile?.let { file ->
                runCatching {
                    file.parentFile?.mkdirs()
                    val tmp = File(file.parentFile, "${file.name}.tmp")
                    tmp.writeText(formatSyncTsv(syncedOverrides.values.sortedBy { it.hostname }), Charsets.UTF_8)
                    if (!tmp.renameTo(file)) {
                        tmp.copyTo(file, overwrite = true)
                        tmp.delete()
                    }
                }
            }
        }

        return TailnetSyncMergeResult(
            updatedIpByHost = updatedIps,
            addedHosts = addedHosts,
            totalNodes = combined.size,
        )
    }

    /** Resets dynamic Tailnet sync overrides back to [STATIC_NODES] (for unit tests or troubleshooting). */
    fun resetSyncedNodes(clearFile: Boolean = false) {
        syncedOverrides.clear()
        _nodesFlow.value = STATIC_NODES
        if (clearFile) {
            runCatching { syncFile?.delete() }
        }
    }

    internal fun formatSyncTsv(nodes: List<SyncedTailnetNode>): String = buildString {
        nodes.forEach { n ->
            append(n.hostname.replace('\t', ' ').replace('\n', ' '))
            append('\t')
            append(n.ip.replace('\t', ' ').replace('\n', ' '))
            append('\t')
            append(n.os.replace('\t', ' ').replace('\n', ' '))
            append('\t')
            append(if (n.isExitNode) "1" else "0")
            append('\n')
        }
    }

    internal fun parseSyncTsv(tsv: String): List<SyncedTailnetNode> =
        tsv.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 2) return@mapNotNull null
                val host = parts[0].trim()
                val ip = parts[1].trim()
                val os = parts.getOrNull(2)?.trim().orEmpty().ifBlank { "linux" }
                val isExit = parts.getOrNull(3)?.trim() == "1"
                if (host.isBlank() || !isTailnetIpv4(ip)) null
                else SyncedTailnetNode(hostname = host, ip = ip, os = os, isExitNode = isExit)
            }
            .toList()

    private fun isTailnetIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val o0 = parts[0].toIntOrNull() ?: return false
        val o1 = parts[1].toIntOrNull() ?: return false
        val o2 = parts[2].toIntOrNull() ?: return false
        val o3 = parts[3].toIntOrNull() ?: return false
        return o0 == 100 && o1 in 64..127 && o2 in 0..255 && o3 in 0..255
    }

    /** Dynamic OS strings learned from live SSH probes (hostname -> e.g. "Void Linux", "Fedora"). */
    private val detectedOsByHost = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun recordDetectedOs(hostname: String, osInfo: String) {
        val clean = osInfo.trim()
        if (clean.isNotBlank() && !clean.equals("Linux", ignoreCase = true)) {
            detectedOsByHost[hostname.lowercase()] = clean
        }
    }

    fun detectedOs(hostname: String): String = detectedOsByHost[hostname.lowercase()].orEmpty()

    /** Clears learned OS cache (for unit tests). */
    fun clearDetectedOsCache() {
        detectedOsByHost.clear()
    }

    /**
     * Words inside persona names that must never count as a match on their own ("The Spectre" -> "the").
     * "mimi" is excluded too: fleet checks only happen in Mimi's own chat, so her name is
     * how the user addresses her — demo-handheld is reached by hostname or "ROG"/"Ally".
     */
    private val PERSONA_STOPWORDS = setOf("the", "and", "bots", "order", "null", "tan", "mimi")

    /**
     * Short suffixes of `jupiter*` hostnames that are unambiguous enough to match on their own
     * when the user asks a fleet question (e.g. "check luminara", "how is aegis", "ping shroud").
     */
    private val UNAMBIGUOUS_HOST_SUFFIXES = setOf(
        "shroud", "aegis", "blade", "builds", "dagger", "element", "fusion",
        "isolation", "lab", "ledger", "luminara", "nexus", "orbit", "prism",
        "pulse", "ripple", "shadows", "shield", "static", "storm", "ward",
    )

    private val INFRA_NOUN_REGEX = Regex(
        "(?i)\\b(node|server|machine|host|box|ssh|ping|telemetry|uptime|load|cpu|ram|memory|disk|disks|storage|lsblk|ip|tailscale|headscale|derp|ports?|services?|daemons?|runit|temps?|thermals?|gpu|vram|sensors?|battery|processes|docker|podman|containers?|logs?|journalctl|dmesg|triage|diagnos(?:e|tics?)|reboot|rebot|rebooot|restart|restrat|restar|shutdown|shut\\s+down|poweroff|power\\s+off|turn\\s+off|update|upadte|udpate|upgrade|install|instal|package|xbps|dnf|apt|ostree|command|exec|terminal|pqc|ml-?kem|sntrup|quantum|cipher|kex)\\b"
    )

    fun byHostname(hostname: String): FleetNode? = ALL_NODES.firstOrNull { it.hostname.equals(hostname, true) }

    /** Most nodes Mimi will check from a single message (keeps the prompt within a 4K window). */
    const val MAX_TARGETS_PER_MESSAGE = 8

    /** Resolves the first fleet target mentioned in a free-form query. */
    fun resolveTarget(query: String, activeCharacterId: String? = null): FleetNode? =
        resolveTargets(query, activeCharacterId).firstOrNull()

    /**
     * Resolves semantic node groups (role tags or dynamically learned OS distros), such as
     * `"exit nodes"`, `"security nodes"`, `"ai nodes"`, `"all void nodes"`, `"all fedora nodes"`.
     */
    fun resolveGroupTargets(query: String): List<FleetNode> {
        val lower = query.lowercase()
        val matched = when {
            Regex("\\b(?:all\\s+)?exit[-\\s]?nodes?\\b|@exit\\b").containsMatchIn(lower) ->
                ALL_NODES.filter { it.isExitNode || "exit" in it.tags }
            Regex("\\b(?:all\\s+)?(?:headscale|network|core)\\s+(?:nodes?|hosts?|servers?|boxes?)\\b|@(?:headscale|core)\\b").containsMatchIn(lower) -> {
                val tag = when {
                    lower.contains("headscale") -> "headscale"
                    lower.contains("core") -> "core"
                    else -> "network"
                }
                ALL_NODES.filter { tag in it.tags }
            }
            Regex("\\b(?:all\\s+)?(?:security|defense|firewall|stealth)\\s+(?:nodes?|hosts?|servers?|boxes?)\\b|@security\\b").containsMatchIn(lower) ->
                ALL_NODES.filter { "security" in it.tags || "stealth" in it.tags }
            Regex("\\b(?:all\\s+)?(?:ai|gpu|inference)\\s+(?:nodes?|hosts?|servers?|boxes?)\\b|@(?:ai|gpu)\\b").containsMatchIn(lower) ->
                ALL_NODES.filter { "ai" in it.tags }
            Regex("\\b(?:all\\s+)?(?:blockchain|ledger)\\s+(?:nodes?|hosts?|servers?|boxes?)\\b|@blockchain\\b").containsMatchIn(lower) ->
                ALL_NODES.filter { "blockchain" in it.tags }
            Regex("\\b(?:all\\s+)?(?:ci|build|builds)\\s+(?:nodes?|hosts?|servers?|boxes?)\\b|@ci\\b").containsMatchIn(lower) ->
                ALL_NODES.filter { "ci" in it.tags }
            Regex("\\b(?:all\\s+)?(?:lab|research)\\s+(?:nodes?|hosts?|servers?|boxes?)\\b|@lab\\b").containsMatchIn(lower) ->
                ALL_NODES.filter { "lab" in it.tags }
            Regex("\\b(?:all\\s+)?(?:laptop|laptops)\\s*(?:nodes?|hosts?)?\\b|@laptops?\\b").containsMatchIn(lower) ->
                ALL_NODES.filter { "laptop" in it.tags }
            Regex("\\b(?:all\\s+)?(?:void|fedora|bazzite|armbian|debian|ubuntu|arch|parrot)\\s+(?:linux\\s+)?(?:nodes?|hosts?|servers?|machines?|boxes?)\\b").containsMatchIn(lower) -> {
                val distro = Regex("\\b(void|fedora|bazzite|armbian|debian|ubuntu|arch|parrot)\\b")
                    .find(lower)?.groupValues?.getOrNull(1).orEmpty()
                if (distro.isNotBlank()) {
                    ALL_NODES.filter { n ->
                        detectedOs(n.hostname).contains(distro, ignoreCase = true)
                    }
                } else emptyList()
            }
            else -> emptyList()
        }
        return matched.take(MAX_TARGETS_PER_MESSAGE)
    }

    /**
     * Every node mentioned in [query], in the order they were mentioned (so "how are Astrae and
     * Shiori?" reports Astrae first). Matches IP, hostname, alias, resident persona name, or
     * semantic node group (e.g. "exit nodes", "security nodes", "void nodes").
     * Capped at [MAX_TARGETS_PER_MESSAGE].
     */
    fun resolveTargets(query: String, activeCharacterId: String? = null): List<FleetNode> {
        val lower = query.lowercase()
        val hasInfraNoun = INFRA_NOUN_REGEX.containsMatchIn(lower)
        val hasFleetVerb = FLEET_PROBE_REGEX.containsMatchIn(lower)
        val direct = ALL_NODES
            .mapNotNull { node ->
                firstMention(
                    node = node,
                    lower = lower,
                    activeCharacterId = activeCharacterId,
                    hasInfraNoun = hasInfraNoun,
                    hasFleetVerb = hasFleetVerb,
                )?.let { node to it }
            }
            .sortedBy { it.second }
            .map { it.first }
        if (direct.isNotEmpty()) return direct.take(MAX_TARGETS_PER_MESSAGE)
        return resolveGroupTargets(query)
    }

    /** Position of the earliest reference to [node] in [lower], or null if it isn't mentioned. */
    private fun firstMention(
        node: FleetNode,
        lower: String,
        activeCharacterId: String?,
        hasInfraNoun: Boolean,
        hasFleetVerb: Boolean,
    ): Int? {
        val hits = mutableListOf<Int>()
        // IP, without "100.64.99.1" matching inside "100.64.99.12"
        Regex("(?<![0-9.])" + Regex.escape(node.ip) + "(?![0-9])").find(lower)?.let { hits += it.range.first }
        lower.indexOf(node.hostname).takeIf { it >= 0 }?.let { hits += it }

        // Support spaced "jupiter <suffix>" (e.g. "jupiter ward", "jupiter lab", "jupiter prism")
        // as well as unambiguous bare suffixes ("luminara", "aegis", "shroud", etc.)
        if (node.hostname.startsWith("jupiter")) {
            val suffix = node.hostname.removePrefix("jupiter")
            Regex("\\bjupiter\\s+" + Regex.escape(suffix) + "\\b").find(lower)?.let { hits += it.range.first }
            val explicitNodeWord = Regex("\\b(node|server|machine|host|box)\\s+" + Regex.escape(suffix) + "\\b").containsMatchIn(lower)
            if (suffix in UNAMBIGUOUS_HOST_SUFFIXES || explicitNodeWord || (hasInfraNoun && suffix.length >= 4 && suffix !in setOf("dawn", "leaf"))) {
                Regex("\\b" + Regex.escape(suffix) + "\\b").find(lower)?.let { hits += it.range.first }
            }
        }
        if (node.hostname == "demo-exit-01") {
            Regex("\\b(cobra\\s+makura|makura|demo-courier|demo-exit-01)\\b").find(lower)?.let { hits += it.range.first }
        }
        if (node.hostname == "demo-ci-01") {
            Regex("\\b(demo-ci-01|cobra\\s+builds)\\b").find(lower)?.let { hits += it.range.first }
        }
        if (node.hostname == "demo-lab") {
            Regex("\\b(demo-lab|cobra\\s+lab|demo-forge)\\b").find(lower)?.let { hits += it.range.first }
        }
        if (node.hostname == "demo-ops-01") {
            Regex("\\b(demo-eyes)\\b").find(lower)?.let { hits += it.range.first }
        }
        if (node.hostname == "demo-field-01") {
            Regex("\\b(demo-field-01)\\b").find(lower)?.let { hits += it.range.first }
        }
        if (node.hostname == "demo-handheld") {
            Regex("\\b(rog(\\s+ally)?|ally)\\b").find(lower)?.let {
                if (it.value.startsWith("rog") || hasInfraNoun || hasFleetVerb) {
                    hits += it.range.first
                }
            }
        }

        node.residentPersonas.forEach { persona ->
            val p = persona.lowercase()
            // Prevent Aoi self-lockout: when chatting directly with Midori Aoi, "Aoi" is how the user
            // addresses her, not a request to SSH into demo-pi5 — unless paired with explicit infra terms.
            if (p == "aoi" && activeCharacterId == BuiltIns.CHARACTER_AOI && !hasInfraNoun) {
                return@forEach
            }
            if (p.contains(' ')) {
                // Full multi-word name ("the spectre", "null order bots")
                lower.indexOf(p).takeIf { it >= 0 }?.let { hits += it }
            }
            p.removeSuffix("-tan").split(' ', '-')
                .filter { it.length >= 3 && it !in PERSONA_STOPWORDS }
                .forEach { word ->
                    if (word == "aoi" && activeCharacterId == BuiltIns.CHARACTER_AOI && !hasInfraNoun) {
                        return@forEach
                    }
                    Regex("\\b" + Regex.escape(word) + "(-tan)?\\b").find(lower)?.let { hits += it.range.first }
                }
        }
        return hits.minOrNull()
    }

    private val SITREP_REGEX = Regex(
        "(?i)^/sitrep\\b|\\b(" +
            "sitrep|situation report|status report|fleet report|constellation report|grid report|" +
            "fleet sitrep|constellation sitrep|grid sitrep|" +
            "fleet status|constellation status|grid status|network status|" +
            "fleet health|constellation health|grid health|" +
            "(status|health) of (the )?(entire |whole )?(fleet|grid|constellation|network|all (the )?(nodes|machines|servers|devices|systems))|" +
            "how (is|are) (the )?(entire |whole )?(fleet|grid|constellation|network)|" +
            "how (is|are) (everyone|everybody)( doing)?|" +
            "how are all (the )?(nodes|machines|servers|devices|systems)( doing)?|" +
            "check( on| in on)? (everyone|everybody|all (the )?(nodes|machines|servers|devices|systems)|the (entire |whole )?(fleet|grid|constellation|network))|" +
            "are all (the )?(nodes|machines|servers|devices|systems) (online|up|good|okay|healthy|running)|" +
            "full (fleet|constellation|grid|network) (scan|sweep|check|status|report)|" +
            "grid sweep|fleet sweep|constellation sweep" +
            ")\\b"
    )

    private val FLEET_PROBE_REGEX = Regex(
        "\\b(how is|how's|hows|how are|check on|check in on|check|status|ping|ssh into|ssh to|ssh|" +
            "diagnostics|diagnose|triage|health|telemetry|uptime|load|cpu|memory|ram|disk|disks|storage|lsblk|doing|running|online|up|" +
            "services?|daemons?|temps?|thermals?|gpu|vram|sensors?|battery|processes|docker|podman|containers?|ports?|logs?|dmesg|journalctl|derp|" +
            "reboot|rebot|rebooot|restart|restrat|restar|shutdown|shut down|poweroff|power off|turn off|update|upadte|udpate|updates|upgrade|install|instal|exec|execute|run|command|pqc|audit)\\b"
    )

    private val STRICT_FLEET_PROBE_REGEX = Regex(
        "\\b(how is|how's|hows|check on|check in on|status of|ping|ssh into|ssh to|" +
            "diagnostics|health|telemetry|uptime|load|cpu|memory|ram|disk|storage|lsblk|online|" +
            "reboot|rebot|rebooot|restart|restrat|restar|shutdown|shut down|poweroff|power off|update|upadte|udpate|updates|upgrade|install|instal|exec|execute)\\b"
    )

    /** Returns true if the query is a request for an all-hands constellation / fleet situation report. */
    fun isSitRepQuery(query: String): Boolean = SITREP_REGEX.containsMatchIn(query.trim())

    /**
     * Detects if the user query is asking about fleet health, node status, or a resident persona's machine.
     */
    fun isFleetQuery(query: String, activeCharacterId: String? = null): Boolean {
        if (isSitRepQuery(query)) return true
        val lower = query.lowercase()
        val targets = resolveTargets(query, activeCharacterId)
        if (targets.isEmpty()) return false
        // In non-Mimi chats (Yui, Aoi), require a stricter probe phrase or explicit hostname/IP so
        // casual conversation ("what are you doing", "are you up") never triggers the Overseer redirect.
        if (activeCharacterId != null && activeCharacterId != BuiltIns.CHARACTER_MIMI) {
            val namedByHostOrIp = targets.any { lower.contains(it.hostname) || lower.contains(it.ip) }
            return namedByHostOrIp || STRICT_FLEET_PROBE_REGEX.containsMatchIn(lower)
        }
        return FLEET_PROBE_REGEX.containsMatchIn(lower)
    }

    /** Compact roster for the LLM so Mimi never invents hostnames, IPs or residents. */
    fun rosterForPrompt(): String = buildString {
        append("CONSTELLATION FLEET ROSTER (authoritative; never invent other hosts, IPs or residents):\n")
        ALL_NODES.forEach { append("- ").append(it.hostname).append(" (").append(it.ip).append("): ").append(it.personaLabel).append('\n') }
    }
}
