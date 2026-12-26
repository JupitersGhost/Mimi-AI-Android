package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A single read-only diagnostic step executed during an autonomous troubleshooting run. */
data class InvestigationStep(
    val index: Int,
    val label: String,
    val stdout: String,
    val stderr: String = "",
    val exitCode: Int = 0,
    val sudoRequired: Boolean = false,
)

/** Optional one-tap remediation offered to the user behind a confirmation gate (never auto-run). */
data class SuggestedFix(
    val label: String,
    val command: String,
)

/** Full result of a bounded (max 3-step) hybrid read-only investigation on [node]. */
data class InvestigationResult(
    val node: FleetNode,
    val serviceHint: String,
    val osName: String,
    val steps: List<InvestigationStep>,
    val sudoRequired: Boolean,
    val suggestedFix: SuggestedFix? = null,
    val serviceNotInstalled: Boolean = false,
    val kex: String = "",
    val pqcTier: String = "",
    val serverVersion: String = "",
    val port: Int = 22,
    val sshUser: String = node.defaultUser,
    val durationMs: Long = 0L,
    val authRequired: Boolean = false,
    val hostKeyChanged: Boolean = false,
    val isOnline: Boolean = true,
    val error: String? = null,
) {
    fun formattedTrace(): String = buildString {
        steps.forEachIndexed { idx, s ->
            if (idx > 0) append("\n\n")
            append("═══ STEP ${s.index}: ${s.label.uppercase()} ═══\n")
            if (s.stdout.isNotBlank()) append(s.stdout.trim())
            if (s.stderr.isNotBlank()) {
                if (s.stdout.isNotBlank()) append("\n")
                append("[stderr] ").append(s.stderr.trim())
            }
        }
    }

    fun buildSummary(): String {
        if (error != null) return error
        val sudoNote = if (sudoRequired) " • Sudo needed for full details" else ""
        val fixNote = suggestedFix?.let { " • Fix ready: ${it.label}" }.orEmpty()
        return when {
            serviceNotInstalled && serviceHint.isNotBlank() ->
                "$osName: `$serviceHint` not detected on ${node.hostname} (${steps.size} step${if (steps.size == 1) "" else "s"})$sudoNote"
            serviceHint.isNotBlank() ->
                "$osName: Investigated `$serviceHint` (${steps.size} steps)$fixNote$sudoNote"
            else ->
                "$osName: Autonomous triage complete (${steps.size} steps)$fixNote$sudoNote"
        }
    }
}

/**
 * Hybrid Autonomous Read-Only Troubleshooting Engine (max 3 steps).
 *
 * - **Step 1 (Discovery)**: Cross-distro discovery for a named service/workload (systemd, runit,
 *   Docker/Podman, processes, listening ports) or general anomaly baseline. Never assumes a
 *   service from character lore is actually installed—explicitly detects `NOT_FOUND_ON_HOST`.
 * - **Step 2 (Adaptive Follow-Up)**:
 *   - Deterministic fast path (0 LLM calls): automatically pulls unit/container logs, health/HTTP
 *     endpoint probes, and kernel OOM/error traces based on Step 1 findings.
 *   - Optional LLM planner fallback: if Step 1 is ambiguous on an open-ended question, requests
 *     one read-only follow-up command validated against a strict read-only allowlist.
 * - **Step 3 (Suggested Fix)**: Surfaces a safe one-tap gated remediation if a failed unit or
 *   stopped/restarting container is confirmed (never mutates state automatically).
 */
object FleetTroubleshooter {

    private val KNOWN_SERVICES = setOf(
        "keycloak", "headscale", "tailscaled", "tailscale", "ollama", "llama-server", "llama",
        "searxng", "docker", "podman", "nginx", "caddy", "traefik", "haproxy", "apache2", "httpd",
        "postgresql", "postgres", "mariadb", "mysql", "redis", "valkey", "mongodb", "sqlite",
        "sshd", "ssh", "wireguard", "wg-quick", "unbound", "coredns", "pihole", "adguard",
        "grafana", "prometheus", "loki", "node_exporter", "vaultwarden", "bitwarden",
        "gitea", "forgejo", "gitlab", "jenkins", "woodpecker", "runner",
        "jellyfin", "plex", "navidrome", "immich", "nextcloud", "syncthing", "minio",
        "postfix", "dovecot", "stalwart", "mailcow", "mosquitto", "homeassistant", "openwebui",
        "crowdsec", "fail2ban", "nftables", "ufw", "firewalld",
    )

    private val SERVICE_STOPWORDS = setOf(
        "the", "my", "this", "that", "its", "her", "his", "their", "our", "all", "any",
        "node", "nodes", "host", "hosts", "server", "servers", "machine", "machines", "box",
        "system", "device", "network", "fleet", "constellation", "tailnet", "exit", "status",
        "health", "check", "instance", "service", "daemon", "container", "process", "logs",
        "cpu", "ram", "memory", "disk", "storage", "temps", "gpu", "ports", "updates", "pqc",
        "mimi", "himari", "shiori", "kagura", "frita", "mirai", "astrae", "mitsu", "aoi", "kokoro",
        "rena", "mashu", "yomi", "karin", "kikku", "akari", "alta", "aru", "hibiki", "mikan",
        "rika", "hayane", "shizune", "goro", "kaede", "kasumi", "maya", "ayatoki", "sayuri",
        "astore", "yume", "cipher", "echo", "aura",
    )

    private val READ_ONLY_PREFIXES = listOf(
        "systemctl status ",
        "systemctl list-units",
        "systemctl --failed",
        "journalctl ",
        "sv status ",
        "docker ps",
        "docker logs ",
        "docker inspect ",
        "docker stats --no-stream",
        "podman ps",
        "podman logs ",
        "podman inspect ",
        "ss ",
        "ip ",
        "tailscale status",
        "ps ",
        "pgrep ",
        "free ",
        "df ",
        "lsblk",
        "uptime",
        "dmesg ",
        "sensors",
        "nvidia-smi",
        "curl -s",
        "curl -I",
        "curl -k",
        "cat /proc/",
        "cat /sys/",
        "cat /etc/os-release",
        "findmnt",
        "rpm-ostree status",
        "ls ",
        "head ",
        "tail ",
        "who",
    )

    private val SHELL_METACHAR_BLOCK = Regex("[;&|`\$<>\\n\\r]|\\$\\(|\\b(rm|mv|cp|chmod|chown|kill|pkill|reboot|shutdown|poweroff|dd|mkfs|tee|apt|dnf|pacman|xbps-install|usermod|passwd|visudo)\\b|(?i)-X\\s+(POST|PUT|DELETE|PATCH)|(?i)\\b(restart|stop|start|reload|enable|disable|prune|exec|run)\\b")

    /** Returns true if [token] is a recognized daemon/workload name (e.g. `keycloak`, `ollama`, `headscale`). */
    fun isKnownService(token: String): Boolean =
        FleetInspector.sanitizeTargetArg(token).lowercase() in KNOWN_SERVICES

    /**
     * Extracts all known service hints in order of mention (e.g. `"Keycloak and Headscale"` ->
     * `["keycloak", "headscale"]`) so multi-resident relays can pair each service with its target.
     */
    fun extractAllServiceHints(query: String): List<String> {
        val lower = query.lowercase()
        val hits = mutableListOf<Pair<Int, String>>()
        KNOWN_SERVICES.sortedByDescending { it.length }.forEach { svc ->
            Regex("(?<![a-z0-9_-])${Regex.escape(svc)}(?![a-z0-9_-])").find(lower)?.let { m ->
                // Avoid sub-matches overlapping an already-matched longer service name
                if (hits.none { (pos, existing) -> m.range.first in pos until (pos + existing.length) }) {
                    hits += m.range.first to svc
                }
            }
        }
        return hits.sortedBy { it.first }.map { it.second }.distinct()
    }

    /**
     * Extracts a clean service/workload hint (e.g. `"keycloak"`, `"headscale"`, `"ollama"`) from
     * a natural-language query, or `""` for general host diagnostics.
     */
    fun extractServiceHint(query: String): String {
        extractAllServiceHints(query).firstOrNull()?.let { return it }

        // 2. Pattern: "check (on) (the) <svc> (instance|service|daemon|container|server|app|bot|stack)"
        Regex("(?i)\\b(?:check(?:\\s+on)?|inspect|verify|diagnose|audit|test|how(?:'s| is))\\s+(?:the\\s+)?([a-zA-Z][a-zA-Z0-9._-]{1,31})\\s+(?:instance|service|daemon|container|server|process|app|bot|stack|endpoint|cluster|health|strength|status)\\b")
            .find(query)?.groupValues?.getOrNull(1)?.let { cand ->
                val clean = FleetInspector.sanitizeTargetArg(cand).lowercase()
                if (clean.length >= 2 && clean !in SERVICE_STOPWORDS) return clean
            }

        // 3. Pattern: "<svc> instance" / "<svc> service" / "<svc> container"
        Regex("(?i)\\b([a-zA-Z][a-zA-Z0-9._-]{2,31})\\s+(?:instance|service|daemon|container)\\b")
            .find(query)?.groupValues?.getOrNull(1)?.let { cand ->
                val clean = FleetInspector.sanitizeTargetArg(cand).lowercase()
                if (clean.length >= 2 && clean !in SERVICE_STOPWORDS) return clean
            }

        return ""
    }

    /**
     * Validates that an LLM-suggested follow-up command is strictly read-only, single-command,
     * free of shell metacharacters/redirections, and allowed by [FleetCommandGuard].
     */
    fun isSafeReadOnlyCommand(raw: String): Boolean {
        val cmd = raw.trim().removeSurrounding("`").trim()
        if (cmd.isBlank() || cmd.length > 180) return false
        if (FleetCommandGuard.checkBlocked(cmd) != null) return false
        if (SHELL_METACHAR_BLOCK.containsMatchIn(cmd)) return false
        return READ_ONLY_PREFIXES.any { prefix -> cmd.startsWith(prefix, ignoreCase = false) || cmd == prefix.trim() }
    }

    /** Builds the cross-distro Step 1 discovery script for [serviceHint] (or general anomaly triage). */
    fun buildDiscoveryScript(serviceHint: String, hasPassword: Boolean): String {
        val safeSvc = FleetInspector.sanitizeTargetArg(serviceHint)
        if (safeSvc.isBlank()) {
            return FleetInspector.buildScript(InspectCategory.TRIAGE, hasPassword = hasPassword)
        }
        val sudoHelper = """
            HAS_PASS=${if (hasPassword) "1" else "0"}
            _MPW=""
            if [ "${'$'}HAS_PASS" = "1" ]; then IFS= read -r _MPW || true; fi
            NEED_SUDO=0
            can_elevate() {
                [ "${'$'}(id -u)" -eq 0 ] && return 0
                command -v sudo >/dev/null 2>&1 && sudo -n true 2>/dev/null && return 0
                [ -n "${'$'}_MPW" ] && command -v sudo >/dev/null 2>&1 && return 0
                return 1
            }
            elevate() {
                if [ "${'$'}(id -u)" -eq 0 ]; then "${'$'}@";
                elif command -v sudo >/dev/null 2>&1 && sudo -n true 2>/dev/null; then sudo -n "${'$'}@";
                elif [ -n "${'$'}_MPW" ] && command -v sudo >/dev/null 2>&1; then
                    if printf '%s\n' "${'$'}_MPW" | sudo -S -p '' -v 2>/dev/null; then
                        printf '%s\n' "${'$'}_MPW" | sudo -S -p '' "${'$'}@"
                    else
                        _MPW=""
                        NEED_SUDO=1
                        echo "sudo: incorrect password for ${'$'}(whoami)" >&2
                        return 126
                    fi
                elif command -v doas >/dev/null 2>&1; then doas "${'$'}@";
                else NEED_SUDO=1; return 126; fi
            }
            cat /etc/os-release 2>/dev/null | grep -E '^(PRETTY_NAME|NAME|ID)=' | head -n 3
            echo '${FleetInspector.DIVIDER}'
            FOUND_ANY=0
            echo "--- HOST BASELINE ---"
            (uptime -p 2>/dev/null || uptime 2>/dev/null); free -h 2>/dev/null | head -n 2; df -h / 2>/dev/null | tail -n 1
            echo "--- SYSTEMD MATCH ($safeSvc) ---"
            if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
                U=${'$'}(systemctl list-units --all --no-legend --no-pager "*$safeSvc*" 2>/dev/null | head -n 10)
                if [ -n "${'$'}U" ]; then
                    echo "${'$'}U"
                    FIRST_UNIT=${'$'}(echo "${'$'}U" | sed 's/^[[:space:]]*●[[:space:]]*//' | awk '{print ${'$'}1}' | head -n 1)
                    echo "MATCH_UNIT=${'$'}FIRST_UNIT"
                    FOUND_ANY=1
                else
                    UF=${'$'}(systemctl list-unit-files --no-legend --no-pager "*$safeSvc*" 2>/dev/null | head -n 6)
                    if [ -n "${'$'}UF" ]; then
                        echo "${'$'}UF"
                        echo "MATCH_UNIT=${'$'}(echo "${'$'}UF" | awk '{print ${'$'}1}' | head -n 1)"
                        FOUND_ANY=1
                    else
                        echo "No matching systemd units"
                    fi
                fi
            fi
            echo "--- RUNIT MATCH ($safeSvc) ---"
            if [ -d /var/service ] && command -v sv >/dev/null 2>&1; then
                RM=${'$'}(ls -1 /var/service 2>/dev/null | grep -i "$safeSvc" | head -n 5)
                if [ -n "${'$'}RM" ]; then
                    FOUND_ANY=1
                    FIRST_SV=${'$'}(echo "${'$'}RM" | head -n 1)
                    echo "MATCH_RUNIT=${'$'}FIRST_SV"
                    OUT=${'$'}(sv status /var/service/"${'$'}FIRST_SV" 2>&1 || true)
                    if echo "${'$'}OUT" | grep -qiE 'permission denied|unable to open'; then
                        if can_elevate; then elevate sv status /var/service/"${'$'}FIRST_SV" 2>&1 || true
                        else echo "${'$'}OUT"; NEED_SUDO=1; fi
                    else
                        echo "${'$'}OUT"
                    fi
                else
                    echo "No matching runit services"
                fi
            fi
            echo "--- CONTAINER MATCH ($safeSvc) ---"
            for RT in docker podman; do
                command -v "${'$'}RT" >/dev/null 2>&1 || continue
                COUT=${'$'}("${'$'}RT" ps -a --format '{{.Names}}|{{.Status}}|{{.Ports}}|{{.Image}}' 2>&1)
                CRC=${'$'}?
                if [ "${'$'}CRC" -ne 0 ] && echo "${'$'}COUT" | grep -qiE 'permission denied|connect: permission'; then
                    if can_elevate; then
                        COUT=${'$'}(elevate "${'$'}RT" ps -a --format '{{.Names}}|{{.Status}}|{{.Ports}}|{{.Image}}' 2>&1)
                    else
                        echo "${'$'}RT requires sudo"; NEED_SUDO=1; COUT=""
                    fi
                fi
                CM=${'$'}(echo "${'$'}COUT" | grep -i "$safeSvc" | head -n 8)
                if [ -n "${'$'}CM" ]; then
                    echo "${'$'}RT: ${'$'}CM"
                    echo "MATCH_CONTAINER=${'$'}RT:${'$'}(echo "${'$'}CM" | head -n 1 | cut -d'|' -f1)"
                    FOUND_ANY=1
                fi
            done
            echo "--- PROCESS & PORT MATCH ($safeSvc) ---"
            PM=${'$'}(pgrep -afi "$safeSvc" 2>/dev/null | awk -v p="${'$'}${'$'}" -v pp="${'$'}PPID" '${'$'}1 != p && ${'$'}1 != pp' | grep -vE 'pgrep|MATCH_|FOUND_ANY|NOT_FOUND_ON_HOST|SYSTEMD MATCH|CONTAINER MATCH' | head -n 8)
            if [ -n "${'$'}PM" ]; then
                echo "${'$'}PM"
                FOUND_ANY=1
            else
                echo "No matching processes"
            fi
            if command -v ss >/dev/null 2>&1; then
                PORT_FILTER="$safeSvc"
                case "${'$'}(echo "$safeSvc" | tr 'A-Z' 'a-z')" in
                    keycloak) PORT_FILTER="$safeSvc|:8080\\b|:8443\\b|:9000\\b" ;;
                    headscale) PORT_FILTER="$safeSvc|:8080\\b|:8443\\b|:50443\\b" ;;
                    ollama) PORT_FILTER="$safeSvc|:11434\\b" ;;
                    searxng) PORT_FILTER="$safeSvc|:8888\\b" ;;
                    llama*) PORT_FILTER="$safeSvc|:8080\\b|:8081\\b|:11434\\b" ;;
                esac
                if can_elevate; then
                    SM=${'$'}(elevate ss -tulpn 2>/dev/null | grep -iE "${'$'}PORT_FILTER" | head -n 10)
                else
                    SM=${'$'}(ss -tulp 2>/dev/null | grep -iE "${'$'}PORT_FILTER" | head -n 10)
                fi
                [ -n "${'$'}SM" ] && echo "${'$'}SM"
            fi
            if [ "${'$'}FOUND_ANY" -eq 0 ]; then
                echo "NOT_FOUND_ON_HOST=$safeSvc"
                echo "--- ACTUALLY RUNNING SERVICES ---"
                if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
                    systemctl list-units --type=service --state=running --no-legend --no-pager 2>/dev/null | awk '{print ${'$'}1}' | head -n 18
                elif [ -d /var/service ]; then
                    ls -1 /var/service 2>/dev/null | head -n 18
                fi
            fi
            unset _MPW 2>/dev/null || true
            if [ "${'$'}NEED_SUDO" -eq 1 ]; then echo "${FleetInspector.SUDO_SENTINEL}"; fi
        """.trimIndent()
        return sudoHelper
    }

    /**
     * Deterministically selects a read-only Step 2 deep-dive script based on Step 1 discovery output.
     * Returns `(stepLabel, script)` or `null` if no follow-up is needed (e.g. service not installed).
     */
    fun planDeterministicFollowUp(
        serviceHint: String,
        step1Body: String,
        hasPassword: Boolean,
    ): Pair<String, String>? {
        if (step1Body.contains("NOT_FOUND_ON_HOST=")) return null

        val matchUnit = Regex("^MATCH_UNIT=([a-zA-Z0-9_.@-]+)", RegexOption.MULTILINE)
            .find(step1Body)?.groupValues?.getOrNull(1)?.let(FleetInspector::sanitizeTargetArg).orEmpty()
        val matchContainer = Regex("^MATCH_CONTAINER=(docker|podman):([a-zA-Z0-9_.@-]+)", RegexOption.MULTILINE)
            .find(step1Body)
        val matchRunit = Regex("^MATCH_RUNIT=([a-zA-Z0-9_.@-]+)", RegexOption.MULTILINE)
            .find(step1Body)?.groupValues?.getOrNull(1)?.let(FleetInspector::sanitizeTargetArg).orEmpty()

        // Extract first listening port ONLY from container match or process/port lines (never host baseline)
        val portSearchArea = step1Body.lines()
            .filter { line ->
                line.contains("->") || line.startsWith("docker:") || line.startsWith("podman:") ||
                    line.contains("LISTEN", ignoreCase = true) || line.contains(serviceHint, ignoreCase = true)
            }
            .joinToString("\n")
        val portMatch = Regex("(?:0\\.0\\.0\\.0|127\\.0\\.0\\.1|\\[::\\]|\\*):([0-9]{2,5})\\b")
            .find(portSearchArea)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in 80..65535 && it != 22 }

        val sudoPrelude = """
            HAS_PASS=${if (hasPassword) "1" else "0"}
            _MPW=""
            if [ "${'$'}HAS_PASS" = "1" ]; then IFS= read -r _MPW || true; fi
            NEED_SUDO=0
            can_elevate() {
                [ "${'$'}(id -u)" -eq 0 ] && return 0
                command -v sudo >/dev/null 2>&1 && sudo -n true 2>/dev/null && return 0
                [ -n "${'$'}_MPW" ] && command -v sudo >/dev/null 2>&1 && return 0
                return 1
            }
            elevate() {
                if [ "${'$'}(id -u)" -eq 0 ]; then "${'$'}@";
                elif command -v sudo >/dev/null 2>&1 && sudo -n true 2>/dev/null; then sudo -n "${'$'}@";
                elif [ -n "${'$'}_MPW" ] && command -v sudo >/dev/null 2>&1; then
                    if printf '%s\n' "${'$'}_MPW" | sudo -S -p '' -v 2>/dev/null; then
                        printf '%s\n' "${'$'}_MPW" | sudo -S -p '' "${'$'}@"
                    else
                        _MPW=""; NEED_SUDO=1; echo "sudo: incorrect password for ${'$'}(whoami)" >&2; return 126
                    fi
                elif command -v doas >/dev/null 2>&1; then doas "${'$'}@";
                else NEED_SUDO=1; return 126; fi
            }
        """.trimIndent()

        val httpProbe = if (portMatch != null) {
            val isKeycloak = serviceHint.equals("keycloak", true)
            val probePaths = if (isKeycloak) "/health/ready /realms/master/.well-known/openid-configuration /" else "/"
            """
            echo "--- LOCAL ENDPOINT PROBE (port $portMatch) ---"
            if command -v curl >/dev/null 2>&1; then
                for SCHEME in https http; do
                    for P in $probePaths; do
                        CODE=${'$'}(curl -sk -o /dev/null -w '%{http_code}' --max-time 3 "${'$'}SCHEME://127.0.0.1:$portMatch${'$'}P" 2>/dev/null || echo "000")
                        if [ "${'$'}CODE" != "000" ]; then
                            echo "${'$'}SCHEME://127.0.0.1:$portMatch${'$'}P -> HTTP ${'$'}CODE"
                            break 2
                        fi
                    done
                done
            fi
            """.trimIndent()
        } else ""

        if (matchContainer != null) {
            val rt = matchContainer.groupValues[1]
            val cname = FleetInspector.sanitizeTargetArg(matchContainer.groupValues[2])
            val script = """
                $sudoPrelude
                echo "--- CONTAINER HEALTH ($rt: $cname) ---"
                run_rt() {
                    OUT=${'$'}("$rt" "${'$'}@" 2>&1)
                    if [ "${'$'}?" -ne 0 ] && echo "${'$'}OUT" | grep -qiE 'permission denied|connect: permission'; then
                        if can_elevate; then elevate "$rt" "${'$'}@" 2>&1; else echo "${'$'}OUT"; NEED_SUDO=1; fi
                    else
                        echo "${'$'}OUT"
                    fi
                }
                run_rt inspect --format 'Status={{.State.Status}} Restarts={{.RestartCount}} OOMKilled={{.State.OOMKilled}} Health={{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}} Started={{.State.StartedAt}}' "$cname"
                echo "--- RECENT LOGS ($cname) ---"
                run_rt logs --tail 28 "$cname" | tail -n 28
                $httpProbe
                unset _MPW 2>/dev/null || true
                if [ "${'$'}NEED_SUDO" -eq 1 ]; then echo "${FleetInspector.SUDO_SENTINEL}"; fi
            """.trimIndent()
            return "Container Health & Logs ($cname)" to script
        }

        if (matchUnit.isNotBlank()) {
            val script = """
                $sudoPrelude
                echo "--- UNIT STATUS ($matchUnit) ---"
                systemctl status "$matchUnit" --no-pager -n 0 2>&1 | head -n 18
                echo "--- RECENT JOURNAL ($matchUnit) ---"
                J=${'$'}(journalctl -u "$matchUnit" -n 28 --no-pager 2>&1)
                if echo "${'$'}J" | grep -qiE 'not seeing messages|permission denied|no journal files'; then
                    if can_elevate; then elevate journalctl -u "$matchUnit" -n 28 --no-pager 2>&1 | tail -n 28
                    else echo "${'$'}J"; NEED_SUDO=1; fi
                else
                    echo "${'$'}J" | tail -n 28
                fi
                $httpProbe
                unset _MPW 2>/dev/null || true
                if [ "${'$'}NEED_SUDO" -eq 1 ]; then echo "${FleetInspector.SUDO_SENTINEL}"; fi
            """.trimIndent()
            return "Service Status & Journal ($matchUnit)" to script
        }

        if (matchRunit.isNotBlank()) {
            val script = """
                $sudoPrelude
                echo "--- RUNIT LOGS ($matchRunit) ---"
                if [ -f "/var/log/socklog/$matchRunit/current" ]; then
                    if can_elevate; then elevate tail -n 28 "/var/log/socklog/$matchRunit/current" 2>&1
                    else tail -n 28 "/var/log/socklog/$matchRunit/current" 2>&1 || NEED_SUDO=1; fi
                else
                    echo "No /var/log/socklog/$matchRunit/current found"
                fi
                $httpProbe
                unset _MPW 2>/dev/null || true
                if [ "${'$'}NEED_SUDO" -eq 1 ]; then echo "${FleetInspector.SUDO_SENTINEL}"; fi
            """.trimIndent()
            return "Runit Logs & Probe ($matchRunit)" to script
        }

        // General triage follow-up: if Step 1 reported a failed systemd unit, pull its logs!
        val failedUnit = Regex("^\\s*●?\\s*([a-zA-Z0-9_.@-]+\\.service)\\s+loaded\\s+failed", RegexOption.MULTILINE)
            .find(step1Body)?.groupValues?.getOrNull(1)?.let(FleetInspector::sanitizeTargetArg).orEmpty()
        if (failedUnit.isNotBlank()) {
            val script = """
                $sudoPrelude
                echo "--- FAILED UNIT LOGS ($failedUnit) ---"
                systemctl status "$failedUnit" --no-pager -n 10 2>&1 | head -n 22
                J=${'$'}(journalctl -u "$failedUnit" -n 22 --no-pager 2>&1)
                if echo "${'$'}J" | grep -qiE 'not seeing messages|permission denied|no journal files'; then
                    if can_elevate; then elevate journalctl -u "$failedUnit" -n 22 --no-pager 2>&1 | tail -n 22
                    else echo "${'$'}J"; NEED_SUDO=1; fi
                else
                    echo "${'$'}J" | tail -n 22
                fi
                unset _MPW 2>/dev/null || true
                if [ "${'$'}NEED_SUDO" -eq 1 ]; then echo "${FleetInspector.SUDO_SENTINEL}"; fi
            """.trimIndent()
            return "Failed Unit Diagnostics ($failedUnit)" to script
        }

        return null
    }

    /** Detects if Step 1 + Step 2 evidence warrants a safe one-tap user-confirmed remediation. */
    fun detectSuggestedFix(combinedOutput: String): SuggestedFix? {
        // 1. Failed or inactive matched systemd unit
        val failedUnit = Regex("^\\s*●?\\s*([a-zA-Z0-9_.@-]+\\.service)\\s+loaded\\s+(?:failed|inactive)", RegexOption.MULTILINE)
            .find(combinedOutput)?.groupValues?.getOrNull(1)?.let(FleetInspector::sanitizeTargetArg)
        if (!failedUnit.isNullOrBlank()) {
            return SuggestedFix("Restart $failedUnit", "sudo systemctl restart $failedUnit")
        }
        // 2. Exited or restarting container
        val containerMatch = Regex("MATCH_CONTAINER=(docker|podman):([a-zA-Z0-9_.@-]+)").find(combinedOutput)
        if (containerMatch != null) {
            val rt = containerMatch.groupValues[1]
            val cname = FleetInspector.sanitizeTargetArg(containerMatch.groupValues[2])
            if (cname.isNotBlank() && Regex("(?i)(Status=(?:exited|dead|restarting)|\\bExited\\s*\\(|\\bRestarting\\b)").containsMatchIn(combinedOutput)) {
                return SuggestedFix("Restart container $cname", "$rt restart $cname")
            }
        }
        // 3. Down runit service
        val downRunit = Regex("^down:\\s*(?:/var/service/)?([a-zA-Z0-9_.@-]+):", RegexOption.MULTILINE)
            .find(combinedOutput)?.groupValues?.getOrNull(1)?.let(FleetInspector::sanitizeTargetArg)
        if (!downRunit.isNullOrBlank()) {
            return SuggestedFix("Restart runit $downRunit", "sudo sv restart $downRunit")
        }
        return null
    }

    /**
     * Executes a bounded (up to 3-step) read-only hybrid investigation on [node] over a pooled SSH session.
     *
     * @param llmPlanner Optional lightweight LLM callback invoked ONLY if Step 1 was open-ended
     *   and deterministic rules didn't produce a Step 2 follow-up. Must return a single read-only
     *   shell command or `"DONE"`.
     */
    suspend fun investigate(
        context: Context?,
        node: FleetNode,
        userQuestion: String,
        serviceHint: String = extractServiceHint(userQuestion),
        username: String? = null,
        password: String? = null,
        privateKey: String? = null,
        port: Int = 22,
        grantOverseer: Boolean = true,
        onStepProgress: (suspend (stepNum: Int, label: String) -> Unit)? = null,
        llmPlanner: (suspend (step1Output: String) -> String?)? = null,
    ): InvestigationResult = withContext(Dispatchers.IO) {
        val cleanSvc = FleetInspector.sanitizeTargetArg(serviceHint)
        if (!TailnetGuard.isTailnetHost(node.ip)) {
            return@withContext InvestigationResult(
                node = node,
                serviceHint = cleanSvc,
                osName = node.os,
                steps = emptyList(),
                sudoRequired = false,
                isOnline = false,
                error = "Security Policy Violation: ${node.ip} is outside Tailscale CGNAT"
            )
        }

        val started = System.currentTimeMillis()
        if (!FleetSsh.tcpReachable(node.ip, port, timeoutMs = 6_000)) {
            return@withContext InvestigationResult(
                node = node,
                serviceHint = cleanSvc,
                osName = node.os,
                steps = emptyList(),
                sudoRequired = false,
                isOnline = false,
                port = port,
                durationMs = System.currentTimeMillis() - started,
                error = "Host unreachable on Tailnet (port $port timed out)"
            )
        }

        val user = username?.trim()?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val hasPass = !password.isNullOrBlank()
        val steps = mutableListOf<InvestigationStep>()
        var anySudoNeeded = false
        var osName = node.os
        var crypto = SshCryptoInfo()

        try {
            val step1Label = if (cleanSvc.isNotBlank()) "Discover `$cleanSvc` & host baseline" else "Broad host triage"
            onStepProgress?.invoke(1, step1Label)
            val step1Script = buildDiscoveryScript(cleanSvc, hasPassword = hasPass)

            val (step1Triple, step1Crypto) = FleetControlPlane.runScriptOnPooledSession(
                context = context,
                node = node,
                username = user,
                password = password,
                privateKey = privateKey,
                port = port,
                script = step1Script,
                stdinPassword = if (hasPass) password else null,
                grantOverseer = grantOverseer,
                timeoutMs = 35_000,
            )
            crypto = step1Crypto
            val (rc1, rawOut1, err1) = step1Triple
            val sudo1 = FleetCommandGuard.detectSudoRequired(rc1, rawOut1, err1, FleetControlIntent.ACTION_INVESTIGATE, step1Label)
            if (sudo1) anySudoNeeded = true

            val parts1 = rawOut1.split(FleetInspector.DIVIDER)
            osName = FleetSshClient.parseOsRelease(parts1.getOrNull(0).orEmpty())
            FleetRegistry.recordDetectedOs(node.hostname, osName)
            val body1 = parts1.getOrNull(1).orEmpty()
                .lineSequence()
                .filterNot { it.trim() == FleetInspector.SUDO_SENTINEL }
                .joinToString("\n")
                .trim()
            val notInstalled = body1.contains("NOT_FOUND_ON_HOST=")
            steps += InvestigationStep(1, step1Label, body1.ifBlank { "No discovery output." }, err1, rc1, sudo1)

            // Step 2: Hybrid Follow-Up (deterministic fast path first; optional LLM planner fallback)
            val detFollowUp = planDeterministicFollowUp(cleanSvc, body1, hasPassword = hasPass)
            if (detFollowUp != null) {
                val (label2, script2) = detFollowUp
                onStepProgress?.invoke(2, label2)
                val (triple2, _) = FleetControlPlane.runScriptOnPooledSession(
                    context = context,
                    node = node,
                    username = user,
                    password = password,
                    privateKey = privateKey,
                    port = port,
                    script = script2,
                    stdinPassword = if (hasPass) password else null,
                    grantOverseer = false, // already ensured in Step 1 if requested
                    timeoutMs = 25_000,
                )
                val (rc2, rawOut2, err2) = triple2
                val sudo2 = FleetCommandGuard.detectSudoRequired(rc2, rawOut2, err2, FleetControlIntent.ACTION_INVESTIGATE, label2)
                if (sudo2) anySudoNeeded = true
                val body2 = rawOut2.lineSequence()
                    .filterNot { it.trim() == FleetInspector.SUDO_SENTINEL }
                    .joinToString("\n")
                    .trim()
                steps += InvestigationStep(2, label2, body2.ifBlank { "No follow-up output." }, err2, rc2, sudo2)
            } else if (!notInstalled && llmPlanner != null) {
                val plannedCmd = runCatching { llmPlanner(body1.take(2000)) }.getOrNull()
                    ?.trim()?.removeSurrounding("`")?.trim().orEmpty()
                if (plannedCmd.isNotBlank() && !plannedCmd.equals("DONE", true) && isSafeReadOnlyCommand(plannedCmd)) {
                    val label2 = "Adaptive check: ${plannedCmd.take(42)}"
                    onStepProgress?.invoke(2, label2)
                    val (triple2, _) = FleetControlPlane.runScriptOnPooledSession(
                        context = context,
                        node = node,
                        username = user,
                        password = password,
                        privateKey = privateKey,
                        port = port,
                        script = plannedCmd,
                        stdinPassword = null,
                        grantOverseer = false,
                        timeoutMs = 20_000,
                    )
                    val (rc2, rawOut2, err2) = triple2
                    val sudo2 = FleetCommandGuard.detectSudoRequired(rc2, rawOut2, err2, FleetControlIntent.ACTION_INVESTIGATE, plannedCmd)
                    if (sudo2) anySudoNeeded = true
                    steps += InvestigationStep(2, label2, rawOut2.trim().ifBlank { "No output." }, err2, rc2, sudo2)
                }
            }

            val combined = steps.joinToString("\n") { it.stdout + "\n" + it.stderr }
            val suggestedFix = detectSuggestedFix(combined)

            InvestigationResult(
                node = node,
                serviceHint = cleanSvc,
                osName = osName,
                steps = steps,
                sudoRequired = anySudoNeeded,
                suggestedFix = suggestedFix,
                serviceNotInstalled = notInstalled,
                kex = crypto.kex,
                pqcTier = crypto.pqcTier,
                serverVersion = crypto.serverVersion,
                port = port,
                sshUser = user,
                durationMs = System.currentTimeMillis() - started,
                isOnline = true,
            )
        } catch (e: Exception) {
            InvestigationResult(
                node = node,
                serviceHint = cleanSvc,
                osName = osName,
                steps = steps,
                sudoRequired = anySudoNeeded,
                kex = crypto.kex,
                pqcTier = crypto.pqcTier,
                serverVersion = crypto.serverVersion,
                port = port,
                sshUser = user,
                durationMs = System.currentTimeMillis() - started,
                authRequired = FleetSsh.isAuthFailure(e),
                hostKeyChanged = FleetSsh.isHostKeyMismatch(e),
                isOnline = true,
                error = FleetSsh.describe(e, user),
            )
        }
    }
}
