package com.chirasu.mimiai.agent

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.network.FleetControlPlane
import com.chirasu.mimiai.network.FleetKeyManager
import com.chirasu.mimiai.network.FleetOverseer2
import com.chirasu.mimiai.network.FleetPinger
import com.chirasu.mimiai.network.HeadscaleController
import com.chirasu.mimiai.network.NetworkDiscoveryEngine
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.util.DevicePlatform
import com.chirasu.mimiai.util.TailnetSyncManager
import kotlinx.coroutines.flow.first
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AgentToolResult(
    val toolName: String,
    val handledDirectly: Boolean,
    val markdownSummary: String,
    val promptContext: String = "",
)

/** Structured read-only tool invocation emitted by the LLM inside `[[TOOL:name(arg)]]`. */
data class ParsedToolCall(
    val name: String,
    val argument: String,
)

/**
 * Unified Agent Tool-Calling Engine bridging:
 * - Direct Overseer slash commands (`/rag`, `/pqc`, `/headscale`, `/lan`, `/incidents`, `/audit-log`, `/playbooks`, `/playbook`, `/sync-mirror`, `/battery`, `/llm`)
 * - Bounded Read-Only Agentic Tool Loop (`[[TOOL:name(arg)]]`, max 4 steps) so Mimi can dynamically
 *   investigate multi-node Tailnet/LAN issues and report grounded conclusions.
 */
object AgentToolEngine {

    private val TOOL_CALL_REGEX = Regex("\\[\\[TOOL:([a-zA-Z0-9_]+)(?:\\(([^)]*)\\))?\\]\\]")

    /** Pure-Kotlin parser for structured `[[TOOL:name(arg)]]` directives emitted by an LLM. */
    fun parseToolCalls(text: String): List<ParsedToolCall> =
        TOOL_CALL_REGEX.findAll(text).map { m ->
            ParsedToolCall(
                name = m.groupValues[1].trim().lowercase(Locale.US),
                argument = m.groupValues.getOrNull(2).orEmpty().trim().trim('"', '\''),
            )
        }.toList()

    /** Removes raw `[[TOOL:...]]` directives before displaying text to the user. */
    fun stripToolCalls(text: String): String =
        text.replace(TOOL_CALL_REGEX, "").trim()

    /** Concise prompt instruction enabling Mimi & Tessa's bounded Overseer + Closed-Loop SRE tool loop. */
    const val OVERSEER_TOOL_PROTOCOL_PROMPT: String = """
[OVERSEER & CHIRASU DIAGNOSTIC TOOLS]
If you need live network/fleet evidence before answering a technical or troubleshooting question, you may emit ONE tool call on its own line using this exact syntax (up to 4 steps):
- [[TOOL:ping_fleet()]] — TCP ping all Constellation nodes
- [[TOOL:inspect_node(hostname)]] — Fetch live GPU/CPU/service vitals on a Linux node
- [[TOOL:inspect_workstation(hostname)]] — 3-tier fallback probe for GPU rigs (demo-gpu-win / demo-gpu-02)
- [[TOOL:inspect_containers(hostname)]] — Docker / Podman / nerdctl / systemd stack status
- [[TOOL:tail_logs(hostname:service)]] — Tail last 35 log lines of a service (e.g. demo-lab:ollama)
- [[TOOL:headscale_status()]] — List Headscale routes & exit nodes
- [[TOOL:lan_scan()]] — Discover router gateway & non-Tailscale LAN devices
- [[TOOL:esp32_status(operative)]] — Query ESP32 / hardware entropy & sensor bus (cipher-tan / hibiki)
- [[TOOL:rpc_cluster()]] — Probe distributed ggml-rpc VRAM tensor workers
- [[TOOL:recent_incidents()]] — Check open/recent Watchdog incidents
- [[TOOL:search_vault(query)]] — Search encrypted offline Knowledge Vault (includes indexed fleet configs)
Only invoke a tool when live data is actually missing from the prompt. After receiving tool output, give a concise final answer (and optionally one [[PROPOSE_PLAN:host|title|cmd|verify]] if remediation is warranted).
""" + AutonomousSreEngine.SRE_PLANNER_PROMPT

    /**
     * Executes a single read-only agent tool call safely and returns a bounded text observation
     * to feed back into the LLM conversation. Never performs destructive mutations.
     */
    suspend fun executeReadOnlyTool(context: Context, call: ParsedToolCall): String {
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

        return when (call.name) {
            "ping_fleet" -> {
                val nodes = FleetRegistry.ALL_NODES
                val res = FleetPinger.pingConstellation(nodes, timeoutMs = 2000, sshPort = port)
                val up = res.values.filter { it.isReachable }.sortedBy { it.node.hostname }
                val down = res.values.filterNot { it.isReachable }.sortedBy { it.node.hostname }
                buildString {
                    appendLine("Constellation Ping: ${up.size}/${nodes.size} ONLINE")
                    appendLine("Online: ${up.joinToString(", ") { "${it.node.hostname}(${it.latencyMs}ms)" }}")
                    if (down.isNotEmpty()) appendLine("Offline: ${down.joinToString(", ") { it.node.hostname }}")
                }.take(2400)
            }

            "inspect_node" -> {
                val target = FleetRegistry.byHostname(call.argument)
                    ?: FleetRegistry.resolveTarget(call.argument)
                    ?: return "Unknown node '${call.argument}'."
                val user = accounts[target.hostname]?.takeIf { it.isNotBlank() } ?: target.defaultUser
                val pass = FleetControlPlane.resolveSudoPassword(target.hostname, fallbackPass)
                val v = FleetOverseer2.fetchNodeVitalsAndServices(context, target, user, pass, key, port)
                if (!v.isOnline || !v.error.isNullOrBlank()) {
                    return "${target.hostname} (${target.ip}): offline or error: ${v.error ?: "unreachable"}"
                }
                buildString {
                    appendLine("Vitals for ${target.hostname} (${target.ip}):")
                    v.cpuTempC?.let { appendLine("CPU Temp: ${it}°C") }
                    if (v.gpus.isNotEmpty()) appendLine("GPUs: ${v.gpus.joinToString("; ") { it.summary }}")
                    if (v.services.isNotEmpty()) appendLine("Services: ${v.services.joinToString(", ") { "${it.name}=${it.state}" }}")
                }.take(2000)
            }

            "tail_logs" -> {
                val parts = call.argument.split(":", limit = 2)
                if (parts.size < 2) return "Expected hostname:service (e.g. demo-lab:ollama)."
                val target = FleetRegistry.byHostname(parts[0].trim()) ?: return "Unknown node '${parts[0]}'."
                val svc = parts[1].trim()
                val user = accounts[target.hostname]?.takeIf { it.isNotBlank() } ?: target.defaultUser
                val pass = FleetControlPlane.resolveSudoPassword(target.hostname, fallbackPass)
                val res = FleetOverseer2.tailServiceLogs(context, target, svc, 35, user, pass, key, port)
                "Logs for $svc@${target.hostname} (exit=${res.exitCode}):\n${res.stdout.ifBlank { res.stderr.ifBlank { res.error.orEmpty() } }}".take(2500)
            }

            "headscale_status" -> {
                val r = HeadscaleController.listRoutes(context)
                if (!r.ok) return "Headscale error: ${r.message}"
                val routes = r.data.orEmpty()
                buildString {
                    appendLine("Headscale Routes (${routes.size} via ${r.source}):")
                    routes.take(20).forEach { rt ->
                        appendLine("#${rt.id} ${rt.nodeName}: ${rt.prefix} [${if (rt.enabled) "ENABLED" else "disabled"}]")
                    }
                }.take(2000)
            }

            "lan_scan" -> {
                val scan = NetworkDiscoveryEngine.scanLanViaJumpHost(context)
                if (!scan.ok) return "LAN scan error: ${scan.error}"
                buildString {
                    appendLine("LAN Discovery via ${scan.jumpHost} (${scan.devices.size} hosts):")
                    scan.devices.take(25).forEach { d ->
                        appendLine("- ${d.hostname} (${d.ip}) [${d.kind.badge}] ${d.detail}")
                    }
                }.take(2000)
            }

            "recent_incidents" -> {
                val open = runCatching { AppGraph.db.fleetDao().getOpenIncidents() }.getOrDefault(emptyList())
                if (open.isEmpty()) "No open Constellation incidents."
                else open.joinToString("\n") { "[${it.severity}] ${it.hostname}: ${it.kind} — ${it.detail}" }.take(1800)
            }

            "search_vault" -> {
                val hits = runCatching { AppGraph.knowledgeVault.query(call.argument, topK = 3) }.getOrDefault(emptyList())
                if (hits.isEmpty()) "No Knowledge Vault hits for '${call.argument}'."
                else AppGraph.knowledgeVault.formatContextBlock(hits).take(2200)
            }

            "inspect_workstation" -> {
                val ws = com.chirasu.mimiai.network.UniversalNodeController.inspectWorkstationWithFallback(
                    context,
                    call.argument.ifBlank { "demo-gpu-02" },
                )
                "Workstation ${ws.hostname} (${ws.ip}): online=${ws.online}, tier=${ws.tier.badge}, OS=${ws.osDetected}, GPU=${ws.gpuSummary}, model=${ws.activeModel}, ctx=${ws.contextTokens ?: "auto"}, ${ws.uptimeAndMem} (${ws.detail})".take(2000)
            }

            "inspect_containers" -> {
                val node = com.chirasu.mimiai.network.UniversalNodeController.resolveAnyNode(call.argument.ifBlank { "demo-ci-01" }, accounts)
                val sum = com.chirasu.mimiai.network.UniversalNodeController.inspectContainersWithFallback(context, node)
                buildString {
                    appendLine("${node.hostname} Stack (${sum.note}):")
                    sum.items.take(18).forEach { c -> appendLine("- ${c.name} [${c.image}]: ${c.status}") }
                }.take(2200)
            }

            "esp32_status" -> {
                val esp = com.chirasu.mimiai.network.FleetPowerAndHardwareBus.queryEsp32Bus(context, call.argument.ifBlank { "cipher-tan" })
                esp.rawSummary.take(1600)
            }

            "rpc_cluster" -> {
                val pool = com.chirasu.mimiai.network.AiClusterOrchestrator.probeRpcCluster(context)
                pool.joinToString("\n") { "- ${it.hostname} (${it.ip}:${it.rpcPort}): ${if (it.online) "ONLINE" else "idle"} [${it.label}]" }
            }

            else -> "Unknown read-only tool '${call.name}'."
        }
    }

    /**
     * Checks if [userText] invokes a direct Mimi tool command.
     * Returns an [AgentToolResult] when handled directly, or `null` to continue normal LLM generation.
     */
    suspend fun tryHandleDirectCommand(context: Context, userText: String): AgentToolResult? {
        val t = userText.trim()
        val lower = t.lowercase(Locale.US)

        return when {
            lower == "/tools" || lower == "/help" -> AgentToolResult(
                toolName = "tools_help",
                handledDirectly = true,
                markdownSummary = buildString {
                    appendLine("### Mimi-AI × CHIRASU Sovereign Overseer Commands")
                    appendLine("- `/unlock-fleet` / `/pillar0` — Unlock Full-Root Overseer across Linux hosts + workstation flags")
                    appendLine("- `/sre` / `/self-heal [on|off]` — View Closed-Loop SRE remediation plans & toggle Tier-0 Auto-Heal")
                    appendLine("- `/warroom [topic]` — Convene Multi-Operative CHIRASU War Room across 4 live nodes")
                    appendLine("- `/wake <host> [mac]` / `/sleep <host>` — Wake-on-LAN via Tailnet jump SBC or suspend GPU rig")
                    appendLine("- `/esp32 [operative]` — Query ESP32 / MCU sensor & TRNG entropy bus (`cipher-tan`, `hibiki`)")
                    appendLine("- `/workstations` — 3-tier fallback probe of `demo-gpu-02` (Qwen3.6 32B) & `demo-gpu-win` (1080 Ti)")
                    appendLine("- `/cluster` — Probe distributed `ggml-rpc` VRAM tensor cluster & bundled `libggml-rpc.so`")
                    appendLine("- `/quarantine <host>` / `/unquarantine <host>` — Zero-Trust Red-Alert host isolation")
                    appendLine("- `/bootstrap` — Mint Headscale 1h pre-auth key + Zero-Touch PQC SSH onboarding one-liner")
                    appendLine("- `/dns <fqdn> <ip>` — Upsert Split-DNS (`pihole-FTL` / Headscale `extra_records`)")
                    appendLine("- `/index-fleet` — Encrypt & index live fleet host configs into offline PQC Knowledge Vault")
                    appendLine("- `/llm` — Show all configured LLM inference access points (URLs, ports, models, live status)")
                    appendLine("- `/headscale [routes|nodes|acl]` — Inspect Headscale control plane routes, mesh nodes, or ACL")
                    appendLine("- `/lan` — Discover local router/gateway and non-Tailscale LAN devices (+ harvest WoL MACs)")
                    appendLine("- `/incidents` / `/audit-log` — Open Watchdog incidents & privileged Fleet audit trail")
                    appendLine("- `/playbooks` / `/playbook <id>` — List or run a saved multi-node Fleet Playbook")
                    appendLine("- `/sync-mirror` / `/battery` / `/rag <query>` / `/pqc` — Sync, thermals, Vault RAG & PQC audit")
                },
            )

            lower == "/pillar0" -> AgentToolResult(
                toolName = "pillar0_guide",
                handledDirectly = true,
                markdownSummary = AutonomousSreEngine.buildPillar0OptimizationGuide(),
            )

            lower == "/unlock-fleet" -> AgentToolResult(
                toolName = "unlock_fleet",
                handledDirectly = true,
                markdownSummary = AutonomousSreEngine.provisionFullRootAcrossFleet(context) +
                    "\n\n" + AutonomousSreEngine.buildPillar0OptimizationGuide(),
            )

            lower == "/sre" || lower.startsWith("/self-heal") -> {
                if (lower.startsWith("/self-heal ")) {
                    val on = lower.endsWith("on") || lower.endsWith("true") || lower.endsWith("enable")
                    AppGraph.preferences.setSreAutoHealTier0(on)
                }
                val autoOn = AppGraph.preferences.sreAutoHealTier0.first()
                val plans = runCatching { AppGraph.db.fleetDao().getRecentPlans(12) }.getOrDefault(emptyList())
                val md = buildString {
                    appendLine("### Closed-Loop Autonomous SRE Status")
                    appendLine("- **Tier-0 Autonomous Self-Healing:** ${if (autoOn) "✅ ENABLED (auto-restarts crashed AI/search daemons & verifies)" else "⏸ Approval-Only (toggle with `/self-heal on`)"}")
                    if (plans.isEmpty()) {
                        appendLine("- _No SRE remediation plans recorded yet._")
                    } else {
                        appendLine()
                        plans.forEach { p ->
                            appendLine("- **[${p.status}] ${p.hostname}** — ${p.title} (`${p.riskTier}`): `${p.command.take(70)}`")
                        }
                    }
                }
                AgentToolResult("sre_status", true, md)
            }

            lower == "/warroom" || lower.startsWith("/warroom ") -> {
                val topic = t.removePrefix("/warroom").removePrefix("/WARROOM").trim()
                val wr = com.chirasu.mimiai.network.ChirasuWarRoom.conveneWarRoom(context, topic)
                AgentToolResult("chirasu_warroom", true, wr.toMarkdown())
            }

            lower.startsWith("/wake ") -> {
                val parts = t.drop(6).trim().split(Regex("\\s+"), limit = 2)
                val host = parts.firstOrNull().orEmpty()
                val mac = parts.getOrNull(1)
                if (! mac.isNullOrBlank()) {
                    val norm = com.chirasu.mimiai.network.FleetPowerAndHardwareBus.normalizeMac(mac)
                    if (norm != null) {
                        val dao = AppGraph.db.fleetDao()
                        val prev = dao.getHardware(host.lowercase(Locale.US))
                        dao.upsertHardware((prev ?: com.chirasu.mimiai.data.FleetHardwareEntity(hostname = host.lowercase(Locale.US))).copy(macAddress = norm, wolEnabled = true))
                    }
                }
                val res = com.chirasu.mimiai.network.FleetPowerAndHardwareBus.wakeNode(context, host, mac)
                AgentToolResult("wol_wake", true, res.message)
            }

            lower.startsWith("/sleep ") -> {
                val host = t.drop(7).trim()
                val msg = com.chirasu.mimiai.network.FleetPowerAndHardwareBus.suspendHost(context, host)
                AgentToolResult("suspend_host", true, msg)
            }

            lower == "/esp32" || lower.startsWith("/esp32 ") -> {
                val op = t.removePrefix("/esp32").trim().ifBlank { "cipher-tan" }
                val esp = com.chirasu.mimiai.network.FleetPowerAndHardwareBus.queryEsp32Bus(context, op)
                AgentToolResult("esp32_bus", true, "### CHIRASU Hardware & Entropy Bus\n- ${esp.rawSummary}")
            }

            lower == "/workstations" || lower == "/demo-gpu-win" -> {
                val dual = com.chirasu.mimiai.network.UniversalNodeController.inspectWorkstationWithFallback(context, "demo-gpu-02")
                val cubey = com.chirasu.mimiai.network.UniversalNodeController.inspectWorkstationWithFallback(context, "demo-gpu-win")
                val md = buildString {
                    appendLine("### GPU Compute Workstations (3-Tier Fallback Probe)")
                    listOf(dual, cubey).forEach { w ->
                        appendLine("- ${if (w.online) "🟢" else "🔴"} **${w.hostname}** (`${w.ip}`) — `${w.tier.badge}`")
                        if (w.gpuSummary.isNotBlank()) appendLine("  - **GPU:** ${w.gpuSummary}")
                        if (w.activeModel.isNotBlank()) appendLine("  - **Model:** `${w.activeModel}` (${w.contextTokens ?: "auto"} ctx)")
                        if (w.uptimeAndMem.isNotBlank()) appendLine("  - **Vitals:** ${w.uptimeAndMem}")
                        appendLine("  - _${w.detail}_")
                    }
                }
                AgentToolResult("workstations", true, md)
            }

            lower == "/cluster" -> {
                val workers = com.chirasu.mimiai.network.AiClusterOrchestrator.probeRpcCluster(context)
                val hasLocal = com.chirasu.mimiai.network.AiClusterOrchestrator.hasBundledGgmlRpc(context)
                val md = buildString {
                    appendLine("### Distributed `ggml-rpc` Tensor Cluster")
                    appendLine("- **On-Device Android `libggml-rpc.so`:** ${if (hasLocal) "✅ Bundled in `arm64-v8a`" else "Not detected"}")
                    workers.forEach { w ->
                        appendLine("- ${if (w.online) "🟢 ACTIVE" else "⚪ IDLE"} **${w.hostname}** (`${w.ip}:${w.rpcPort}`) — ${w.label}")
                    }
                    appendLine()
                    appendLine("_Hot-swap remote `.gguf` weights or pool RPC workers in **Settings → AI Inference Routes → Pick Route**._")
                }
                AgentToolResult("rpc_cluster", true, md)
            }

            lower.startsWith("/quarantine ") -> {
                val host = t.drop(12).trim()
                val res = HeadscaleController.setNodeQuarantine(context, host, quarantine = true)
                AgentToolResult("quarantine", true, res.message)
            }

            lower.startsWith("/unquarantine ") -> {
                val host = t.drop(14).trim()
                val res = HeadscaleController.setNodeQuarantine(context, host, quarantine = false)
                AgentToolResult("unquarantine", true, res.message)
            }

            lower == "/bootstrap" -> {
                val res = HeadscaleController.generateZeroTouchBootstrap(context)
                val md = if (!res.ok || res.data == null) {
                    "⚠️ Zero-Touch Bootstrap failed: ${res.message}"
                } else {
                    buildString {
                        appendLine("### Zero-Touch CHIRASU PQC Node Bootstrap (1h Single-Use)")
                        appendLine("- **Control Plane:** `${res.data.loginServerUrl}`")
                        appendLine("- **Hybrid KEX Hardening:** `mlkem768x25519-sha256` + Mimi Ed25519 Key")
                        appendLine("```bash")
                        appendLine(res.data.oneLinerScript)
                        appendLine("```")
                    }
                }
                AgentToolResult("bootstrap", true, md)
            }

            lower.startsWith("/dns ") -> {
                val parts = t.drop(5).trim().split(Regex("\\s+"))
                val md = if (parts.size < 2) "Usage: `/dns <fqdn> <ip>` (e.g. `/dns tessa.chirasu.lan 100.64.99.26`)"
                else HeadscaleController.upsertSplitDnsRecord(context, parts[0], parts[1]).message
                AgentToolResult("split_dns", true, md)
            }

            lower == "/index-fleet" -> {
                val summary = com.chirasu.mimiai.rag.FleetConfigRagIndexer.syncFleetConfigsToVault(context)
                AgentToolResult("index_fleet", true, summary)
            }

            lower == "/llm" || lower == "/routes" || lower == "/endpoints" -> {
                val routes = AppGraph.db.routeDao().getAll()
                val statuses = AppGraph.routeMonitor.statuses.value
                val details = AppGraph.routeMonitor.details.value
                val md = buildString {
                    appendLine("### Configured LLM Access Points")
                    routes.forEach { r ->
                        val st = statuses[r.id]?.name ?: "UNKNOWN"
                        val lat = details[r.id]?.latencyMs?.takeIf { it > 0 }?.let { " • ${it}ms" }.orEmpty()
                        val endpoint = when (r.backendType) {
                            "SMART_AUTO", "AUTO" -> "Meta-Router (${r.backendType})"
                            "ONBOARD" -> "In-Process Android AICore (${DevicePlatform.npuShortName})"
                            else -> "`http://${r.host}:${r.port}` (${r.backendType})"
                        }
                        appendLine("- **${r.displayName}** [`$st`$lat] — $endpoint • model: `${r.model}`")
                    }
                    appendLine()
                    appendLine("_Configure or add custom OpenAI / llama.cpp / Ollama endpoints in **Settings → AI Inference Routes**._")
                }
                AgentToolResult("llm_endpoints", true, md)
            }

            lower == "/headscale" || lower.startsWith("/headscale ") -> {
                val arg = lower.removePrefix("/headscale").trim()
                val md = if (arg == "acl") {
                    val res = HeadscaleController.readAclPolicy(context)
                    if (!res.ok) "⚠️ ${res.message}" else "### Headscale ACL Policy (${res.source})\n```json\n${res.data?.take(2800)}\n```"
                } else if (arg == "nodes") {
                    val res = HeadscaleController.listNodes(context)
                    if (!res.ok) "⚠️ Headscale nodes query failed: ${res.message}"
                    else buildString {
                        appendLine("### Headscale Mesh Nodes (${res.data?.size ?: 0} via ${res.source})")
                        res.data.orEmpty().forEach { n ->
                            appendLine("- ${if (n.online) "🟢" else "🔴"} **${n.name}** — `${n.ips.joinToString(", ")}` (user: ${n.user.ifBlank { "default" }})")
                        }
                    }
                } else {
                    val res = HeadscaleController.listRoutes(context)
                    if (!res.ok) "⚠️ Headscale routes query failed: ${res.message}"
                    else buildString {
                        appendLine("### Headscale Routes & Exit Nodes (${res.data?.size ?: 0} via ${res.source})")
                        if (res.data.isNullOrEmpty()) appendLine("_No advertised routes found._")
                        res.data.orEmpty().forEach { rt ->
                            val badge = if (rt.enabled) "✅ ENABLED" else "⏸ DISABLED"
                            appendLine("- `#${rt.id}` **${rt.nodeName}** → `${rt.prefix}` ($badge)")
                        }
                    }
                }
                AgentToolResult("headscale", true, md)
            }

            lower == "/lan" || lower == "/lan-scan" -> {
                val scan = NetworkDiscoveryEngine.scanLanViaJumpHost(context)
                val md = if (!scan.ok) {
                    "⚠️ LAN scan failed: ${scan.error}"
                } else {
                    buildString {
                        appendLine("### Discovered LAN & Gateway Devices (via `${scan.jumpHost}`)")
                        if (scan.devices.isEmpty()) appendLine("_No active ARP neighbors found._")
                        scan.devices.forEach { d ->
                            appendLine("- **${d.hostname}** (`${d.ip}`) — ${d.kind.badge} • `${d.macAddress.ifBlank { "no-mac" }}`")
                        }
                    }
                }
                AgentToolResult("lan_scan", true, md)
            }

            lower == "/incidents" -> {
                val list = runCatching { AppGraph.db.fleetDao().getOpenIncidents() }.getOrDefault(emptyList())
                val fmt = SimpleDateFormat("MMM d HH:mm", Locale.getDefault())
                val md = if (list.isEmpty()) {
                    "✅ **Zero open Constellation incidents.** All monitored nodes are stable."
                } else {
                    buildString {
                        appendLine("### Open Constellation Incidents (${list.size})")
                        list.forEach { inc ->
                            appendLine("- **[${inc.severity}] ${inc.hostname}** — `${inc.kind}` since ${fmt.format(Date(inc.openedAt))} (${inc.detail})")
                        }
                    }
                }
                AgentToolResult("incidents", true, md)
            }

            lower == "/audit-log" || lower == "/auditlog" -> {
                val rows = runCatching { AppGraph.db.fleetDao().getRecentAuditLog(20) }.getOrDefault(emptyList())
                val fmt = SimpleDateFormat("MMM d HH:mm", Locale.getDefault())
                val md = if (rows.isEmpty()) {
                    "_No fleet audit entries recorded yet._"
                } else {
                    buildString {
                        appendLine("### Recent Fleet Overseer Audit Log (${rows.size})")
                        rows.forEach { r ->
                            val icon = if (r.exitCode == 0) "✅" else "⚠️"
                            appendLine("- $icon `${fmt.format(Date(r.timestamp))}` **${r.hostname}** `${r.action}` (exit=${r.exitCode}) via ${r.deviceName.ifBlank { "Mobile" }} — `${r.command.take(70)}`")
                        }
                    }
                }
                AgentToolResult("audit_log", true, md)
            }

            lower == "/playbooks" -> {
                val pbs = runCatching { AppGraph.db.fleetDao().getAllPlaybooks() }.getOrDefault(emptyList())
                val md = buildString {
                    appendLine("### Saved Fleet Playbooks (${pbs.size})")
                    pbs.forEach { pb ->
                        appendLine("- **`${pb.id}`** — **${pb.name}** (`${pb.targetScope}`): ${pb.description}")
                    }
                    appendLine()
                    appendLine("Run any playbook with `/playbook <id>` or from **Constellation → Overseer**.")
                }
                AgentToolResult("playbooks", true, md)
            }

            lower.startsWith("/playbook ") -> {
                val id = t.drop(10).trim()
                val pb = runCatching { AppGraph.db.fleetDao().getPlaybook(id) }.getOrNull()
                    ?: return AgentToolResult("playbook", true, "⚠️ Playbook `$id` not found. Run `/playbooks` to list available playbooks.")
                val prefs = AppGraph.preferences
                val port = prefs.fleetSshPort.first()
                val accounts = prefs.fleetNodeAccounts.first()
                val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
                val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }
                val targets = when (pb.targetScope.uppercase(Locale.US)) {
                    "AI_NODES" -> FleetRegistry.ALL_NODES.filter { "ai" in it.tags }
                    "EXIT_NODES" -> FleetRegistry.ALL_NODES.filter { it.isExitNode }
                    "ALL_ONLINE" -> FleetPinger.pingConstellation(FleetRegistry.ALL_NODES, timeoutMs = 1500, sshPort = port)
                        .values.filter { it.isReachable }.map { it.node }
                    else -> pb.targetScope.split(",").mapNotNull { FleetRegistry.byHostname(it.trim()) }
                }
                if (targets.isEmpty()) {
                    return AgentToolResult("playbook", true, "⚠️ No reachable target nodes matched scope `${pb.targetScope}`.")
                }
                val results = FleetOverseer2.broadcastCommand(context, targets, pb.command, accounts, fallbackPass, key, port)
                val passed = results.count { it.succeeded }
                FleetControlPlane.recordAudit(pb.targetScope, "playbook:${pb.id}", pb.command, if (passed == results.size) 0 else 1, "$passed/${results.size} passed")
                val md = buildString {
                    appendLine("### Playbook: ${pb.name} ($passed/${results.size} succeeded)")
                    results.forEach { r ->
                        val preview = (r.stdout.ifBlank { r.stderr.ifBlank { r.error.orEmpty() } }).trim().replace("\n", " | ").take(180)
                        appendLine("- ${if (r.succeeded) "✅" else "⚠️"} **${r.node.hostname}** (${r.durationMs}ms): `$preview`")
                    }
                }
                AgentToolResult("playbook", true, md)
            }

            lower == "/sync-mirror" -> {
                val prefs = AppGraph.preferences
                val peerId = prefs.pqcSyncPeerId.first().trim()
                val relayHost = prefs.syncHost.first().trim().ifBlank { "demo-lab" }
                val node = FleetRegistry.byHostname(relayHost)
                val md = when {
                    peerId.isBlank() -> "⚠️ No paired PQC peer selected. Pair Pixel & S25 Ultra in **Settings → Post-Quantum Security Fortress**."
                    node == null -> "⚠️ Sync relay host `$relayHost` not found in Constellation."
                    else -> runCatching {
                        val res = TailnetSyncManager.mirrorSyncPqc(context, node, peerId, prefs)
                        "✅ **PQC Mirror Sync complete via `${res.relayHost}`**\n" +
                            "- Pulled from peer: ${if (res.pulledFromPeer) "Yes (${res.mergeStats?.summary()})" else "No new changes"}\n" +
                            "- Pushed sealed envelope: ${(res.pushedBytes / 1024).coerceAtLeast(1)} KB for `$peerId`"
                    }.getOrElse { "⚠️ PQC Mirror Sync failed: ${it.message}" }
                }
                AgentToolResult("sync_mirror", true, md)
            }

            lower == "/battery" || lower == "/thermal" -> {
                val unres = DevicePlatform.isIgnoringBatteryOptimizations(context)
                val therm = DevicePlatform.currentThermalLevel(context)
                val mem = DevicePlatform.inspectHostMemory(context)
                val md = buildString {
                    appendLine("### ${DevicePlatform.deviceShortName} Overseer Hardware & Power Guard")
                    appendLine("- **Battery Mode:** ${if (unres) "✅ Unrestricted (Doze / Deep Sleep exempt)" else "⚠️ Optimized — grant Unrestricted in Settings → Overseer Reliability"}")
                    appendLine("- **Thermal Status:** ${therm.label}")
                    appendLine("- **RAM:** ${mem.totalPhysicalGb} GB tier (${mem.availHostMb / 1024.0} GB currently free)")
                    appendLine("- **Vulkan GGUF Backend:** ${if (DevicePlatform.hasBundledVulkanBackend(context)) "✅ Bundled (`libggml-vulkan.so`)" else "Not bundled (using ${DevicePlatform.localGgufBackendLabel})"}")
                }
                AgentToolResult("battery_thermal", true, md)
            }

            lower.startsWith("/rag ") -> {
                val q = t.drop(5).trim()
                val hits = AppGraph.knowledgeVault.query(q, topK = 4)
                val md = if (hits.isEmpty()) {
                    "No encrypted Knowledge Vault documents matched **`$q`**. Add PDFs, Markdown files, or notes in **Settings → Knowledge Vault**."
                } else {
                    buildString {
                        appendLine("### Offline PQC Knowledge Vault Matches for \"$q\"")
                        hits.forEachIndexed { idx, h ->
                            appendLine("**${idx + 1}. ${h.docTitle}** (chunk #${h.chunkIndex + 1}, score ${String.format(Locale.US, "%.2f", h.score)})")
                            appendLine("> ${h.text.take(360).replace("\n", "\n> ")}")
                            appendLine()
                        }
                    }
                }
                AgentToolResult("rag_search", true, md)
            }

            lower == "/pqc" || lower == "/audit" -> {
                val a = AppGraph.pqcIdentity.audit.value
                val sudo = AppGraph.sudoVault.status.value
                val md = buildString {
                    appendLine("### NIST Post-Quantum Cryptography Audit")
                    appendLine("- **Device Identity:** `${a.deviceId}`")
                    appendLine("- **Hybrid KEM (FIPS 203):** ${a.kemAlgorithm} (`${a.kemFingerprint}`)")
                    appendLine("- **Signatures (FIPS 204):** ${a.sigAlgorithm} (`${a.mlDsaFingerprint}`)")
                    appendLine("- **Root Archival Sig (FIPS 205):** ${a.rootSigAlgorithm} (`${a.slhDsaFingerprint}`)")
                    appendLine("- **Hardware Backing:** ${if (a.strongBoxBacked) "Android StrongBox HSM" else if (a.hardwareBacked) "Android Keystore TEE" else "Software"}")
                    appendLine("- **Database at Rest:** ${if (a.dbEncryptedSqlCipher) "✅ " else "⚠️ "}${a.dbEncryptionDetail}")
                    appendLine("- **PQC Sudo Vault:** ${sudo.algorithm} (${sudo.totalEntries} host keys)")
                    appendLine("- **Trusted Paired Peers:** ${a.trustedPeersCount} device(s)")
                    appendLine("- **Verified Signed Manifests:** ${a.verifiedManifestsCount}")
                }
                AgentToolResult("pqc_audit", true, md)
            }

            else -> null
        }
    }

    /**
     * Automatically retrieves relevant offline encrypted Knowledge Vault excerpts
     * to enrich any normal LLM prompt.
     */
    suspend fun buildAutomaticPromptContext(userText: String): String {
        val ragHits = runCatching { AppGraph.knowledgeVault.query(userText, topK = 3) }.getOrDefault(emptyList())
        return if (ragHits.isNotEmpty() && ragHits.first().score >= 0.8) {
            AppGraph.knowledgeVault.formatContextBlock(ragHits)
        } else {
            ""
        }
    }
}
