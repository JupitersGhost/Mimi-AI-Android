package com.chirasu.mimiai.network

import android.content.Context
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.FleetHardwareEntity
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.NetworkPeer
import com.chirasu.mimiai.data.RouteEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Pillar 3: Out-of-Band Power & Physical Hardware Control Bus.
 *
 * - **Wake-on-LAN (WoL)**: Pure-Kotlin IEEE 802.3 102-byte magic-packet generator + dual-path
 *   dispatch (local UDP broadcast + Tailnet Linux Jump-SBC relay via `demo-nexus` / `demo-headscale` / `demo-pi5`).
 * - **On-Demand GPU Auto-Wake & Idle Suspend**: Automatically wakes sleeping GPU rigs (`W5500 + RX 470`
 *   `100.64.99.26`, `GTX 1080 Ti` `100.64.99.24`, `ROG Ally` `100.64.99.17`) when heavy inference arrives,
 *   with graceful timeout fallback and optional idle auto-suspend.
 * - **ESP32 & Physical Relay Bus**: Integrates `Cipher-tan` (`EO-001`), `Echo-tan` (`EO-002`),
 *   `Aura-tan` (`E0-OBS`), `Hibiki` (`demo-mcu`), and Smart-PDU / ATX GPIO power relays.
 */
object FleetPowerAndHardwareBus {

    private val JUMP_HOSTS = listOf("demo-nexus", "demo-headscale", "demo-pi5", "demo-lab")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idleJobs = ConcurrentHashMap<String, Job>()

    data class WolResult(
        val ok: Boolean,
        val hostname: String,
        val macAddress: String,
        val via: String,
        val message: String,
    )

    data class Esp32Telemetry(
        val ok: Boolean,
        val operativeName: String,
        val endpoint: String,
        val tempC: Double? = null,
        val humidityPct: Double? = null,
        val entropyKbps: Double? = null,
        val relayOn: Boolean? = null,
        val uptimeSec: Long? = null,
        val rawSummary: String = "",
    )

    /** Maps inference route IDs or Tailnet IPs to canonical hardware hostnames. */
    fun resolveHardwareHostnameForRoute(route: RouteEntity): String? = when {
        route.id == BuiltIns.ROUTE_W5500_RX470 || route.host == "100.64.99.26" -> "demo-gpu-02"
        route.id == BuiltIns.ROUTE_GTX || route.host == "100.64.99.24" -> "demo-gpu-win"
        route.id == BuiltIns.ROUTE_ROG || route.host == "100.64.99.17" -> "demo-handheld"
        route.id == BuiltIns.ROUTE_RX640 || route.host == "100.64.99.7" -> "demo-lab"
        route.id == BuiltIns.ROUTE_RPI || route.host == "100.64.99.15" -> "demo-pi5"
        else -> FleetRegistry.ALL_NODES.firstOrNull { it.ip == route.host }?.hostname
    }

    /** Parses `AA:BB:CC:DD:EE:FF` or `AA-BB-CC-DD-EE-FF` into 6 raw MAC bytes, or null if invalid. */
    fun parseMacBytes(mac: String): ByteArray? {
        val hex = mac.trim().replace(":", "").replace("-", "").replace(".", "")
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return null
        }
        return ByteArray(6) { idx ->
            hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }

    /** Normalizes any valid MAC string to lowercase `aa:bb:cc:dd:ee:ff`. */
    fun normalizeMac(mac: String): String? {
        val bytes = parseMacBytes(mac) ?: return null
        return bytes.joinToString(":") { b -> String.format(Locale.US, "%02x", b.toInt() and 0xFF) }
    }

    /** Builds a standard 102-byte Wake-on-LAN magic packet (`6 * 0xFF` + `16 * MAC`). */
    fun buildMagicPacket(mac: String): ByteArray {
        val macBytes = parseMacBytes(mac) ?: throw IllegalArgumentException("Invalid MAC address: $mac")
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (rep in 0 until 16) {
            System.arraycopy(macBytes, 0, packet, 6 + rep * 6, 6)
        }
        return packet
    }

    /** Persists MAC addresses discovered during ARP / LAN scans into `fleet_hardware`. */
    suspend fun ingestDiscoveredLanMacs(devices: List<NetworkPeer>, jumpHost: String) {
        val dao = runCatching { AppGraph.db.fleetDao() }.getOrNull() ?: return
        devices.forEach { peer ->
            val normMac = normalizeMac(peer.macAddress) ?: return@forEach
            val key = peer.hostname.lowercase(Locale.US).replace(" ", "_")
            val existing = dao.getHardware(key)
            if (existing == null) {
                dao.upsertHardware(
                    FleetHardwareEntity(
                        hostname = key,
                        macAddress = normMac,
                        jumpHost = jumpHost.ifBlank { "demo-nexus" },
                        wolEnabled = true,
                    )
                )
            } else if (existing.macAddress.isBlank()) {
                dao.upsertHardware(existing.copy(macAddress = normMac, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    /**
     * Dispatches a Wake-on-LAN magic packet for [hostname] (or explicit [macOverride]):
     * 1. Sends local UDP broadcast `:9` directly (0ms if phone is on home Wi-Fi).
     * 2. Relays over Hybrid-PQC SSH via an always-on Tailnet Linux jump host (`demo-nexus`,
     *    `demo-headscale`, `demo-pi5`, `demo-lab`) so waking works over 5G cellular anywhere!
     */
    suspend fun wakeNode(
        context: Context,
        hostname: String,
        macOverride: String? = null,
    ): WolResult = withContext(Dispatchers.IO) {
        val dao = AppGraph.db.fleetDao()
        val hw = runCatching { dao.getHardware(hostname.lowercase(Locale.US)) }.getOrNull()
        val mac = normalizeMac(macOverride?.takeIf { it.isNotBlank() } ?: hw?.macAddress.orEmpty())
            ?: return@withContext WolResult(
                ok = false,
                hostname = hostname,
                macAddress = "",
                via = "none",
                message = "No MAC address saved for '$hostname'. Set MAC in Constellation → Hardware/WoL or run `/lan` while awake.",
            )

        val bcast = hw?.broadcastIp?.takeIf { it.isNotBlank() } ?: "255.255.255.255"
        val magic = buildMagicPacket(mac)
        var localSent = false
        runCatching {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                val addr = InetAddress.getByName(bcast)
                sock.send(DatagramPacket(magic, magic.size, addr, 9))
                sock.send(DatagramPacket(magic, magic.size, addr, 7))
                localSent = true
            }
        }

        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim()
            .ifBlank { FleetKeyManager.readExistingPrivateKey(context) }
            .takeIf { it.isNotBlank() }

        val hexCompact = mac.replace(":", "")
        val pyCmd = "python3 -c \"import socket; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.setsockopt(socket.SOL_SOCKET,socket.SO_BROADCAST,1); p=bytes.fromhex('ffffffffffff'+'$hexCompact'*16); s.sendto(p,('$bcast',9)); s.sendto(p,('255.255.255.255',9)); print('WOL_SENT')\""

        val jumpOrder = buildList {
            hw?.jumpHost?.takeIf { it.isNotBlank() }?.let { FleetRegistry.byHostname(it)?.let(::add) }
            JUMP_HOSTS.mapNotNull { FleetRegistry.byHostname(it) }.forEach { if (it !in this) add(it) }
        }

        for (jump in jumpOrder) {
            if (!FleetSsh.tcpReachable(jump.ip, port, timeoutMs = 1800)) continue
            val user = accounts[jump.hostname]?.takeIf { it.isNotBlank() } ?: jump.defaultUser
            val pass = FleetControlPlane.resolveSudoPassword(jump.hostname, fallbackPass)
            val res = FleetControlPlane.executeCommand(
                context = context,
                node = jump,
                command = pyCmd,
                username = user,
                password = pass,
                privateKey = key,
                port = port,
            )
            if (res.isOnline && res.stdout.contains("WOL_SENT")) {
                FleetControlPlane.recordAudit(hostname, "wol_wake", "WoL $mac via ${jump.hostname}", 0, "Magic packet relayed via ${jump.hostname}")
                return@withContext WolResult(
                    ok = true,
                    hostname = hostname,
                    macAddress = mac,
                    via = jump.hostname,
                    message = "⚡ Sent Wake-on-LAN packet to $hostname ($mac) via ${jump.hostname}",
                )
            }
        }

        if (localSent) {
            FleetControlPlane.recordAudit(hostname, "wol_wake", "WoL $mac local UDP", 0, "Local UDP broadcast sent")
            return@withContext WolResult(
                ok = true,
                hostname = hostname,
                macAddress = mac,
                via = "local-lan",
                message = "⚡ Sent local UDP Wake-on-LAN broadcast to $hostname ($mac)",
            )
        }

        WolResult(
            ok = false,
            hostname = hostname,
            macAddress = mac,
            via = "failed",
            message = "Could not reach a Tailnet jump host (${JUMP_HOSTS.joinToString()}) to relay WoL packet.",
        )
    }

    /**
     * Demand-driven GPU Auto-Wake: if [route] is offline and configured for WoL, dispatches a magic
     * packet and waits up to [maxWaitSeconds] for [route] to begin accepting TCP connections.
     * Always returns cleanly (`false` on timeout) so caller falls back without throwing!
     */
    suspend fun tryWakeSleepingGpuRoute(
        context: Context,
        route: RouteEntity,
        maxWaitSeconds: Int = 18,
        onStatus: (suspend (String) -> Unit)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!AppGraph.preferences.autoWakeGpuRoutes.first()) return@withContext false
        if (route.port <= 0 || !TailnetGuard.isTailnetHost(route.host)) return@withContext false
        if (FleetSsh.tcpReachable(route.host, route.port, timeoutMs = 1200)) {
            touchRouteIdleSuspendTimer(context, route)
            return@withContext true
        }
        val hwHost = resolveHardwareHostnameForRoute(route) ?: return@withContext false
        val hw = runCatching { AppGraph.db.fleetDao().getHardware(hwHost) }.getOrNull() ?: return@withContext false
        if (!hw.wolEnabled || hw.macAddress.isBlank()) return@withContext false

        onStatus?.invoke("⚡ Waking ${route.displayName} ($hwHost) via Tailnet WoL relay…")
        val wol = wakeNode(context, hwHost, hw.macAddress)
        if (!wol.ok) return@withContext false

        val polls = (maxWaitSeconds / 2).coerceIn(2, 15)
        repeat(polls) { step ->
            delay(2_000L)
            if (FleetSsh.tcpReachable(route.host, route.port, timeoutMs = 1500)) {
                AppGraph.routeMonitor.checkOne(route.id)
                touchRouteIdleSuspendTimer(context, route)
                onStatus?.invoke("✓ ${route.displayName} woke up in ${(step + 1) * 2}s!")
                return@withContext true
            }
        }
        false
    }

    /** Resets the optional idle-suspend countdown whenever a woken GPU route serves inference. */
    fun touchRouteIdleSuspendTimer(context: Context, route: RouteEntity) {
        val hwHost = resolveHardwareHostnameForRoute(route) ?: return
        val appCtx = context.applicationContext
        idleJobs.remove(hwHost)?.cancel()
        idleJobs[hwHost] = scope.launch {
            val globalMin = runCatching { AppGraph.preferences.idleGpuSuspendMin.first() }.getOrDefault(0)
            val hwMin = runCatching { AppGraph.db.fleetDao().getHardware(hwHost)?.idleSuspendMin ?: 0 }.getOrDefault(0)
            val effectiveMin = if (hwMin > 0) hwMin else globalMin
            if (effectiveMin <= 0) return@launch
            delay(effectiveMin * 60_000L)
            suspendHost(appCtx, hwHost)
        }
    }

    /** Gracefully suspends a Linux or Windows (`demo-gpu-win` / `demo-gpu-02`) machine to RAM over SSH. */
    suspend fun suspendHost(context: Context, hostname: String): String = withContext(Dispatchers.IO) {
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val accounts = prefs.fleetNodeAccounts.first()
        val fallbackPass = prefs.fleetSshPassword.first().takeIf { it.isNotBlank() }
        val key = prefs.fleetSshKey.first().trim()
            .ifBlank { FleetKeyManager.readExistingPrivateKey(context) }
            .takeIf { it.isNotBlank() }

        val hw = runCatching { AppGraph.db.fleetDao().getHardware(hostname.lowercase(Locale.US)) }.getOrNull()
        val isWindows = hostname.equals("demo-gpu-win", true) || hw?.osKind.equals("WINDOWS", true)
        val node = FleetRegistry.byHostname(hostname) ?: when (hostname.lowercase(Locale.US)) {
            "demo-gpu-win" -> FleetNode("demo-gpu-win", "100.64.99.24", "Windows", listOf("Yui"), accounts["demo-gpu-win"] ?: "operator")
            "demo-gpu-02" -> FleetNode("demo-gpu-02", "100.64.99.26", hw?.osKind ?: "Linux", listOf("Tessa"), accounts["demo-gpu-02"] ?: "tessa")
            else -> return@withContext "Unknown host '$hostname'"
        }
        val user = accounts[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
        val pass = FleetControlPlane.resolveSudoPassword(node.hostname, fallbackPass)
        val cmd = if (isWindows) {
            "powershell -NoProfile -Command \"Start-Process rundll32.exe -ArgumentList 'powrprof.dll,SetSuspendState 0,1,0'\""
        } else {
            "nohup sh -c 'sleep 1; sudo systemctl suspend || sudo loginctl suspend' >/dev/null 2>&1 & echo SUSPEND_DISPATCHED"
        }
        val res = FleetControlPlane.executeCommand(context, node, cmd, user, pass, key, port)
        FleetControlPlane.recordAudit(node.hostname, "suspend", cmd, res.exitCode, "Suspend to RAM dispatched")
        if (res.isOnline) "💤 Suspend-to-RAM dispatched to ${node.hostname} (${node.ip}). Wake anytime with `/wake ${node.hostname}`."
        else "⚠️ Could not suspend ${node.hostname}: ${res.error ?: res.stderr}"
    }

    /**
     * Queries ESP32 / MCU operatives (`Cipher-tan`, `Echo-tan`, `Aura-tan` on `demo-lab` mesh,
     * or `Hibiki` on `demo-mcu`) via direct HTTP JSON or `demo-lab`/`demo-mcu` SSH proxy.
     */
    suspend fun queryEsp32Bus(
        context: Context,
        operativeOrHost: String = "cipher-tan",
    ): Esp32Telemetry = withContext(Dispatchers.IO) {
        val clean = operativeOrHost.trim().lowercase(Locale.US)
        val hw = runCatching { AppGraph.db.fleetDao().getHardware(clean) }.getOrNull()
        val endpoint = hw?.esp32Endpoint?.trim().orEmpty()

        // 1. Direct Tailnet/LAN HTTP JSON endpoint if configured on the ESP32
        if (endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
            val fast = AppGraph.http.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .build()
            val direct = runCatching {
                fast.newCall(Request.Builder().url(endpoint).get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) null else parseEsp32Json(clean, endpoint, resp.body?.string().orEmpty())
                }
            }.getOrNull()
            if (direct != null) return@withContext direct
        }

        // 2. Fallback: USB-serial / local mesh sensor & hardware RNG telemetry on demo-lab or demo-mcu
        val anchorHost = if (clean.contains("hibiki") || clean.contains("orbit")) "demo-mcu" else "demo-lab"
        val anchor = FleetRegistry.byHostname(anchorHost)
            ?: return@withContext Esp32Telemetry(false, clean, anchorHost, rawSummary = "Anchor $anchorHost not found")
        val prefs = AppGraph.preferences
        val port = prefs.fleetSshPort.first()
        val user = prefs.fleetAccountFor(anchor).first().ifBlank { anchor.defaultUser }
        val pass = FleetControlPlane.resolveSudoPassword(anchor.hostname, prefs.fleetSshPassword.first().takeIf { it.isNotBlank() })
        val key = prefs.fleetSshKey.first().trim().ifBlank { FleetKeyManager.readExistingPrivateKey(context) }.takeIf { it.isNotBlank() }

        val probeScript = """
            echo "ENTROPY_AVAIL=$(cat /proc/sys/kernel/random/entropy_avail 2>/dev/null || echo 0)"
            echo "SERIAL_DEVS=$(ls /dev/ttyUSB* /dev/ttyACM* 2>/dev/null | tr '\n' ' ')"
            echo "TEMP_RAW=$(cat /sys/class/thermal/thermal_zone0/temp 2>/dev/null || echo 0)"
        """.trimIndent()
        val res = FleetControlPlane.executeCommand(context, anchor, probeScript, user, pass, key, port)
        if (!res.isOnline) {
            return@withContext Esp32Telemetry(false, clean, anchor.hostname, rawSummary = "${anchor.hostname} unreachable: ${res.error}")
        }
        val kv = res.stdout.lines().mapNotNull { ln ->
            val idx = ln.indexOf('=')
            if (idx > 0) ln.substring(0, idx).trim() to ln.substring(idx + 1).trim() else null
        }.toMap()
        val tempRaw = kv["TEMP_RAW"]?.toDoubleOrNull() ?: 0.0
        val tempC = if (tempRaw > 1000) tempRaw / 1000.0 else tempRaw.takeIf { it > 0 }
        val entropyBits = kv["ENTROPY_AVAIL"]?.toDoubleOrNull()
        val serialDevs = kv["SERIAL_DEVS"].orEmpty().ifBlank { "no USB-UART attached" }
        Esp32Telemetry(
            ok = true,
            operativeName = clean,
            endpoint = "${anchor.hostname} (${anchor.ip})",
            tempC = tempC,
            entropyKbps = entropyBits,
            rawSummary = "Anchor ${anchor.hostname}: kernel entropy=${entropyBits?.toInt() ?: 0} bits • UART=[$serialDevs]" +
                (tempC?.let { " • thermal=${"%.1f".format(it)}°C" } ?: ""),
        )
    }

    fun parseEsp32Json(operative: String, endpoint: String, rawJson: String): Esp32Telemetry {
        val obj = JSONObject(rawJson)
        val temp = obj.optDouble("temp_c", obj.optDouble("temperature", Double.NaN)).takeIf { !it.isNaN() }
        val hum = obj.optDouble("humidity", Double.NaN).takeIf { !it.isNaN() }
        val ent = obj.optDouble("entropy_kbps", obj.optDouble("entropy", Double.NaN)).takeIf { !it.isNaN() }
        val relay = if (obj.has("relay")) obj.optBoolean("relay") else null
        val up = obj.optLong("uptime_s", -1L).takeIf { it >= 0 }
        return Esp32Telemetry(
            ok = true,
            operativeName = operative,
            endpoint = endpoint,
            tempC = temp,
            humidityPct = hum,
            entropyKbps = ent,
            relayOn = relay,
            uptimeSec = up,
            rawSummary = buildString {
                append("$operative @ $endpoint")
                temp?.let { append(" • ${"%.1f".format(it)}°C") }
                hum?.let { append(" • ${"%.0f".format(it)}% RH") }
                ent?.let { append(" • entropy ${"%.1f".format(it)} kb/s") }
                relay?.let { append(" • relay=${if (it) "ON" else "OFF"}") }
            },
        )
    }

    /**
     * Triggers an out-of-band physical Smart-PDU / Tasmota / Shelly / ESP32 ATX GPIO relay
     * configured on `FleetHardwareEntity.powerRelayUrl` (caller MUST gate behind BiometricGate!).
     */
    suspend fun triggerPhysicalPowerRelay(
        hostname: String,
        action: String = "cycle", // "on", "off", "cycle"
    ): String = withContext(Dispatchers.IO) {
        val hw = runCatching { AppGraph.db.fleetDao().getHardware(hostname.lowercase(Locale.US)) }.getOrNull()
        val baseUrl = hw?.powerRelayUrl?.trim().orEmpty()
        if (baseUrl.isBlank()) {
            return@withContext "⚠️ No physical Smart-PDU / ESP32 power relay URL configured for `$hostname`."
        }
        val targetUrl = if (baseUrl.contains("{action}")) baseUrl.replace("{action}", action)
        else "${baseUrl.trimEnd('/')}?action=$action"
        val client = AppGraph.http.newBuilder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
        val res = runCatching {
            client.newCall(Request.Builder().url(targetUrl).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                resp.body?.string().orEmpty().take(160)
            }
        }
        val ok = res.isSuccess
        FleetControlPlane.recordAudit(hostname, "oob_power_$action", targetUrl, if (ok) 0 else 1, res.getOrDefault(res.exceptionOrNull()?.message.orEmpty()))
        if (ok) "⚡ Physical relay `$action` executed for **$hostname**: ${res.getOrThrow().ifBlank { "OK" }}"
        else "⚠️ Relay failed for **$hostname**: ${res.exceptionOrNull()?.message}"
    }
}
