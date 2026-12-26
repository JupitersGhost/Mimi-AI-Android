package com.chirasu.mimiai.network

/**
 * Structured cross-distro deep inspection categories beyond basic uptime/RAM/disk health checks.
 */
enum class InspectCategory(
    val actionType: String,
    val cardPrefix: String,
    val chipLabel: String,
    val description: String,
) {
    SERVICES("inspect_services", "SERVICES // ", "Services", "Systemd / runit daemons & failed units"),
    HARDWARE("inspect_hardware", "THERMALS // ", "Temps/GPU", "CPU/GPU thermals, VRAM, power & battery"),
    PROCESSES("inspect_processes", "PROCESSES // ", "Top Procs", "Top CPU/RAM processes & AI runtimes"),
    CONTAINERS("inspect_containers", "CONTAINERS // ", "Docker", "Docker & Podman containers"),
    NETWORK("inspect_network", "NETWORK // ", "Net/Ports", "Tailscale link/DERP, open ports & logins"),
    LOGS("inspect_logs", "LOGS // ", "Logs", "Recent errors or specific service logs"),
    STORAGE("inspect_storage", "STORAGE // ", "Storage", "Disks, mounts, ostree & I/O/SMART errors"),
    TRIAGE("inspect_triage", "TRIAGE // ", "Deep Triage", "All-in-one failure, load, thermal & log triage");

    companion object {
        fun fromAction(action: String): InspectCategory? =
            entries.firstOrNull { it.actionType.equals(action, ignoreCase = true) }

        fun isInspectAction(action: String): Boolean = fromAction(action) != null
    }
}

/**
 * Cross-distro shell inspection builders (Void Linux / runit, Bazzite / Fedora Atomic, Fedora,
 * Armbian / Debian / Ubuntu, Arch) and output summarizers.
 *
 * Uses a safe `try_elevate` helper that elevates automatically when root, NOPASSWD sudo/doas, or
 * a sudo password is available, and otherwise emits `MIMI_SUDO_REQUIRED` when privilege is needed
 * so the UI can prompt the user for a one-time or persistent sudo password.
 */
object FleetInspector {

    const val SUDO_SENTINEL = "MIMI_SUDO_REQUIRED"
    const val DIVIDER = "___INSP_DIV___"

    /** Sanitizes an optional service/unit argument (e.g. `ollama`, `docker.service`, `sshd`). */
    fun sanitizeTargetArg(raw: String): String =
        Regex("^[a-zA-Z0-9_.@-]+").find(raw.trim())?.value.orEmpty().take(64)

    fun buildScript(
        category: InspectCategory,
        hasPassword: Boolean,
        targetArg: String = "",
    ): String {
        val safeArg = sanitizeTargetArg(targetArg)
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
            os_header() {
                cat /etc/os-release 2>/dev/null | grep -E '^(PRETTY_NAME|NAME|ID)=' | head -n 3
                echo '$DIVIDER'
            }
        """.trimIndent()

        val body = when (category) {
            InspectCategory.SERVICES -> """
                if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
                    echo "INIT=systemd"
                    echo "STATE=${'$'}(systemctl is-system-running 2>/dev/null || echo unknown)"
                    echo "--- FAILED UNITS ---"
                    FAILED=${'$'}(systemctl --failed --no-legend --no-pager 2>/dev/null)
                    if [ -n "${'$'}FAILED" ]; then echo "${'$'}FAILED"; else echo "None (0 failed units)"; fi
                    echo "--- KEY SERVICES ---"
                    for s in sshd ssh tailscaled ollama llama-server docker podman searxng nginx caddy postgresql mariadb redis; do
                        if systemctl list-unit-files "${'$'}s.service" --no-legend 2>/dev/null | grep -q .; then
                            st=${'$'}(systemctl is-active "${'$'}s.service" 2>/dev/null || true)
                            printf "%-16s %s\n" "${'$'}s" "${'$'}st"
                        fi
                    done
                    echo "--- ACTIVE COUNT ---"
                    systemctl list-units --type=service --state=running --no-legend --no-pager 2>/dev/null | wc -l | awk '{print "Running services: "$1}'
                elif [ -d /var/service ] && command -v sv >/dev/null 2>&1; then
                    echo "INIT=runit"
                    OUT=${'$'}(sv status /var/service/* 2>&1 || true)
                    if echo "${'$'}OUT" | grep -qiE 'permission denied|unable to open'; then
                        if can_elevate; then
                            elevate sv status /var/service/* 2>&1 || true
                        else
                            echo "${'$'}OUT"
                            NEED_SUDO=1
                        fi
                    else
                        echo "${'$'}OUT"
                    fi
                else
                    echo "INIT=other"
                    service --status-all 2>&1 | head -n 40 || ps -eo pid,comm | head -n 25
                fi
            """.trimIndent()

            InspectCategory.HARDWARE -> """
                echo "--- CPU / SOC THERMALS ---"
                FOUND_TEMP=0
                if command -v sensors >/dev/null 2>&1; then
                    sensors 2>/dev/null | grep -E '(:|\+|°C|RPM|W )' | head -n 35 && FOUND_TEMP=1
                fi
                if [ "${'$'}FOUND_TEMP" -eq 0 ]; then
                    for z in /sys/class/thermal/thermal_zone*; do
                        [ -f "${'$'}z/temp" ] || continue
                        t=${'$'}(cat "${'$'}z/temp" 2>/dev/null || echo "")
                        n=${'$'}(cat "${'$'}z/type" 2>/dev/null || basename "${'$'}z")
                        [ -n "${'$'}t" ] && awk -v n="${'$'}n" -v t="${'$'}t" 'BEGIN{printf "%-20s %.1f°C\n", n, t/1000.0}'
                    done | head -n 16
                fi
                if command -v vcgencmd >/dev/null 2>&1; then
                    echo "--- RASPBERRY PI ---"
                    vcgencmd measure_temp 2>/dev/null || true
                    vcgencmd get_throttled 2>/dev/null || true
                fi
                if command -v nvidia-smi >/dev/null 2>&1; then
                    echo "--- NVIDIA GPU ---"
                    nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total,power.draw --format=csv,noheader 2>/dev/null | \
                        awk -F', ' '{printf "%s | %s°C | GPU %s | VRAM %s / %s | %s\n", ${'$'}1, ${'$'}2, ${'$'}3, ${'$'}4, ${'$'}5, ${'$'}6}' || true
                fi
                for card in /sys/class/drm/card[0-9]/device; do
                    [ -d "${'$'}card" ] || continue
                    if [ -f "${'$'}card/gpu_busy_percent" ] || [ -f "${'$'}card/mem_info_vram_total" ]; then
                        echo "--- AMD / DRM GPU (${'$'}(basename "${'$'}(dirname "${'$'}card")")) ---"
                        [ -f "${'$'}card/gpu_busy_percent" ] && echo "GPU Busy: ${'$'}(cat "${'$'}card/gpu_busy_percent")%"
                        if [ -f "${'$'}card/mem_info_vram_used" ] && [ -f "${'$'}card/mem_info_vram_total" ]; then
                            u=${'$'}(cat "${'$'}card/mem_info_vram_used"); tot=${'$'}(cat "${'$'}card/mem_info_vram_total")
                            awk -v u="${'$'}u" -v t="${'$'}tot" 'BEGIN{printf "VRAM: %.0f / %.0f MB (%.0f%%)\n", u/1048576, t/1048576, (t>0?u*100/t:0)}'
                        fi
                        for hw in "${'$'}card"/hwmon/hwmon*/temp*_input; do
                            [ -f "${'$'}hw" ] || continue
                            lbl=${'$'}(cat "${'$'}{hw%_input}_label" 2>/dev/null || basename "${'$'}hw")
                            v=${'$'}(cat "${'$'}hw" 2>/dev/null || echo "")
                            [ -n "${'$'}v" ] && awk -v l="${'$'}lbl" -v v="${'$'}v" 'BEGIN{printf "%-16s %.1f°C\n", l, v/1000.0}'
                        done
                    fi
                done
                for bat in /sys/class/power_supply/BAT*; do
                    [ -d "${'$'}bat" ] || continue
                    echo "--- BATTERY ---"
                    echo "${'$'}(basename "${'$'}bat"): ${'$'}(cat "${'$'}bat/capacity" 2>/dev/null)% (${'$'}(cat "${'$'}bat/status" 2>/dev/null))"
                done
            """.trimIndent()

            InspectCategory.PROCESSES -> """
                echo "--- TOP CPU ---"
                ps -eo pid,user,%cpu,%mem,comm --sort=-%cpu 2>/dev/null | head -n 9 || ps aux | head -n 10
                echo "--- TOP RAM ---"
                ps -eo pid,user,%mem,%cpu,comm --sort=-%mem 2>/dev/null | head -n 9 || true
                echo "--- AI & INFRA RUNTIMES ---"
                pgrep -af 'ollama|llama-server|llama\.cpp|searxng|tailscaled|dockerd|podman|headscale' 2>/dev/null | head -n 15 || echo "No matching AI/infra daemons detected"
                echo "--- ZOMBIE / STUCK (D/Z) ---"
                STUCK=${'$'}(ps -eo pid,stat,comm 2>/dev/null | awk '${'$'}2 ~ /^[DZ]/' | head -n 10)
                if [ -n "${'$'}STUCK" ]; then echo "${'$'}STUCK"; else echo "None"; fi
            """.trimIndent()

            InspectCategory.CONTAINERS -> """
                FOUND_RT=0
                if command -v docker >/dev/null 2>&1; then
                    FOUND_RT=1
                    echo "--- DOCKER ---"
                    OUT=${'$'}(docker ps -a --format 'table {{.Names}}\t{{.Status}}\t{{.Image}}' 2>&1)
                    RC=${'$'}?
                    if [ "${'$'}RC" -ne 0 ] && echo "${'$'}OUT" | grep -qiE 'permission denied|connect: permission'; then
                        if can_elevate; then
                            elevate docker ps -a --format 'table {{.Names}}\t{{.Status}}\t{{.Image}}' 2>&1 | head -n 35
                        else
                            echo "${'$'}OUT"
                            NEED_SUDO=1
                        fi
                    else
                        echo "${'$'}OUT" | head -n 35
                    fi
                fi
                if command -v podman >/dev/null 2>&1; then
                    FOUND_RT=1
                    echo "--- PODMAN ---"
                    podman ps -a --format 'table {{.Names}}\t{{.Status}}\t{{.Image}}' 2>&1 | head -n 35
                fi
                if [ "${'$'}FOUND_RT" -eq 0 ]; then
                    echo "Neither docker nor podman is installed on this node."
                fi
            """.trimIndent()

            InspectCategory.NETWORK -> """
                echo "--- TAILSCALE ---"
                if command -v tailscale >/dev/null 2>&1; then
                    TS_OUT=${'$'}(tailscale status --peers=false 2>&1 || true)
                    echo "${'$'}TS_OUT" | head -n 10
                    tailscale status 2>/dev/null | grep -E 'direct|relay' | head -n 12 || true
                else
                    echo "tailscale CLI not found"
                fi
                echo "--- LISTENING PORTS ---"
                if command -v ss >/dev/null 2>&1; then
                    if can_elevate; then
                        elevate ss -tulpn 2>/dev/null | head -n 30
                    else
                        ss -tulp 2>/dev/null | head -n 30
                        echo "(Note: elevate with sudo to reveal process names/PIDs)"
                        NEED_SUDO=1
                    fi
                else
                    netstat -tulpn 2>/dev/null | head -n 30 || true
                fi
                echo "--- ACTIVE SESSIONS ---"
                who 2>/dev/null || w -h 2>/dev/null || true
            """.trimIndent()

            InspectCategory.LOGS -> if (safeArg.isNotBlank()) {
                """
                echo "--- SERVICE LOGS: $safeArg ---"
                if command -v journalctl >/dev/null 2>&1; then
                    OUT=${'$'}(journalctl -u "$safeArg" -n 35 --no-pager 2>&1)
                    if echo "${'$'}OUT" | grep -qiE 'not seeing messages from other users|permission denied|no journal files were opened'; then
                        if can_elevate; then
                            elevate journalctl -u "$safeArg" -n 35 --no-pager 2>&1 | tail -n 35
                        else
                            echo "${'$'}OUT"
                            NEED_SUDO=1
                        fi
                    else
                        echo "${'$'}OUT" | tail -n 35
                    fi
                elif [ -d "/var/log/socklog/$safeArg" ]; then
                    if can_elevate; then
                        elevate tail -n 35 "/var/log/socklog/$safeArg/current" 2>&1
                    else
                        tail -n 35 "/var/log/socklog/$safeArg/current" 2>&1 || NEED_SUDO=1
                    fi
                else
                    echo "No journalctl or socklog directory found for $safeArg."
                fi
                """.trimIndent()
            } else {
                """
                echo "--- RECENT SYSTEM ERRORS ---"
                if command -v journalctl >/dev/null 2>&1; then
                    OUT=${'$'}(journalctl -p err -n 25 --no-pager 2>&1)
                    if echo "${'$'}OUT" | grep -qiE 'not seeing messages from other users|permission denied|no journal files were opened'; then
                        if can_elevate; then
                            elevate journalctl -p err -n 25 --no-pager 2>&1 | tail -n 25
                        else
                            echo "${'$'}OUT"
                            NEED_SUDO=1
                        fi
                    else
                        echo "${'$'}OUT" | tail -n 25
                    fi
                elif [ -f /var/log/socklog/errors/current ]; then
                    if can_elevate; then
                        elevate tail -n 25 /var/log/socklog/errors/current 2>&1
                    else
                        tail -n 25 /var/log/socklog/errors/current 2>&1 || NEED_SUDO=1
                    fi
                fi
                echo "--- KERNEL ERRORS (dmesg) ---"
                DM=${'$'}(dmesg -T --level=err,crit,alert,emerg 2>&1 | tail -n 15)
                if echo "${'$'}DM" | grep -qiE 'operation not permitted|permission denied'; then
                    if can_elevate; then
                        elevate dmesg -T --level=err,crit,alert,emerg 2>&1 | tail -n 15
                    else
                        echo "dmesg restricted by kernel.dmesg_restrict (sudo needed)"
                        NEED_SUDO=1
                    fi
                else
                    [ -n "${'$'}DM" ] && echo "${'$'}DM" || echo "No recent kernel errors"
                fi
                """.trimIndent()
            }

            InspectCategory.STORAGE -> """
                echo "--- FILESYSTEMS ---"
                df -hT 2>/dev/null | grep -vE '^(tmpfs|devtmpfs|efivarfs|overlay|composefs|udev)\b' | head -n 20 || df -h | head -n 15
                echo "--- BLOCK DEVICES ---"
                lsblk -o NAME,SIZE,FSTYPE,TYPE,MOUNTPOINTS 2>/dev/null | head -n 30 || lsblk 2>/dev/null | head -n 25
                if command -v rpm-ostree >/dev/null 2>&1; then
                    echo "--- OSTREE DEPLOYMENTS ---"
                    rpm-ostree status 2>/dev/null | head -n 25
                fi
                if command -v smartctl >/dev/null 2>&1; then
                    echo "--- SMART HEALTH ---"
                    if can_elevate; then
                        for d in /dev/nvme[0-9] /dev/sd[a-z]; do
                            [ -e "${'$'}d" ] || continue
                            H=${'$'}(elevate smartctl -H "${'$'}d" 2>/dev/null | grep -iE 'overall-health|result|PASSED|FAILED' | head -n 1)
                            [ -n "${'$'}H" ] && echo "${'$'}d: ${'$'}H"
                        done
                    else
                        echo "smartctl installed — elevate with sudo to read NVMe/SATA SMART health"
                        NEED_SUDO=1
                    fi
                fi
            """.trimIndent()

            InspectCategory.TRIAGE -> """
                echo "--- LOAD & MEMORY ---"
                uptime 2>/dev/null; free -h 2>/dev/null | head -n 3
                echo "--- FAILED SERVICES ---"
                if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then
                    F=${'$'}(systemctl --failed --no-legend --no-pager 2>/dev/null)
                    [ -n "${'$'}F" ] && echo "${'$'}F" || echo "0 failed systemd units"
                elif [ -d /var/service ] && command -v sv >/dev/null 2>&1; then
                    OUT=${'$'}( (can_elevate && elevate sv status /var/service/* 2>&1) || sv status /var/service/* 2>&1 || true )
                    if echo "${'$'}OUT" | grep -qiE 'permission denied|unable to open'; then
                        echo "runit service status requires sudo"
                        NEED_SUDO=1
                    else
                        DOWN=${'$'}(echo "${'$'}OUT" | grep -v '^run:')
                        [ -n "${'$'}DOWN" ] && echo "${'$'}DOWN" || echo "All runit services running"
                    fi
                fi
                echo "--- TOP 5 CPU / RAM ---"
                ps -eo pid,user,%cpu,%mem,comm --sort=-%cpu 2>/dev/null | head -n 6
                echo "--- THERMALS ---"
                (command -v nvidia-smi >/dev/null 2>&1 && nvidia-smi --query-gpu=name,temperature.gpu,utilization.gpu,memory.used,memory.total --format=csv,noheader 2>/dev/null) || true
                for z in /sys/class/thermal/thermal_zone*; do
                    [ -f "${'$'}z/temp" ] || continue
                    t=${'$'}(cat "${'$'}z/temp" 2>/dev/null); n=${'$'}(cat "${'$'}z/type" 2>/dev/null)
                    [ -n "${'$'}t" ] && awk -v n="${'$'}n" -v t="${'$'}t" 'BEGIN{printf "%-18s %.1f°C\n", n, t/1000.0}'
                done | head -n 6
                echo "--- DISK ---"
                df -h 2>/dev/null | grep -vE '^(tmpfs|devtmpfs|efivarfs|overlay|composefs|udev)\b' | head -n 8
                echo "--- RECENT ERRORS ---"
                if command -v journalctl >/dev/null 2>&1; then
                    J=${'$'}( (can_elevate && elevate journalctl -p err -n 8 --no-pager 2>&1) || journalctl -p err -n 8 --no-pager 2>&1 )
                    if echo "${'$'}J" | grep -qiE 'permission denied|not seeing messages'; then
                        echo "journalctl errors require sudo"
                        NEED_SUDO=1
                    else
                        echo "${'$'}J" | tail -n 8
                    fi
                fi
            """.trimIndent()
        }

        return """
            $sudoHelper
            os_header
            $body
            unset _MPW 2>/dev/null || true
            if [ "${'$'}NEED_SUDO" -eq 1 ]; then echo "$SUDO_SENTINEL"; fi
        """.trimIndent()
    }

    fun summarize(
        category: InspectCategory,
        osName: String,
        body: String,
        sudoRequired: Boolean,
        targetArg: String = "",
    ): String {
        val sudoNote = if (sudoRequired) " • Sudo needed for full details" else ""
        return when (category) {
            InspectCategory.SERVICES -> {
                val failedCount = body.lines().count { it.contains("failed", true) && !it.contains("0 failed", true) && !it.startsWith("---") }
                val downRunit = body.lines().count { it.trim().startsWith("down:") }
                when {
                    failedCount > 0 -> "$osName: $failedCount failed service line(s) detected$sudoNote"
                    downRunit > 0 -> "$osName (runit): $downRunit service(s) down$sudoNote"
                    else -> "$osName: Services inspected — healthy$sudoNote"
                }
            }
            InspectCategory.HARDWARE -> {
                val temps = Regex("([0-9]+(?:\\.[0-9]+)?)°C").findAll(body)
                    .mapNotNull { it.groupValues[1].toDoubleOrNull() }
                    .toList()
                val maxTemp = temps.maxOrNull()
                if (maxTemp != null) "$osName: Peak sensor ${"%.1f".format(maxTemp)}°C (${temps.size} readings)$sudoNote"
                else "$osName: Hardware & thermal telemetry captured$sudoNote"
            }
            InspectCategory.PROCESSES -> "$osName: Top CPU/RAM processes & AI runtimes captured$sudoNote"
            InspectCategory.CONTAINERS -> {
                val upCount = body.lines().count { it.contains("Up ", ignoreCase = false) }
                val exitedCount = body.lines().count { it.contains("Exited", ignoreCase = true) }
                when {
                    body.contains("Neither docker nor podman", true) -> "$osName: No Docker/Podman runtime installed"
                    upCount > 0 || exitedCount > 0 -> "$osName: $upCount running, $exitedCount exited container(s)$sudoNote"
                    else -> "$osName: Container runtime checked$sudoNote"
                }
            }
            InspectCategory.NETWORK -> "$osName: Tailscale link, listening ports & sessions inspected$sudoNote"
            InspectCategory.LOGS -> {
                val label = if (targetArg.isNotBlank()) "Logs for `$targetArg`" else "System & kernel error logs"
                "$osName: $label captured$sudoNote"
            }
            InspectCategory.STORAGE -> "$osName: Filesystems, block devices & disk health inspected$sudoNote"
            InspectCategory.TRIAGE -> "$osName: Deep triage complete$sudoNote"
        }
    }
}
