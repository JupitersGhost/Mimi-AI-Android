package com.chirasu.mimiai.data

import android.content.Context

class SeedRepository(private val db: AppDatabase) {
    suspend fun ensureSeeded(context: Context? = null) {
        val routeDao = db.routeDao()
        val characterDao = db.characterDao()

        BuiltIns.routes.forEach { builtIn ->
            val existing = routeDao.getById(builtIn.id)
            if (existing == null) {
                routeDao.upsert(builtIn)
            } else if (builtIn.id == BuiltIns.ROUTE_RX640_VISION) {
                routeDao.upsert(existing.copy(displayName = builtIn.displayName, model = builtIn.model))
            } else if (builtIn.id == BuiltIns.ROUTE_RX640) {
                routeDao.upsert(existing.copy(displayName = builtIn.displayName))
            } else if (builtIn.id == BuiltIns.ROUTE_ONBOARD && (!existing.isEnabled || existing.model != builtIn.model || existing.capability != builtIn.capability || existing.displayName != builtIn.displayName)) {
                routeDao.upsert(existing.copy(displayName = builtIn.displayName, model = builtIn.model, isEnabled = true, capability = builtIn.capability))
            } else if (builtIn.id == BuiltIns.ROUTE_LOCAL_GGUF && (existing.displayName != builtIn.displayName || existing.contextWindow == 4096)) {
                routeDao.upsert(
                    existing.copy(
                        displayName = builtIn.displayName,
                        backendType = builtIn.backendType,
                        port = builtIn.port,
                        contextWindow = if (existing.contextWindow == 4096) null else existing.contextWindow,
                    )
                )
            } else if (builtIn.id == "route_auto_moe" && (!existing.isEnabled || existing.model != builtIn.model)) {
                routeDao.upsert(existing.copy(displayName = builtIn.displayName, model = builtIn.model, isEnabled = true))
            } else if (builtIn.id == BuiltIns.ROUTE_SMART_AUTO && (!existing.isEnabled || existing.model != builtIn.model || existing.backendType != builtIn.backendType)) {
                routeDao.upsert(existing.copy(displayName = builtIn.displayName, backendType = builtIn.backendType, model = builtIn.model, isEnabled = true, sortOrder = builtIn.sortOrder))
            }
        }

        BuiltIns.characters.forEach { builtIn ->
            val existing = characterDao.getById(builtIn.id)
            if (existing == null) {
                characterDao.upsert(builtIn)
            } else if (existing.sortOrder != builtIn.sortOrder) {
                // Keep built-in lineup ordered cleanly: Mimi (0), Tessa (1), Yui (2), Midori Aoi (3)
                characterDao.upsert(existing.copy(sortOrder = builtIn.sortOrder))
            }
        }

        BuiltIns.modes.forEach { mode ->
            val existing = characterDao.getMode(mode.id)
            if (existing == null) characterDao.upsertMode(mode)
        }

        // Automatically seed/sync the full CHIRASU + Null Order + ISO Universe Roster when bundled
        // in `assets/chirasu_roster.json` (in the sanitized public showcase, `characters` is empty so
        // only the 4 core demo characters are seeded out of the box).
        if (context != null) {
            val rawJson = runCatching {
                context.assets.open("chirasu_roster.json").bufferedReader().use { it.readText() }
            }.getOrDefault("")
            val bundledCards = ChirasuCardDeck.parseRosterJson(rawJson)
            bundledCards.forEach { card ->
                val fresh = ChirasuCardDeck.materializeRosterCard(card, BuiltIns.ROUTE_W5500_RX470)
                val existing = characterDao.getById(fresh.id)
                if (existing == null) {
                    characterDao.upsert(fresh)
                } else if (
                    existing.avatarRef != fresh.avatarRef ||
                    existing.corePrompt != fresh.corePrompt ||
                    existing.sortOrder != fresh.sortOrder ||
                    existing.name != fresh.name
                ) {
                    characterDao.upsert(
                        existing.copy(
                            name = fresh.name,
                            corePrompt = fresh.corePrompt,
                            avatarRef = fresh.avatarRef,
                            primaryHex = fresh.primaryHex,
                            secondaryHex = fresh.secondaryHex,
                            accentHex = fresh.accentHex,
                            backgroundHex = fresh.backgroundHex,
                            surfaceHex = fresh.surfaceHex,
                            sortOrder = fresh.sortOrder,
                        )
                    )
                }
            }
        }

        val fleetDao = db.fleetDao()
        val defaultPlaybooks = listOf(
            FleetPlaybookEntity(
                id = "pb_fleet_triage",
                name = "Fleet Health Triage",
                description = "Checks uptime, 1m load, memory usage, disk pressure (>=80%), and failed systemd/runit units across online nodes.",
                targetScope = "ALL_ONLINE",
                command = "uptime -p; free -h | awk 'NR==2{print \"RAM: \"\$3\"/\"\$2}'; df -h / | awk 'NR==2{print \"Disk /: \"\$5}'; (systemctl --failed --no-legend 2>/dev/null || true) | head -n 5",
                isDestructive = false,
                sortOrder = 1,
            ),
            FleetPlaybookEntity(
                id = "pb_ai_inference_stack",
                name = "AI Inference Stack Check",
                description = "Audits listening LLM ports (8081, 8081, 8211, 11434) and GPU/thermal vitals on inference nodes.",
                targetScope = "AI_NODES",
                command = "ss -tlnp 2>/dev/null | grep -E ':(8081|8081|8211|11434)\\b' || echo 'No inference ports listening'; (nvidia-smi --query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu --format=csv,noheader 2>/dev/null || cat /sys/class/drm/card*/device/gpu_busy_percent 2>/dev/null || true)",
                isDestructive = false,
                sortOrder = 2,
            ),
            FleetPlaybookEntity(
                id = "pb_network_security_sweep",
                name = "Network & SSH Security Sweep",
                description = "Checks Tailscale link state, listening TCP ports, and recent failed SSH auth attempts.",
                targetScope = "ALL_ONLINE",
                command = "tailscale status --peers=false 2>/dev/null | head -n 2; ss -tln | wc -l | awk '{print \"Listening TCP sockets: \"\$1}'; (journalctl -u ssh -u sshd --since '1 hour ago' -n 5 --no-pager 2>/dev/null | grep -iE 'failed|invalid' || echo 'No recent SSH failures')",
                isDestructive = false,
                sortOrder = 3,
            ),
            FleetPlaybookEntity(
                id = "pb_exit_nodes_verify",
                name = "Exit & Gateway Health",
                description = "Verifies IP forwarding, default route, and Tailscale exit status on Constellation exit/gateway nodes.",
                targetScope = "EXIT_NODES",
                command = "sysctl -n net.ipv4.ip_forward 2>/dev/null | awk '{print \"IPv4 forward: \"\$1}'; ip route show default | head -n 2; tailscale status --peers=false 2>/dev/null | head -n 2",
                isDestructive = false,
                sortOrder = 4,
            ),
            FleetPlaybookEntity(
                id = "pb_pqc_sshd_audit",
                name = "Hybrid PQC OpenSSH KEX Audit",
                description = "Audits OpenSSH version and mlkem768x25519 / sntrup761x25519 post-quantum KEX support across online nodes.",
                targetScope = "ALL_ONLINE",
                command = "ssh -V 2>&1; (sshd -T 2>/dev/null | grep -i '^kexalgorithms' || grep -i 'KexAlgorithms' /etc/ssh/sshd_config /etc/ssh/sshd_config.d/*.conf 2>/dev/null || echo 'Default sshd KEX')",
                isDestructive = false,
                sortOrder = 5,
            ),
            FleetPlaybookEntity(
                id = "pb_container_health_sweep",
                name = "Container & Compose Stack Sweep",
                description = "Audits running and exited Docker / Podman containers across online hosts.",
                targetScope = "ALL_ONLINE",
                command = "(docker ps -a --format '{{.Names}}: {{.Status}}' 2>/dev/null || podman ps -a --format '{{.Names}}: {{.Status}}' 2>/dev/null || echo 'No containers') | head -n 10",
                isDestructive = false,
                sortOrder = 6,
            ),
            FleetPlaybookEntity(
                id = "pb_tier0_journal_cleanup",
                name = "Tier-0 Journal & Cache Vacuum",
                description = "Vacuums systemd journals to 200 MB and reports freed root filesystem space across online nodes.",
                targetScope = "ALL_ONLINE",
                command = "(sudo -n journalctl --vacuum-size=200M 2>&1 | tail -n 1 || true); df -h / | awk 'NR==2{print \"Free /: \"\$4\" (\"\$5\" used)\"}'",
                isDestructive = false,
                sortOrder = 7,
            ),
        )
        defaultPlaybooks.forEach { pb ->
            if (fleetDao.getPlaybook(pb.id) == null) {
                fleetDao.upsertPlaybook(pb)
            }
        }
    }

    suspend fun clearStaleStreaming() = db.messageDao().clearStaleStreaming()
}
