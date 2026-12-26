package com.chirasu.mimiai.agent

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.SreRemediationPlanEntity
import com.chirasu.mimiai.network.FleetCommandGuard
import com.chirasu.mimiai.network.FleetControlPlane
import com.chirasu.mimiai.network.FleetKeyManager
import com.chirasu.mimiai.network.FleetSsh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Pillar 0 & Pillar 1: Closed-Loop Autonomous SRE & Power-Unlock Engine.
 *
 * Bridges:
 * - **Pillar 0**: 1-tap Full-Root Overseer fleet provisioning + `demo-gpu-win` (1080 Ti `-c 8192 -ctk q8_0 -ctv q8_0`
 *   & OpenSSH) + `demo-nexus`/`demo-headscale` Collector 2.0 HA daemon deployment.
 * - **Pillar 1**: `[[PROPOSE_PLAN:hostname|title|command|verify_command]]` closed-loop remediation
 *   with Biometric-gated approval cards, post-execution verification, and Tier-0 Autonomous Self-Healing.
 */
object AutonomousSreEngine {

    const val RISK_BLOCKED = "BLOCKED"
    const val RISK_TIER0_AUTO = "TIER0_AUTO"
    const val RISK_TIER1_APPROVE = "TIER1_APPROVE"
    const val RISK_TIER2_DESTRUCTIVE = "TIER2_DESTRUCTIVE"

    const val STATUS_PROPOSED = "PROPOSED"
    const val STATUS_EXECUTING = "EXECUTING"
    const val STATUS_VERIFIED = "VERIFIED"
    const val STATUS_FAILED = "FAILED"
    const val STATUS_REJECTED = "REJECTED"

    data class ProposedPlanDirective(
        val hostname: String,
        val title: String,
        val command: String,
        val verifyCommand: String,
    )

    private val PLAN_REGEX = Regex("\\[\\[PROPOSE_PLAN:([^\\]]+)\\]\\]")

    /** Strict allowlist of safe, idempotent Tier-0 daemon/log recoveries eligible for optional Auto-Heal. */
    private val TIER0_ALLOWLIST = listOf(
        Regex("^(?:sudo\\s+)?systemctl\\s+restart\\s+(ollama|llama-server|searxng|caddy|pihole-FTL|tailscaled)$"),
        Regex("^(?:sudo\\s+)?sv\\s+restart\\s+(ollama|llama-server|searxng|caddy|tailscaled)$"),
        Regex("^(?:sudo\\s+)?journalctl\\s+--vacuum-size=(?:100|200|250|500)M$"),
    )

    private val DESTRUCTIVE_KEYWORDS = Regex(
        "(?i)\\b(reboot|shutdown|poweroff|halt|nft\\s+|iptables\\s+|ufw\\s+|systemctl\\s+stop|sv\\s+down|kill\\s+-9|pkill)\\b"
    )

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Pure-Kotlin parser for `[[PROPOSE_PLAN:host|title|cmd|verifyCmd]]` directives. */
    fun parsePlanDirectives(text: String): List<ProposedPlanDirective> =
        PLAN_REGEX.findAll(text).mapNotNull { m ->
            val parts = m.groupValues[1].split("|").map { it.trim() }
            if (parts.size < 3) return@mapNotNull null
            val host = parts[0].lowercase(Locale.US)
            val title = parts[1].ifBlank { "Remediate $host" }
            val cmd = parts[2]
            val verify = parts.getOrNull(3).orEmpty().ifBlank { defaultVerifyCommandFor(cmd) }
            if (host.isBlank() || cmd.isBlank()) null
            else ProposedPlanDirective(host, title, cmd, verify)
        }.toList()

    fun stripPlanDirectives(text: String): String =
        text.replace(PLAN_REGEX, "").trim()

    fun defaultVerifyCommandFor(command: String): String {
        val svcMatch = Regex("(?:systemctl|sv)\\s+restart\\s+([a-zA-Z0-9._@-]+)").find(command)
        if (svcMatch != null) {
            val svc = svcMatch.groupValues[1]
            return "if command -v systemctl >/dev/null 2>&1; then systemctl is-active $svc; else sv status $svc; fi"
        }
        return "echo SRE_VERIFY_OK"
    }

    /** Pure-Kotlin risk classifier backed by [FleetCommandGuard]. */
    fun classifyRiskTier(command: String): String {
        val trimmed = command.trim()
        if (FleetCommandGuard.checkBlocked(trimmed) != null) return RISK_BLOCKED
        if (TIER0_ALLOWLIST.any { it.matches(trimmed) }) return RISK_TIER0_AUTO
        if (DESTRUCTIVE_KEYWORDS.containsMatchIn(trimmed)) return RISK_TIER2_DESTRUCTIVE
        return RISK_TIER1_APPROVE
    }

    const val SRE_PLANNER_PROMPT: String = """
[CLOSED-LOOP SRE REMEDIATION PROTOCOL]
When live evidence confirms a concrete broken service, stalled daemon, or config/resource fault that needs a write/remediation action, you may propose ONE executable SRE plan on its own line:
[[PROPOSE_PLAN:hostname|Short Fix Title|exact_shell_command|verification_command]]
Example:
[[PROPOSE_PLAN:demo-lab|Restart Ollama Service|sudo systemctl restart ollama|systemctl is-active ollama]]
Rules:
- Never propose destructive disk/key wipes.
- Tier-0 daemon restarts auto-heal when Senpai has Tier-0 Auto-Heal enabled; all other plans render a Biometric Approval Card in chat and auto-run `verification_command` right after execution.
"""

    /** Serializes an [SreRemediationPlanEntity] for rendering inside a `role = "sre_plan"` chat card. */
    fun planToJson(plan: SreRemediationPlanEntity): JSONObject = JSONObject()
        .put("planId", plan.id)
        .put("conversationId", plan.conversationId)
        .put("hostname", plan.hostname)
        .put("title", plan.title)
        .put("rationale", plan.rationale)
        .put("command", plan.command)
        .put("verifyCommand", plan.verifyCommand)
        .put("riskTier", plan.riskTier)
        .put("status", plan.status)
        .put("outputLog", plan.outputLog)
        .put("verificationOutput", plan.verificationOutput)
        .put("createdAt", plan.createdAt)
        .put("executedAt", plan.executedAt ?: 0L)

    /**
     * Registers a proposed [ProposedPlanDirective] in Room. If `riskTier == TIER0_AUTO` and
     * `sreAutoHealTier0` is enabled, executes & verifies immediately; otherwise stages for Biometric approval.
     */
    suspend fun registerOrAutoExecutePlan(
        context: Context,
        conversationId: String,
        directive: ProposedPlanDirective,
        rationale: String = "",
    ): SreRemediationPlanEntity = withContext(Dispatchers.IO) {
        val risk = classifyRiskTier(directive.command)
        val initialStatus = if (risk == RISK_BLOCKED) STATUS_REJECTED else STATUS_PROPOSED
        val blockedMsg = if (risk == RISK_BLOCKED) {
            FleetCommandGuard.checkBlocked(directive.command) ?: "Blocked by safety guard"
        } else ""

        val plan = SreRemediationPlanEntity(
            id = "sre_${UUID.randomUUID().toString().take(12)}",
            conversationId = conversationId,
            hostname = directive.hostname,
            title = directive.title,
            rationale = rationale.take(400),
            command = directive.command,
            verifyCommand = directive.verifyCommand,
            riskTier = risk,
            status = initialStatus,
            outputLog = blockedMsg,
            createdAt = System.currentTimeMillis(),
        )
        runCatching { AppGraph.db.fleetDao().upsertPlan(plan) }

        val autoHeal = runCatching { AppGraph.preferences.sreAutoHealTier0.first() }.getOrDefault(false)
        if (risk == RISK_TIER0_AUTO && autoHeal) {
            return@withContext executeAndVerifyPlan(context, plan.id) ?: plan
        }
        plan
    }

    /**
     * Executes [planId] over Hybrid-PQC SSH (or universal workstation fallback for `demo-gpu-win` / `demo-gpu-02`),
     * runs `verifyCommand`, updates `sre_plans` + any linked chat message card, and writes an audit record.
     */
    suspend fun executeAndVerifyPlan(
        context: Context,
        planId: String,
        messageRowId: Long? = null,
    ): SreRemediationPlanEntity? = withContext(Dispatchers.IO) {
        val dao = AppGraph.db.fleetDao()
        val plan = dao.getPlan(planId) ?: return@withContext null
        val blocked = FleetCommandGuard.checkBlocked(plan.command)
        if (blocked != null) {
            val rejected = plan.copy(status = STATUS_REJECTED, outputLog = blocked, executedAt = System.currentTimeMillis())
            dao.upsertPlan(rejected)
            messageRowId?.let { updateChatRow(it, rejected) }
            return@withContext rejected
        }

        val running = plan.copy(status = STATUS_EXECUTING)
        dao.upsertPlan(running)
        messageRowId?.let { updateChatRow(it, running) }

        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim()
            .ifBlank { FleetKeyManager.readExistingPrivateKey(context) }
            .takeIf { it.isNotBlank() }

        val targetNode = resolveExecutionNode(plan.hostname, accounts)
        val user = accounts[targetNode.hostname]?.takeIf { it.isNotBlank() } ?: targetNode.defaultUser
        val pass = FleetControlPlane.resolveSudoPassword(targetNode.hostname, fallbackPass)

        val execRes = FleetControlPlane.executeCommand(
            context = context,
            node = targetNode,
            command = plan.command,
            username = user,
            password = pass,
            privateKey = key,
            port = port,
        )

        val execLog = buildString {
            if (execRes.stdout.isNotBlank()) appendLine(execRes.stdout.trim())
            if (execRes.stderr.isNotBlank()) appendLine("[stderr] ${execRes.stderr.trim()}")
            if (!execRes.error.isNullOrBlank()) appendLine("[error] ${execRes.error}")
        }.trim().take(3500)

        var verifyOk = execRes.isOnline && execRes.exitCode == 0 && execRes.error.isNullOrBlank()
        var verifyLog = ""
        if (verifyOk && plan.verifyCommand.isNotBlank()) {
            val verRes = FleetControlPlane.executeCommand(
                context = context,
                node = targetNode,
                command = plan.verifyCommand,
                username = user,
                password = pass,
                privateKey = key,
                port = port,
            )
            verifyOk = verRes.isOnline && verRes.exitCode == 0
            verifyLog = (verRes.stdout.ifBlank { verRes.stderr.ifBlank { verRes.error.orEmpty() } }).trim().take(1200)
        }

        val finalStatus = if (verifyOk) STATUS_VERIFIED else STATUS_FAILED
        val completed = plan.copy(
            status = finalStatus,
            outputLog = execLog,
            verificationOutput = verifyLog,
            executedAt = System.currentTimeMillis(),
        )
        dao.upsertPlan(completed)
        messageRowId?.let { updateChatRow(it, completed) }

        FleetControlPlane.recordAudit(
            hostname = targetNode.hostname,
            action = if (plan.riskTier == RISK_TIER0_AUTO) "sre_auto_heal" else "sre_plan_exec",
            command = plan.command,
            exitCode = if (verifyOk) 0 else execRes.exitCode.takeIf { it != 0 } ?: 1,
            summary = "${completed.title}: $finalStatus (${verifyLog.take(80)})",
        )

        if (verifyOk) {
            runCatching { dao.resolveIncident(targetNode.hostname, "SERVICE_DOWN") }
            runCatching { dao.resolveIncident(targetNode.hostname, "NODE_OFFLINE") }
        }
        completed
    }

    fun launchBiometricApprovedPlan(
        context: Context,
        planId: String,
        messageRowId: Long,
    ) {
        val appCtx = context.applicationContext
        bgScope.launch {
            executeAndVerifyPlan(appCtx, planId, messageRowId)
        }
    }

    fun rejectPlanAsync(planId: String, messageRowId: Long) {
        bgScope.launch {
            val dao = AppGraph.db.fleetDao()
            val plan = dao.getPlan(planId) ?: return@launch
            val rejected = plan.copy(status = STATUS_REJECTED, executedAt = System.currentTimeMillis())
            dao.upsertPlan(rejected)
            updateChatRow(messageRowId, rejected)
        }
    }

    /**
     * Tier-0 Watchdog / Collector Auto-Heal hook: attempts safe allowlisted daemon recovery
     * (`ollama`, `llama-server`, `searxng`) when a monitored service goes down and `sreAutoHealTier0` is ON.
     */
    suspend fun tryAutoHealServiceFailure(
        context: Context,
        hostname: String,
        serviceName: String,
    ): SreRemediationPlanEntity? {
        val enabled = runCatching { AppGraph.preferences.sreAutoHealTier0.first() }.getOrDefault(false)
        if (!enabled) return null
        val safeSvc = serviceName.trim()
        val cmd = "sudo systemctl restart $safeSvc"
        if (classifyRiskTier(cmd) != RISK_TIER0_AUTO) return null
        val directive = ProposedPlanDirective(
            hostname = hostname,
            title = "Tier-0 Auto-Heal: Restart $safeSvc",
            command = cmd,
            verifyCommand = "systemctl is-active $safeSvc",
        )
        return registerOrAutoExecutePlan(context, "", directive, "Automatic Tier-0 recovery triggered by Watchdog/Collector")
    }

    /**
     * Pillar 0: 1-tap Full-Root Overseer unlock across all reachable/keyed Constellation Linux hosts.
     */
    suspend fun provisionFullRootAcrossFleet(context: Context): String = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        prefs.setFleetFullRootOverseer(true)
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim()
            .ifBlank { FleetKeyManager.readExistingPrivateKey(context) }
            .takeIf { it.isNotBlank() }

        val nodes = FleetRegistry.ALL_NODES
        val sem = Semaphore(6)
        val outcomes = coroutineScope {
            nodes.map { node ->
                async {
                    sem.withPermit {
                        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
                        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, fallbackPass)
                        FleetControlPlane.clearOverseerCache(user, node.hostname)
                        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = 1800)) {
                            return@withPermit Triple(node.hostname, false, "offline")
                        }
                        val script = FleetKeyManager.buildOverseerGrantScript(user, fullRoot = true)
                        var session: com.jcraft.jsch.Session? = null
                        try {
                            session = FleetSsh.openSession(node, user, port, password = if (key == null) pass else null, privateKey = key, timeoutMs = 6000)
                            val (rc, out, _) = FleetControlPlane.execWithStdin(session, script, stdinPassword = pass, timeoutMs = 12_000)
                            val ok = rc == 0 && out.contains("MIMI_OVERSEER_GRANTED")
                            Triple(node.hostname, ok, if (ok) "NOPASSWD: ALL + Polkit active" else "needs sudo password in Vault")
                        } catch (e: Exception) {
                            Triple(node.hostname, false, e.message?.take(60) ?: "SSH failed")
                        } finally {
                            runCatching { session?.disconnect() }
                        }
                    }
                }
            }.awaitAll()
        }
        val granted = outcomes.count { it.second }
        FleetControlPlane.recordAudit("ALL_NODES", "overseer_full_root_unlock", "provision 90-mimi-overseer NOPASSWD:ALL", if (granted > 0) 0 else 1, "$granted/${nodes.size} granted")
        buildString {
            appendLine("### Pillar 0: Full-Root Overseer Unlock ($granted/${nodes.size} Linux nodes upgraded)")
            outcomes.filter { it.second }.take(14).forEach { (h, _, msg) -> appendLine("- ✅ **$h**: $msg") }
            val pending = outcomes.filterNot { it.second }
            if (pending.isNotEmpty()) {
                appendLine("- ℹ️ **Skipped / Needs Vault Password (${pending.size}):** ${pending.joinToString(", ") { "${it.first} (${it.third})" }}")
            }
        }.trim()
    }

    /**
     * Pillar 0: Ready-to-run workstation & HA Collector optimization commands for `demo-gpu-win` (1080 Ti),
     * `demo-gpu-02` (Qwen 3.6 32B), and `demo-nexus` / `demo-headscale`.
     */
    fun buildPillar0OptimizationGuide(): String = """
### Pillar 0 Workstation & Collector 2.0 Quick-Unlock Snippets

**1. `demo-gpu-win` (`100.64.99.24` — GTX 1080 Ti 8K Q8_0 KV Cache + Windows OpenSSH `:22`):**
```powershell
# Run in Administrator PowerShell on demo-gpu-win:
Add-WindowsCapability -Online -Name OpenSSH.Server~~~~0.0.1.0
Start-Service sshd; Set-Service -Name sshd -StartupType Automatic
New-NetFirewallRule -Name "Tailnet-OpenSSH" -DisplayName "Tailnet OpenSSH" -Enabled True -Direction Inbound -Protocol TCP -Action Allow -LocalPort 22

# Optimal GTX 1080 Ti 11GB llama-server flags (unlocks full 8K context + Effort):
llama-server.exe -m Qwen3-14B-Q4_K_M.gguf --host 100.64.99.24 --port 8081 -ngl 99 -c 8192 --cache-type-k q8_0 --cache-type-v q8_0 -fa
```

**2. `demo-gpu-02` (`100.64.99.26:8080` — Dual 8GB AMD W5500 + RX 470 · Qwen3.6-32B):**
```bash
# Recommended 16GB Dual-GPU split + Q8_0/Q4_0 KV cache for Qwen3.6-32B:
llama-server -m Qwen3.6-32B-IQ4_XS.gguf --host 100.64.99.26 --port 8080 -ngl 99 --split-mode layer --tensor-split 0.5,0.5 -c 16384 -ctk q8_0 -ctv q8_0 -fa
```

**3. `demo-nexus` (`100.64.99.3`) & `demo-headscale` (`100.64.99.1`) — Collector 2.0 SSE/HA Daemon:**
```bash
python3 mimi_overseer_collector.py --bind 100.64.99.3 --port 8787 --interval 15 --peer-collector http://100.64.99.1:8787
```
""".trimIndent()

    private fun resolveExecutionNode(hostname: String, accounts: Map<String, String>): FleetNode {
        FleetRegistry.byHostname(hostname)?.let { return it }
        return when (hostname.lowercase(Locale.US)) {
            "demo-gpu-win", "100.64.99.24" -> FleetNode(
                hostname = "demo-gpu-win",
                ip = "100.64.99.24",
                os = "Windows",
                residentPersonas = listOf("Yui"),
                defaultUser = accounts["demo-gpu-win"] ?: "operator",
            )
            "demo-gpu-02", "100.64.99.26" -> FleetNode(
                hostname = "demo-gpu-02",
                ip = "100.64.99.26",
                os = "Workstation",
                residentPersonas = listOf("Tessa"),
                defaultUser = accounts["demo-gpu-02"] ?: "tessa",
            )
            else -> FleetNode(
                hostname = hostname,
                ip = hostname,
                os = "Linux",
                residentPersonas = emptyList(),
                defaultUser = accounts[hostname] ?: "meshadmin",
            )
        }
    }

    private suspend fun updateChatRow(messageRowId: Long, plan: SreRemediationPlanEntity) {
        runCatching {
            AppGraph.db.messageDao().updateContent(messageRowId, planToJson(plan).toString())
        }
    }
}
