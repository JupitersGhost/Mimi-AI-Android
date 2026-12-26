package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

data class PingResult(
    val node: FleetNode,
    val isReachable: Boolean,
    val latencyMs: Long,
    val isIcmp: Boolean = false,
    val detail: String = ""
)

/**
 * High-speed pinger for the 27+ nodes in the Headscale / Tailnet constellation.
 *
 * Prioritizes fast TCP socket probes (which always work under Android 14/15 SELinux app sandboxing
 * and simultaneously wake sleeping Tailscale DERP paths) across the node's SSH port and known
 * service ports, with native ICMP ping as a secondary fallback.
 */
object FleetPinger {

    private val _latestPings = MutableStateFlow<Map<String, PingResult>>(emptyMap())
    /** Live shared cache of the most recent Constellation ping results for Topology Map & UI. */
    val latestPings: StateFlow<Map<String, PingResult>> = _latestPings.asStateFlow()

    private fun candidatePortsFor(node: FleetNode, sshPort: Int): List<Int> = buildList {
        if (sshPort in 1..65535) add(sshPort)
        if (22 !in this) add(22)
        when (node.ip) {
            "100.64.99.17" -> add(8081)               // ROG Ally llama.cpp
            "100.64.99.15" -> add(11434)              // Raspberry Pi 5 Ollama
            "100.64.99.7" -> { add(8211); add(11434) } // demo-lab llama.cpp + Ollama
            "100.64.99.27" -> add(8888)               // demo-search SearXNG
            "100.64.99.1", "100.64.99.3" -> add(443)   // Headscale / nexus ingress
        }
    }.distinct()

    private fun tryTcpPort(ip: String, port: Int, timeoutMs: Int): Long? {
        val t0 = System.currentTimeMillis()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
            }
            (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun pingNode(
        node: FleetNode,
        timeoutMs: Int = 2200,
        sshPort: Int = 22,
    ): PingResult = withContext(Dispatchers.IO) {
        val ports = candidatePortsFor(node, sshPort)
        val firstTryMs = (timeoutMs * 3 / 5).coerceIn(900, 1800)

        // 1. Primary fast TCP probe across SSH + known service ports
        for (port in ports) {
            val perPortTimeout = if (port == ports.first()) firstTryMs else 900
            val ms = tryTcpPort(node.ip, port, perPortTimeout)
            if (ms != null) {
                TailnetGuard.recordReachable("${node.ip}:$port")
                return@withContext PingResult(
                    node = node,
                    isReachable = true,
                    latencyMs = ms,
                    isIcmp = false,
                    detail = "TCP/$port: ${ms}ms",
                )
            }
        }

        // 2. Second quick TCP retry on primary SSH port in case first SYN woke a cold DERP relay
        val retryMs = tryTcpPort(node.ip, ports.first(), (timeoutMs / 2).coerceIn(800, 1400))
        if (retryMs != null) {
            TailnetGuard.recordReachable("${node.ip}:${ports.first()}")
            return@withContext PingResult(
                node = node,
                isReachable = true,
                latencyMs = retryMs,
                isIcmp = false,
                detail = "TCP/${ports.first()}: ${retryMs}ms",
            )
        }

        // 3. Fallback: Native ICMP ping (for hosts that block all probed TCP ports)
        val started = System.currentTimeMillis()
        val icmpResult = runCatching {
            val pb = ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "1", node.ip)
            val proc = pb.start()
            val finished = proc.waitFor(1200L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                null
            } else if (proc.exitValue() == 0) {
                val text = proc.inputStream.bufferedReader().readText()
                val match = Regex("time=([0-9.]+)").find(text)
                val ms = match?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.toLong()
                    ?: (System.currentTimeMillis() - started)
                TailnetGuard.recordReachable(node.ip)
                PingResult(
                    node = node,
                    isReachable = true,
                    latencyMs = ms,
                    isIcmp = true,
                    detail = "ICMP: ${ms}ms",
                )
            } else null
        }.getOrNull()

        (icmpResult ?: PingResult(
            node = node,
            isReachable = false,
            latencyMs = 0L,
            detail = "Unreachable",
        )).also { res ->
            _latestPings.update { it + (node.hostname to res) }
        }
    }

    /**
     * Sweeps the entire 27-node constellation concurrently with bounded concurrency.
     */
    suspend fun pingConstellation(
        nodes: List<FleetNode> = FleetRegistry.ALL_NODES,
        timeoutMs: Int = 2200,
        sshPort: Int = 22,
    ): Map<String, PingResult> = coroutineScope {
        val sem = Semaphore(12)
        nodes.map { node ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    node.hostname to pingNode(node, timeoutMs, sshPort)
                }
            }
        }.awaitAll().toMap().also { batch ->
            _latestPings.update { it + batch }
        }
    }
}
