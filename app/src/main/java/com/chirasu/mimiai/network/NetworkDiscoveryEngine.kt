package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.NetworkNodeKind
import com.chirasu.mimiai.data.NetworkPeer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Expands Mimi-AI's visibility beyond Tailscale Linux nodes to cover the ENTIRE network:
 * 1. **Non-Tailscale LAN Discovery** (routers, switches, Wi-Fi APs, NAS, IoT/ESP32s) via
 *    `ip route show default` + `ip neigh show` on a reachable Tailnet Linux jump node.
 * 2. **Windows Workstation Probe** (`demo-gpu-win` / GTX 1080 Ti) via Windows OpenSSH / PowerShell.
 */
object NetworkDiscoveryEngine {

    private val JUMP_HOSTS = listOf("demo-nexus", "demo-headscale", "demo-lab", "demo-pi5", "demo-bastion")

    data class LanScanResult(
        val ok: Boolean,
        val jumpHost: String,
        val devices: List<NetworkPeer> = emptyList(),
        val error: String? = null,
    )

    data class WindowsProbeResult(
        val ok: Boolean,
        val hostname: String,
        val ip: String,
        val summary: String,
        val rawOutput: String = "",
        val error: String? = null,
    )

    /** Discovers default LAN gateway + active ARP/NDP neighbors via the first reachable Linux jump host. */
    suspend fun scanLanViaJumpHost(context: Context, preferredHost: String? = null): LanScanResult = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

        val candidates = buildList {
            preferredHost?.let { FleetRegistry.byHostname(it)?.let(::add) }
            JUMP_HOSTS.mapNotNull { FleetRegistry.byHostname(it) }.forEach { if (it !in this) add(it) }
        }
        val cmd = "echo '===GW==='; ip route show default 2>/dev/null || route -n 2>/dev/null; echo '===NEIGH==='; ip neigh show 2>/dev/null || arp -an 2>/dev/null"
        var lastErr = "No reachable Linux jump host for LAN discovery."

        for (node in candidates) {
            val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
            val pass = FleetControlPlane.resolveSudoPassword(node.hostname, fallbackPass)
            val res = FleetControlPlane.executeCommand(
                context = context,
                node = node,
                command = cmd,
                username = user,
                password = pass,
                privateKey = key,
                port = port,
            )
            if (res.isOnline && res.stdout.contains("===NEIGH===")) {
                val devices = parseLanNeighbors(res.stdout, jumpHost = node.hostname)
                FleetRegistry.updateDiscoveredLanDevices(devices)
                runCatching { FleetPowerAndHardwareBus.ingestDiscoveredLanMacs(devices, node.hostname) }
                return@withContext LanScanResult(ok = true, jumpHost = node.hostname, devices = devices)
            }
            lastErr = "${node.hostname}: ${res.error ?: res.stderr.ifBlank { "scan failed" }}"
        }
        LanScanResult(ok = false, jumpHost = "", error = lastErr)
    }

    /**
     * Pure-Kotlin parser for `ip route show default` + `ip neigh show` output.
     * Classifies the default gateway as [NetworkNodeKind.ROUTER_GATEWAY] and reachable/stale
     * ARP peers as [NetworkNodeKind.LAN_DEVICE].
     */
    fun parseLanNeighbors(stdout: String, jumpHost: String = "lan"): List<NetworkPeer> {
        var section = ""
        var gatewayIp = ""
        val gwRegex = Regex("default\\s+via\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)")
        val neighRegex = Regex("^(\\d+\\.\\d+\\.\\d+\\.\\d+)\\s+dev\\s+(\\S+)\\s+lladdr\\s+([0-9a-fA-F:]{17})\\s+(\\S+)")
        val seen = linkedMapOf<String, NetworkPeer>()

        stdout.lineSequence().forEach { raw ->
            val line = raw.trim()
            when (line) {
                "===GW===" -> { section = "GW"; return@forEach }
                "===NEIGH===" -> { section = "NEIGH"; return@forEach }
            }
            if (line.isBlank()) return@forEach
            if (section == "GW") {
                gwRegex.find(line)?.let { m ->
                    if (gatewayIp.isBlank()) gatewayIp = m.groupValues[1]
                }
            } else if (section == "NEIGH") {
                val m = neighRegex.find(line) ?: return@forEach
                val ip = m.groupValues[1]
                val iface = m.groupValues[2]
                val mac = m.groupValues[3].lowercase()
                val state = m.groupValues[4].uppercase()
                if (state == "FAILED" || state == "INCOMPLETE") return@forEach
                if (ip.startsWith("100.") || ip.startsWith("127.")) return@forEach
                val isGw = ip == gatewayIp
                seen[ip] = NetworkPeer(
                    id = "lan:$ip",
                    hostname = if (isGw) "LAN Gateway ($ip)" else "LAN $ip",
                    ip = ip,
                    os = if (isGw) "Router / Gateway" else "LAN Host",
                    kind = if (isGw) NetworkNodeKind.ROUTER_GATEWAY else NetworkNodeKind.LAN_DEVICE,
                    online = state == "REACHABLE" || state == "DELAY" || state == "PROBE" || state == "STALE",
                    macAddress = mac,
                    detail = "$iface • $mac • $state (via $jumpHost)",
                )
            }
        }
        if (gatewayIp.isNotBlank() && gatewayIp !in seen) {
            seen[gatewayIp] = NetworkPeer(
                id = "lan:$gatewayIp",
                hostname = "LAN Gateway ($gatewayIp)",
                ip = gatewayIp,
                os = "Router / Gateway",
                kind = NetworkNodeKind.ROUTER_GATEWAY,
                online = true,
                detail = "Default route via $jumpHost",
            )
        }
        return seen.values.sortedWith(compareBy({ it.kind != NetworkNodeKind.ROUTER_GATEWAY }, { it.ip }))
    }

    /**
     * Probes a Windows workstation (such as `demo-gpu-win` / GTX 1080 Ti) over Tailnet OpenSSH
     * or falls back to HTTP inference port 8081 liveness if OpenSSH is not enabled on Windows.
     */
    suspend fun probeWindowsHost(
        context: Context,
        hostname: String = "demo-gpu-win",
        ip: String = "100.64.99.24",
        username: String = "",
        port: Int = 22,
    ): WindowsProbeResult = withContext(Dispatchers.IO) {
        if (!TailnetGuard.isTailnetHost(ip)) {
            return@withContext WindowsProbeResult(false, hostname, ip, "Outside Tailnet", error = "Refused non-Tailnet IP")
        }
        val sshOpen = FleetSsh.tcpReachable(ip, port, timeoutMs = 2500)
        val aiPortOpen = FleetSsh.tcpReachable(ip, 8081, timeoutMs = 2000)
        if (!sshOpen) {
            val summary = if (aiPortOpen) {
                "$hostname ($ip) is ONLINE (LLM API :8081 reachable; Windows OpenSSH :$port closed)"
            } else {
                "$hostname ($ip) is unreachable on SSH :$port and LLM :8081"
            }
            return@withContext WindowsProbeResult(aiPortOpen, hostname, ip, summary)
        }
        val prefs = AppGraph.preferences
        val acct = username.ifBlank { prefs.fleetNodeAccounts.first()[hostname] ?: "operator" }
        val pass = FleetControlPlane.resolveSudoPassword(hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }
        val syntheticNode = FleetNode(hostname, ip, "Windows", listOf("Workstation"), acct)
        val psCmd = "powershell -NoProfile -Command \"\$os=Get-CimInstance Win32_OperatingSystem; \$up=(Get-Date)-\$os.LastBootUpTime; Write-Output ('UP='+\$up.Days+'d'+\$up.Hours+'h MEM_FREE_MB='+[int](\$os.FreePhysicalMemory/1024)+'/'+[int](\$os.TotalVisibleMemorySize/1024)); nvidia-smi --query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu --format=csv,noheader,nounits 2>\$null\""
        val res = FleetControlPlane.executeCommand(
            context = context,
            node = syntheticNode,
            command = psCmd,
            username = acct,
            password = pass,
            privateKey = key,
            port = port,
        )
        if (res.isOnline && res.exitCode == 0 && res.stdout.isNotBlank()) {
            WindowsProbeResult(true, hostname, ip, res.stdout.lines().joinToString(" • "), rawOutput = res.stdout)
        } else {
            val fallback = if (aiPortOpen) "Windows SSH auth needed; LLM :8081 is ONLINE" else (res.error ?: "Windows probe failed")
            WindowsProbeResult(aiPortOpen, hostname, ip, fallback, rawOutput = res.stderr, error = res.error)
        }
    }
}
