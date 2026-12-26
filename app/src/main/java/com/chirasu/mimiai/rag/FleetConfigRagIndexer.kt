package com.chirasu.mimiai.rag

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.network.FleetControlPlane
import com.chirasu.mimiai.network.FleetKeyManager
import com.chirasu.mimiai.network.FleetPinger
import com.chirasu.mimiai.network.UniversalNodeController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Pillar 7: Automated Fleet Configuration RAG Indexer.
 *
 * Sweeps reachable Constellation Linux nodes + GPU workstations (`demo-gpu-win`, `demo-gpu-02`),
 * collects OS, listening ports, active systemd/runit services, Docker/Podman containers, and GPU
 * layout, scrubs secrets/tokens, and encrypts each host's live profile into the offline ML-KEM-1024
 * [KnowledgeVaultEngine] so Mimi, Tessa, and every CHIRASU operative have ground-truth fleet recall even offline.
 */
object FleetConfigRagIndexer {

    private val SECRET_PATTERNS = listOf(
        Regex("(?i)(password|passwd|api[_-]?key|secret|token|authkey|bearer)\\s*[:=]\\s*['\"]?[^\\s'\"]+['\"]?"),
        Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"),
        Regex("tskey-[a-zA-Z0-9-]+"),
    )

    /** Pure-Kotlin secret scrubber ensuring credentials never enter Knowledge Vault snapshots. */
    fun sanitizeConfigText(raw: String): String {
        var working = raw
        SECRET_PATTERNS.forEach { pat ->
            working = working.replace(pat) { m ->
                val prefix = m.value.substringBefore(':').substringBefore('=').take(24)
                if (m.value.startsWith("-----BEGIN")) "[REDACTED_PRIVATE_KEY]"
                else if (m.value.startsWith("tskey-")) "tskey-[REDACTED]"
                else "$prefix=[REDACTED]"
            }
        }
        return working.trim()
    }

    suspend fun syncFleetConfigsToVault(context: Context): String = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim()
            .ifBlank { FleetKeyManager.readExistingPrivateKey(context) }
            .takeIf { it.isNotBlank() }

        val pingMap = FleetPinger.pingConstellation(FleetRegistry.ALL_NODES, timeoutMs = 1500, sshPort = port)
        val onlineLinux = pingMap.values.filter { it.isReachable }.map { it.node }
        val sem = Semaphore(5)

        val script = """
            echo "===OS==="; grep -E '^(PRETTY_NAME|ID)=' /etc/os-release 2>/dev/null || uname -sr
            echo "===PORTS==="; ss -tlnp 2>/dev/null | head -n 20
            echo "===SERVICES==="; (systemctl list-units --type=service --state=running --no-legend --no-pager 2>/dev/null | awk '{print ${'$'}1}' | head -n 25) || (ls -1 /var/service 2>/dev/null | head -n 25)
            echo "===CONTAINERS==="; (docker ps --format '{{.Names}} ({{.Image}}) -> {{.Status}}' 2>/dev/null || podman ps --format '{{.Names}} ({{.Image}}) -> {{.Status}}' 2>/dev/null || true) | head -n 15
            echo "===HARDWARE==="; (lscpu 2>/dev/null | grep -E 'Model name|CPU\(s\):' | head -n 3); free -h 2>/dev/null | head -n 2; df -h / 2>/dev/null | tail -n 1
        """.trimIndent()

        val existingDocs = AppGraph.db.knowledgeDao().getAllDocs()
        var indexedCount = 0

        coroutineScope {
            onlineLinux.map { node ->
                async {
                    sem.withPermit {
                        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, fallbackPass)
                        val res = FleetControlPlane.executeCommand(context, node, script, user, pass, key, port)
                        if (res.isOnline && res.stdout.isNotBlank()) {
                            val docText = buildString {
                                appendLine("# CHIRASU Host Configuration Profile: ${node.hostname} (${node.ip})")
                                appendLine("Residents: ${node.personaLabel} • Role: ${node.description} • Tags: ${node.tags.joinToString()}")
                                appendLine()
                                appendLine(sanitizeConfigText(res.stdout))
                            }
                            upsertVaultSnapshot("fleet-config:${node.hostname}", "Fleet Config: ${node.hostname} (${node.ip})", docText, "fleet-config,chirasu,${node.hostname}", existingDocs)
                            indexedCount++
                        }
                    }
                }
            }.awaitAll()
        }

        // Also index GPU Workstations (`demo-gpu-02` and `demo-gpu-win`) via 3-tier fallback controller
        for (wsHost in listOf("demo-gpu-02", "demo-gpu-win")) {
            val ws = UniversalNodeController.inspectWorkstationWithFallback(context, wsHost)
            if (ws.online) {
                val wsText = buildString {
                    appendLine("# CHIRASU GPU Workstation Profile: ${ws.hostname} (${ws.ip})")
                    appendLine("Transport Tier: ${ws.tier.badge} • OS: ${ws.osDetected}")
                    appendLine("GPU Hardware: ${ws.gpuSummary}")
                    appendLine("Active Model: ${ws.activeModel.ifBlank { "configured route model" }} • Context: ${ws.contextTokens ?: 8192}")
                    if (ws.uptimeAndMem.isNotBlank()) appendLine("Vitals: ${ws.uptimeAndMem}")
                    appendLine("Detail: ${ws.detail}")
                }
                upsertVaultSnapshot("fleet-config:${ws.hostname}", "Fleet Config: ${ws.hostname} (${ws.ip})", sanitizeConfigText(wsText), "fleet-config,gpu,workstation,${ws.hostname}", existingDocs)
                indexedCount++
            }
        }

        FleetControlPlane.recordAudit("knowledge_vault", "fleet_config_rag_sync", "index fleet configs", 0, "$indexedCount host profiles encrypted into Vault")
        "✅ **Indexed & PQC-encrypted $indexedCount live CHIRASU host configuration profile(s)** into your offline Knowledge Vault (`ML-KEM-1024 + AES-256-GCM`). Mimi and Tessa will automatically recall them even off-grid."
    }

    private suspend fun upsertVaultSnapshot(
        sourceUri: String,
        title: String,
        text: String,
        tags: String,
        existingDocs: List<com.chirasu.mimiai.data.KnowledgeDocEntity>,
    ) {
        existingDocs.filter { it.sourceUri == sourceUri }.forEach { old ->
            runCatching { AppGraph.knowledgeVault.deleteDocument(old.id) }
        }
        AppGraph.knowledgeVault.ingestText(
            title = title,
            text = text,
            mimeType = "text/markdown",
            sourceUri = sourceUri,
            tags = tags,
        )
    }
}
