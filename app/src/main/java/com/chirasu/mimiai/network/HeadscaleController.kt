package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.FleetRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native Headscale Control Plane Controller for Mimi-AI.
 *
 * Lets Mimi act as the full Tailnet administrator from Pixel 11 Pro XL or Galaxy S25 Ultra:
 * - List Headscale nodes & online/expiry state
 * - List, enable, and disable advertised subnet & exit routes
 * - Generate single-use pre-auth keys for onboarding new devices
 *
 * Automatically uses the Headscale REST API (`headscaleApiUrl` + `headscaleApiKey`) when configured,
 * and falls back seamlessly to Hybrid-PQC SSH (`headscale ... -o json`) on `demo-headscale` / `demo-nexus`.
 */
object HeadscaleController {

    private val CONTROLLER_HOSTS = listOf("demo-headscale", "demo-nexus")

    data class HeadscaleRoute(
        val id: String,
        val nodeName: String,
        val prefix: String,
        val advertised: Boolean,
        val enabled: Boolean,
        val isPrimary: Boolean,
    )

    data class HeadscaleNodeSummary(
        val id: String,
        val name: String,
        val ips: List<String>,
        val online: Boolean,
        val user: String,
    )

    data class ControlResult<T>(
        val ok: Boolean,
        val source: String,
        val data: T? = null,
        val message: String = "",
    )

    /** Lists all Headscale advertised & approved routes (subnet routers + exit nodes). */
    suspend fun listRoutes(context: Context): ControlResult<List<HeadscaleRoute>> = withContext(Dispatchers.IO) {
        val apiUrl = AppGraph.preferences.headscaleApiUrl.first().trim().trimEnd('/')
        val apiKey = AppGraph.preferences.headscaleApiKey.first().trim()

        if (apiUrl.isNotBlank() && apiKey.isNotBlank()) {
            val rest = runCatching {
                val req = Request.Builder()
                    .url("$apiUrl/api/v1/routes")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                AppGraph.http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.message}")
                    val body = resp.body?.string().orEmpty()
                    parseRoutesJson(body)
                }
            }
            if (rest.isSuccess) {
                return@withContext ControlResult(true, "Headscale REST API", rest.getOrThrow(), "${rest.getOrThrow().size} routes")
            }
        }

        val ssh = execOnController(context, "sudo headscale routes list -o json 2>/dev/null || headscale routes list -o json")
        if (!ssh.first) {
            return@withContext ControlResult(false, "SSH", message = ssh.second)
        }
        val parsed = parseRoutesJson(ssh.second)
        ControlResult(true, "Headscale CLI (SSH)", parsed, "${parsed.size} routes")
    }

    /** Enables or disables a Headscale route by [routeId]. Caller should gate behind BiometricGate! */
    suspend fun setRouteEnabled(context: Context, routeId: String, enable: Boolean): ControlResult<String> = withContext(Dispatchers.IO) {
        val cleanId = routeId.filter(Char::isDigit)
        if (cleanId.isBlank()) return@withContext ControlResult(false, "Input", message = "Invalid route ID")

        val verb = if (enable) "enable" else "disable"
        val apiUrl = AppGraph.preferences.headscaleApiUrl.first().trim().trimEnd('/')
        val apiKey = AppGraph.preferences.headscaleApiKey.first().trim()

        if (apiUrl.isNotBlank() && apiKey.isNotBlank()) {
            val rest = runCatching {
                val req = Request.Builder()
                    .url("$apiUrl/api/v1/routes/$cleanId/$verb")
                    .header("Authorization", "Bearer $apiKey")
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                AppGraph.http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.message}")
                    "Route #$cleanId ${verb}d via Headscale API"
                }
            }
            if (rest.isSuccess) {
                FleetControlPlane.recordAudit("headscale", "headscale_route_$verb", "route $cleanId $verb", 0, rest.getOrThrow())
                return@withContext ControlResult(true, "Headscale REST API", rest.getOrThrow(), rest.getOrThrow())
            }
        }

        val cmd = "sudo headscale routes $verb -r $cleanId 2>&1 || headscale routes $verb -r $cleanId 2>&1"
        val ssh = execOnController(context, cmd)
        FleetControlPlane.recordAudit("headscale", "headscale_route_$verb", cmd, if (ssh.first) 0 else 1, ssh.second.take(200))
        ControlResult(ssh.first, "Headscale CLI (SSH)", ssh.second, ssh.second.ifBlank { "Route #$cleanId ${verb}d" })
    }

    /** Lists all nodes registered in Headscale. */
    suspend fun listNodes(context: Context): ControlResult<List<HeadscaleNodeSummary>> = withContext(Dispatchers.IO) {
        val apiUrl = AppGraph.preferences.headscaleApiUrl.first().trim().trimEnd('/')
        val apiKey = AppGraph.preferences.headscaleApiKey.first().trim()

        if (apiUrl.isNotBlank() && apiKey.isNotBlank()) {
            val rest = runCatching {
                val req = Request.Builder()
                    .url("$apiUrl/api/v1/node")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                AppGraph.http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}: ${resp.message}")
                    parseNodesJson(resp.body?.string().orEmpty())
                }
            }
            if (rest.isSuccess) {
                return@withContext ControlResult(true, "Headscale REST API", rest.getOrThrow(), "${rest.getOrThrow().size} nodes")
            }
        }

        val ssh = execOnController(context, "sudo headscale nodes list -o json 2>/dev/null || headscale nodes list -o json")
        if (!ssh.first) {
            return@withContext ControlResult(false, "SSH", message = ssh.second)
        }
        val parsed = parseNodesJson(ssh.second)
        ControlResult(true, "Headscale CLI (SSH)", parsed, "${parsed.size} nodes")
    }

    /** Creates a short-lived single-use Headscale pre-auth key for onboarding a new device. */
    suspend fun createPreAuthKey(context: Context, user: String = "default", expiration: String = "1h"): ControlResult<String> = withContext(Dispatchers.IO) {
        val safeUser = user.replace(Regex("[^a-zA-Z0-9._-]"), "").ifBlank { "default" }
        val safeExp = expiration.replace(Regex("[^a-zA-Z0-9]"), "").ifBlank { "1h" }
        val cmd = "sudo headscale preauthkeys create -u $safeUser -e $safeExp 2>&1 || headscale preauthkeys create -u $safeUser -e $safeExp 2>&1"
        val ssh = execOnController(context, cmd)
        FleetControlPlane.recordAudit("headscale", "headscale_preauthkey", "preauthkeys create -u $safeUser -e $safeExp", if (ssh.first) 0 else 1, if (ssh.first) "Key generated" else ssh.second.take(120))
        ControlResult(ssh.first, "Headscale CLI (SSH)", ssh.second.trim(), if (ssh.first) "Pre-auth key created ($safeExp)" else ssh.second)
    }

    // ─── Pillar 6: Sovereign Zero-Trust Mesh (Quarantine, ACL/DNS Rollback, Zero-Touch PQC Bootstrap) ───

    data class ZeroTouchBootstrapBundle(
        val preAuthKey: String,
        val loginServerUrl: String,
        val pqcSshPubKey: String,
        val oneLinerScript: String,
    )

    /**
     * Pure-Kotlin builder for non-lockout nftables/iptables Quarantine firewall commands.
     * Preserves inbound/outbound SSH (`sshPort`) on `100.64.99.0/10` so Mimi/bastion can always inspect & lift quarantine!
     */
    fun buildQuarantineFirewallScript(quarantine: Boolean, sshPort: Int = 22): String {
        val safePort = sshPort.coerceIn(1, 65535)
        return if (quarantine) {
            """
            if command -v nft >/dev/null 2>&1; then
              sudo nft add table inet mimi_quarantine 2>/dev/null || true
              sudo nft flush table inet mimi_quarantine 2>/dev/null || true
              sudo nft 'add chain inet mimi_quarantine input { type filter hook input priority -10; policy drop; }'
              sudo nft 'add chain inet mimi_quarantine output { type filter hook output priority -10; policy drop; }'
              sudo nft add rule inet mimi_quarantine input iif lo accept
              sudo nft add rule inet mimi_quarantine output oif lo accept
              sudo nft add rule inet mimi_quarantine input ct state established,related accept
              sudo nft add rule inet mimi_quarantine output ct state established,related accept
              sudo nft add rule inet mimi_quarantine input udp sport 41641 accept
              sudo nft add rule inet mimi_quarantine output udp dport 41641 accept
              sudo nft add rule inet mimi_quarantine input ip saddr 100.64.99.0/10 tcp dport $safePort accept
              echo QUARANTINE_NFT_ACTIVE
            elif command -v iptables >/dev/null 2>&1; then
              sudo iptables -N MIMI_QUARANTINE 2>/dev/null || sudo iptables -F MIMI_QUARANTINE
              sudo iptables -A MIMI_QUARANTINE -i lo -j ACCEPT
              sudo iptables -A MIMI_QUARANTINE -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
              sudo iptables -A MIMI_QUARANTINE -s 100.64.99.0/10 -p tcp --dport $safePort -j ACCEPT
              sudo iptables -A MIMI_QUARANTINE -j DROP
              sudo iptables -C INPUT -j MIMI_QUARANTINE 2>/dev/null || sudo iptables -I INPUT 1 -j MIMI_QUARANTINE
              echo QUARANTINE_IPT_ACTIVE
            else
              echo NO_FIREWALL_BACKEND
            fi
            """.trimIndent()
        } else {
            """
            if command -v nft >/dev/null 2>&1; then
              sudo nft delete table inet mimi_quarantine 2>/dev/null || true
            fi
            if command -v iptables >/dev/null 2>&1; then
              sudo iptables -D INPUT -j MIMI_QUARANTINE 2>/dev/null || true
              sudo iptables -F MIMI_QUARANTINE 2>/dev/null || true
              sudo iptables -X MIMI_QUARANTINE 2>/dev/null || true
            fi
            echo QUARANTINE_LIFTED
            """.trimIndent()
        }
    }

    /**
     * 1-Tap "Red Alert" Node Quarantine / Lift Quarantine (caller MUST gate via BiometricGate!).
     * 1. Disables advertised Headscale subnet/exit routes on [hostname] when quarantining.
     * 2. Applies non-lockout `mimi_quarantine` firewall table over SSH (preserving Tailnet SSH inspection).
     * 3. Updates `fleet_hardware.quarantined`, `fleet_incidents`, and `fleet_audit_log`.
     */
    suspend fun setNodeQuarantine(
        context: Context,
        hostname: String,
        quarantine: Boolean,
    ): ControlResult<String> = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val sshPort = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val node = UniversalNodeController.resolveAnyNode(hostname, accounts)

        var routeNotes = ""
        if (quarantine) {
            val routes = listRoutes(context).data.orEmpty().filter {
                it.enabled && it.nodeName.equals(node.hostname, ignoreCase = true)
            }
            routes.forEach { rt -> setRouteEnabled(context, rt.id, enable = false) }
            if (routes.isNotEmpty()) routeNotes = " • disabled ${routes.size} Headscale route(s)"
        }

        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }
        val fwScript = buildQuarantineFirewallScript(quarantine, sshPort)
        val sshRes = FleetControlPlane.executeCommand(context, node, fwScript, user, pass, key, sshPort)

        runCatching {
            val dao = AppGraph.db.fleetDao()
            val existingHw = dao.getHardware(node.hostname)
            if (existingHw == null) {
                dao.upsertHardware(com.chirasu.mimiai.data.FleetHardwareEntity(hostname = node.hostname, quarantined = quarantine))
            } else {
                dao.setQuarantined(node.hostname, quarantine)
            }
            if (quarantine) {
                dao.insertIncident(
                    com.chirasu.mimiai.data.FleetIncidentEntity(
                        hostname = node.hostname,
                        kind = "NODE_QUARANTINED",
                        severity = "CRITICAL",
                        detail = "Zero-Trust Red Alert quarantine engaged ($routeNotes)",
                    )
                )
            } else {
                dao.resolveIncident(node.hostname, "NODE_QUARANTINED")
            }
        }

        val ok = sshRes.isOnline && (sshRes.stdout.contains("QUARANTINE_") || sshRes.exitCode == 0)
        val summary = if (quarantine) {
            "🚨 Quarantined ${node.hostname} (${node.ip})$routeNotes — lateral egress dropped, Tailnet SSH :$sshPort preserved."
        } else {
            "✅ Lifted quarantine on ${node.hostname} (${node.ip}) — normal mesh traffic restored."
        }
        FleetControlPlane.recordAudit(node.hostname, if (quarantine) "quarantine_engage" else "quarantine_lift", "Zero-Trust Quarantine", if (ok) 0 else 1, summary)
        ControlResult(ok, "Headscale + PQC SSH", summary, summary)
    }

    /** Reads the active Headscale ACL policy file (or REST `/api/v1/policy`) from controller. */
    suspend fun readAclPolicy(context: Context): ControlResult<String> = withContext(Dispatchers.IO) {
        val apiUrl = AppGraph.preferences.headscaleApiUrl.first().trim().trimEnd('/')
        val apiKey = AppGraph.preferences.headscaleApiKey.first().trim()
        if (apiUrl.isNotBlank() && apiKey.isNotBlank()) {
            val rest = runCatching {
                val req = Request.Builder()
                    .url("$apiUrl/api/v1/policy")
                    .header("Authorization", "Bearer $apiKey")
                    .get()
                    .build()
                AppGraph.http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    JSONObject(resp.body?.string().orEmpty()).optString("policy")
                }
            }.getOrNull()
            if (!rest.isNullOrBlank()) return@withContext ControlResult(true, "Headscale REST API", rest, "Loaded ACL policy")
        }

        val cmd = "for f in /etc/headscale/acl.hujson /etc/headscale/acl.json /etc/headscale/policy.hujson; do [ -f \"\$f\" ] && echo \"PATH=\$f\" && sudo cat \"\$f\" && exit 0; done; echo NO_ACL_FILE"
        val ssh = execOnController(context, cmd)
        if (!ssh.first || ssh.second.contains("NO_ACL_FILE")) {
            return@withContext ControlResult(false, "Headscale SSH", message = "No separate ACL policy file configured in /etc/headscale/")
        }
        ControlResult(true, "Headscale SSH", ssh.second, "Loaded ACL policy")
    }

    /**
     * Validates HuJSON/JSON structure, backs up `/etc/headscale/acl.hujson`, reloads Headscale,
     * verifies controller health, and automatically rolls back if Headscale rejects the policy!
     */
    suspend fun applyAclPolicyWithRollback(
        context: Context,
        policyText: String,
    ): ControlResult<String> = withContext(Dispatchers.IO) {
        if (!validateHuJsonSyntax(policyText)) {
            return@withContext ControlResult(false, "Validator", message = "Refused: ACL policy failed HuJSON brace/object validation.")
        }
        val b64 = java.util.Base64.getEncoder().encodeToString(policyText.toByteArray(Charsets.UTF_8))
        val script = """
            TARGET=/etc/headscale/acl.hujson
            [ -f /etc/headscale/acl.json ] && [ ! -f /etc/headscale/acl.hujson ] && TARGET=/etc/headscale/acl.json
            sudo cp -f "${'$'}TARGET" "${'$'}TARGET.mimi_bak" 2>/dev/null || true
            printf '%s' '$b64' | base64 -d | sudo tee "${'$'}TARGET.new" >/dev/null &&
            sudo mv -f "${'$'}TARGET.new" "${'$'}TARGET" &&
            (sudo systemctl reload headscale 2>/dev/null || sudo killall -HUP headscale 2>/dev/null || sudo systemctl restart headscale) &&
            sleep 1 &&
            (sudo headscale nodes list -o json >/dev/null 2>&1 || headscale nodes list -o json >/dev/null 2>&1) || {
              [ -f "${'$'}TARGET.mimi_bak" ] && sudo mv -f "${'$'}TARGET.mimi_bak" "${'$'}TARGET"
              sudo systemctl restart headscale 2>/dev/null || true
              echo ACL_ROLLED_BACK
              exit 1
            }
            echo ACL_APPLIED_VERIFIED
        """.trimIndent()
        val ssh = execOnController(context, script)
        val ok = ssh.first && ssh.second.contains("ACL_APPLIED_VERIFIED")
        val msg = if (ok) "✓ Headscale ACL policy applied & verified healthy"
        else "⚠️ ACL update rejected — dead-man rollback restored previous policy (${ssh.second.take(120)})"
        FleetControlPlane.recordAudit("headscale", "acl_policy_update", "apply acl with rollback", if (ok) 0 else 1, msg)
        ControlResult(ok, "Headscale Safe-Apply", msg, msg)
    }

    /** Pure-Kotlin sanity validator for Headscale HuJSON / JSON ACL policies (unit-testable). */
    fun validateHuJsonSyntax(policyText: String): Boolean {
        val stripped = policyText.lines()
            .map { ln ->
                val idx = ln.indexOf("//")
                if (idx >= 0 && !ln.substring(0, idx).contains("http")) ln.substring(0, idx) else ln
            }
            .joinToString("\n")
            .trim()
        if (!stripped.startsWith("{") || !stripped.endsWith("}")) return false
        var depth = 0
        var inStr = false
        var esc = false
        for (ch in stripped) {
            if (esc) { esc = false; continue }
            if (ch == '\\' && inStr) { esc = true; continue }
            if (ch == '"') { inStr = !inStr; continue }
            if (!inStr) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return !inStr && depth == 0 && (stripped.contains("\"acls\"") || stripped.contains("\"groups\"") || stripped.contains("\"tagOwners\""))
    }

    /** Adds or updates a Split-DNS / Pi-hole / Headscale `extra_records` mapping (`ip` -> `fqdn`). */
    suspend fun upsertSplitDnsRecord(
        context: Context,
        fqdn: String,
        ip: String,
    ): ControlResult<String> = withContext(Dispatchers.IO) {
        val safeFqdn = fqdn.trim().lowercase().replace(Regex("[^a-z0-9.-]"), "")
        val safeIp = ip.trim().replace(Regex("[^0-9a-fA-F:.]"), "")
        if (safeFqdn.isBlank() || safeIp.isBlank()) {
            return@withContext ControlResult(false, "Input", message = "Valid FQDN and IP required")
        }
        val script = """
            if [ -d /etc/pihole ]; then
              sudo touch /etc/pihole/custom.list
              sudo sed -i "/[[:space:]]${'$'}safeFqdn${'$'}/d" /etc/pihole/custom.list 2>/dev/null || true
              echo "$safeIp $safeFqdn" | sudo tee -a /etc/pihole/custom.list >/dev/null
              (pihole restartdns >/dev/null 2>&1 || sudo systemctl reload pihole-FTL 2>/dev/null || true)
              echo DNS_PIHOLE_UPDATED
            else
              sudo mkdir -p /etc/headscale
              python3 -c "import json,os; p='/etc/headscale/extra_records.json'; d=json.load(open(p)) if os.path.exists(p) else []; d=[x for x in d if x.get('name')!='$safeFqdn']+ [{'name':'$safeFqdn','type':'A','value':'$safeIp'}]; json.dump(d,open(p,'w'),indent=2)" &&
              echo DNS_HEADSCALE_EXTRA_UPDATED
            fi
        """.trimIndent()
        val ssh = execOnController(context, script)
        FleetControlPlane.recordAudit("headscale", "split_dns_upsert", "$safeFqdn -> $safeIp", if (ssh.first) 0 else 1, ssh.second.take(100))
        ControlResult(ssh.first, "Split-DNS", ssh.second, if (ssh.first) "✓ Mapped $safeFqdn → $safeIp" else ssh.second)
    }

    /**
     * Generates a Zero-Touch PQC Bootstrap One-Liner for onboarding a new Linux machine into CHIRASU:
     * 1. Mints a fresh 1h Headscale single-use pre-auth key
     * 2. Embeds Mimi's PQC-sealed Ed25519 public key
     * 3. Configures OpenSSH hybrid post-quantum KEX (`mlkem768x25519-sha256,sntrup761x25519-sha512`)
     */
    suspend fun generateZeroTouchBootstrap(
        context: Context,
        loginServerOverride: String = "",
        user: String = "default",
    ): ControlResult<ZeroTouchBootstrapBundle> = withContext(Dispatchers.IO) {
        val keyRes = createPreAuthKey(context, user = user, expiration = "1h")
        val authKey = keyRes.data?.lines()?.lastOrNull { it.trim().length >= 20 }?.trim()
            ?: return@withContext ControlResult(false, keyRes.source, message = "Failed to mint pre-auth key: ${keyRes.message}")

        val loginUrl = loginServerOverride.trim().ifBlank {
            AppGraph.preferences.headscaleApiUrl.first().trim().ifBlank { "https://zenith.chirasu.online" }
        }
        val sshPub = FleetKeyManager.getOrGenerateKeyPair(context).publicKey.trim()
        val oneLiner = buildZeroTouchBootstrapScript(loginUrl, authKey, sshPub)
        ControlResult(
            ok = true,
            source = keyRes.source,
            data = ZeroTouchBootstrapBundle(authKey, loginUrl, sshPub, oneLiner),
            message = "Zero-Touch PQC Bootstrap ready (key expires in 1h)",
        )
    }

    /** Pure-Kotlin builder for the idempotent Zero-Touch CHIRASU onboarding script (unit-testable). */
    fun buildZeroTouchBootstrapScript(
        loginServerUrl: String,
        preAuthKey: String,
        mimiSshPubKey: String,
    ): String {
        val cleanLogin = loginServerUrl.trim().replace("'", "")
        val cleanAuth = preAuthKey.trim().replace("'", "")
        val cleanPub = mimiSshPubKey.trim().replace("'", "")
        return buildString {
            append("sh -c 'set -e; ")
            append("command -v tailscale >/dev/null 2>&1 || curl -fsSL https://tailscale.com/install.sh | sh; ")
            append("sudo systemctl enable --now tailscaled 2>/dev/null || true; ")
            append("sudo tailscale up --login-server=\"$cleanLogin\" --authkey=\"$cleanAuth\" --accept-routes; ")
            append("umask 077; mkdir -p ~/.ssh && touch ~/.ssh/authorized_keys; ")
            append("grep -qF \"$cleanPub\" ~/.ssh/authorized_keys || echo \"$cleanPub\" >> ~/.ssh/authorized_keys; ")
            append("if [ -d /etc/ssh/sshd_config.d ]; then ")
            append("echo \"KexAlgorithms mlkem768x25519-sha256,sntrup761x25519-sha512,sntrup761x25519-sha512@openssh.com,curve25519-sha256\" | sudo tee /etc/ssh/sshd_config.d/90-chirasu-pqc.conf >/dev/null; ")
            append("sudo systemctl reload sshd 2>/dev/null || sudo systemctl reload ssh 2>/dev/null || true; ")
            append("fi; echo CHIRASU_NODE_ONBOARDED'")
        }
    }

    private suspend fun execOnController(context: Context, command: String): Pair<Boolean, String> {
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

        var lastErr = "No Headscale controller (${CONTROLLER_HOSTS.joinToString()}) reachable."
        for (host in CONTROLLER_HOSTS) {
            val node = FleetRegistry.byHostname(host) ?: continue
            val user = accounts[host]?.takeIf { it.isNotBlank() } ?: node.defaultUser
            val pass = FleetControlPlane.resolveSudoPassword(host, fallbackPass)
            val res = FleetControlPlane.executeCommand(
                context = context,
                node = node,
                command = command,
                username = user,
                password = pass,
                privateKey = key,
                port = port,
            )
            if (res.isOnline && res.exitCode == 0 && res.stdout.isNotBlank()) {
                return true to res.stdout.trim()
            }
            lastErr = "${node.hostname}: ${res.error ?: res.stderr.ifBlank { "exit ${res.exitCode}" }}"
        }
        return false to lastErr
    }

    /** Pure-Kotlin parser for both Headscale CLI JSON arrays and REST `{"routes":[...]}` payloads. */
    fun parseRoutesJson(raw: String): List<HeadscaleRoute> {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return emptyList()
        val array = runCatching {
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("routes") ?: JSONArray()
        }.getOrNull() ?: return emptyList()

        return buildList {
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { o.optLong("id", -1L).takeIf { it >= 0 }?.toString().orEmpty() }
                val nodeObj = o.optJSONObject("node") ?: o.optJSONObject("machine")
                val nodeName = nodeObj?.optString("given_name").orEmpty()
                    .ifBlank { nodeObj?.optString("givenName").orEmpty() }
                    .ifBlank { nodeObj?.optString("name").orEmpty() }
                    .ifBlank { "node" }
                val prefix = o.optString("prefix").trim()
                if (prefix.isBlank()) continue
                add(
                    HeadscaleRoute(
                        id = id,
                        nodeName = nodeName,
                        prefix = prefix,
                        advertised = o.optBoolean("advertised", true),
                        enabled = o.optBoolean("enabled", false),
                        isPrimary = o.optBoolean("is_primary", o.optBoolean("isPrimary", false)),
                    )
                )
            }
        }
    }

    /** Pure-Kotlin parser for both Headscale CLI node arrays and REST `{"nodes":[...]}` payloads. */
    fun parseNodesJson(raw: String): List<HeadscaleNodeSummary> {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return emptyList()
        val array = runCatching {
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("nodes") ?: JSONArray()
        }.getOrNull() ?: return emptyList()

        return buildList {
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { o.optLong("id", -1L).takeIf { it >= 0 }?.toString().orEmpty() }
                val name = o.optString("given_name").ifBlank { o.optString("givenName") }.ifBlank { o.optString("name") }
                if (name.isBlank()) continue
                val ipArr = o.optJSONArray("ip_addresses") ?: o.optJSONArray("ipAddresses") ?: JSONArray()
                val ips = (0 until ipArr.length()).mapNotNull { ipArr.optString(it).takeIf(String::isNotBlank) }
                val userObj = o.optJSONObject("user")
                val user = userObj?.optString("name").orEmpty()
                add(
                    HeadscaleNodeSummary(
                        id = id,
                        name = name,
                        ips = ips,
                        online = o.optBoolean("online", false),
                        user = user,
                    )
                )
            }
        }
    }
}
