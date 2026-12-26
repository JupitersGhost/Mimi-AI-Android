package com.chirasu.mimiai.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GppBad
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.crypto.BiometricGate
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.FleetRegistry
import com.chirasu.mimiai.data.ResidentRegistry
import com.chirasu.mimiai.network.FleetControlIntent
import com.chirasu.mimiai.network.FleetControlPlane
import com.chirasu.mimiai.network.FleetHostKeyStore
import com.chirasu.mimiai.network.FleetKeyManager
import com.chirasu.mimiai.network.FleetSshClient
import com.chirasu.mimiai.network.FleetSshPool
import com.chirasu.mimiai.network.FleetTroubleshooter
import com.chirasu.mimiai.network.InspectCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Cyberpunk styled telemetry HUD card rendered for `role = "fleet"` messages.
 * Displays live node status, resident persona, CPU load, RAM usage, and Tailnet latency.
 * Includes interactive first-connection password prompt to unlock & deploy passwordless SSH keys.
 */
@Composable
fun FleetStatusCard(payload: String, messageId: Long = -1L) {
    val parsed = remember(payload) { runCatching { JSONObject(payload) }.getOrNull() } ?: return
    if (parsed.optBoolean("sitrep", false)) {
        ConstellationSitRepCard(parsed, messageId)
        return
    }
    if (parsed.optBoolean("pqcAudit", false)) {
        ConstellationPqcAuditCard(parsed)
        return
    }
    if (parsed.optBoolean("updateSweep", false)) {
        ConstellationUpdateSweepCard(parsed, messageId)
        return
    }
    val action = parsed.optString("action", "probe")
    val inspectCategory = InspectCategory.fromAction(action)
    val isResidentRelay = action == FleetControlIntent.ACTION_RESIDENT_RELAY
    val isInvestigate = action == FleetControlIntent.ACTION_INVESTIGATE
    val isControlAction = action == "exec" || action == "reboot" || action == "shutdown" ||
        action == "update_check" || action == "update_apply" || action == "install_pkg" ||
        action == "pqc_audit" || isInvestigate || isResidentRelay || inspectCategory != null
    val awaitingConfirm = parsed.optBoolean("awaitingConfirm", false)
    val cancelled = parsed.optBoolean("cancelled", false)
    val hostKeyChanged = parsed.optBoolean("hostKeyChanged", false)
    val sudoRequired = parsed.optBoolean("sudoRequired", false)
    val inspectArg = parsed.optString("inspectArg", "")
    val residentName = parsed.optString("residentName", "")
    val residentDesignation = parsed.optString("residentDesignation", "")
    val residentReport = parsed.optString("residentReport", "")
    val directResident = parsed.optBoolean("directResident", false)
    val suggestedFixLabel = parsed.optString("suggestedFixLabel", "")
    val suggestedFixCmd = parsed.optString("suggestedFixCmd", "")
    val isExitNode = parsed.optBoolean("isExitNode", false)
    // Keep Comms Relay raw terminal collapsed by default since the resident's report renders inline
    var expanded by remember(action, awaitingConfirm, residentReport.isNotBlank()) {
        mutableStateOf(isControlAction && !awaitingConfirm && !(isResidentRelay && residentReport.isNotBlank()))
    }

    val nodeName = parsed.optString("node", "Unknown Node")
    val ip = parsed.optString("ip", "")
    val persona = parsed.optString("persona", "Resident")
    val command = parsed.optString("command", "")
    val summary = parsed.optString("summary", "")
    val exitCode = parsed.optInt("exitCode", -1)
    val durationMs = parsed.optLong("durationMs", 0L)
    val rebootState = parsed.optString("rebootState", "")
    val recoverySeconds = parsed.optInt("recoverySeconds", 0)
    val blockedReason = parsed.optString("blockedReason").takeIf { it.isNotBlank() }
    val osInfo = parsed.optString("osInfo", "")
    val kex = parsed.optString("kex", "")
    val pqcTier = parsed.optString("pqcTier", "")
    val sshPort = parsed.optInt("port", 22)
    val sshUser = parsed.optString("sshUser", "")
    val pending = parsed.optBoolean("pending", false)
    val vpnDisconnected = parsed.optBoolean("vpnDisconnected", false)
    val isOnline = parsed.optBoolean("online", false)
    val latencyMs = parsed.optLong("latencyMs", 0L)
    val uptime = parsed.optString("uptime", "")
    val loadAvg = parsed.optString("loadAvg", "")
    val memUsedMb = parsed.optLong("memUsedMb", 0L)
    val memTotalMb = parsed.optLong("memTotalMb", 0L)
    val memPct = parsed.optInt("memPct", 0)
    val diskUsed = parsed.optString("diskUsed", "")
    val diskTotal = parsed.optString("diskTotal", "")
    val diskPct = parsed.optInt("diskPct", 0)
    val error = parsed.optString("error").takeIf { it.isNotBlank() }
    val stderr = parsed.optString("stderr", "")
    val rawOutput = parsed.optString("rawOutput").takeIf { it.isNotBlank() }
    val isRebootInFlight = action == "reboot" && (rebootState == "DISPATCHED" || rebootState == "GOING_DOWN" || rebootState == "REBOOTING")
    val isPqcHybrid = pqcTier.startsWith("ML-KEM", true) || pqcTier.startsWith("SNTRUP", true)

    // Only a genuine auth failure gets the SSH first-connection box — a key-exchange mismatch,
    // TOFU pin mismatch, or timeout can't be fixed by typing a password.
    val isAuthPrompt = isOnline && !pending && !cancelled && !hostKeyChanged && !awaitingConfirm && !sudoRequired &&
        (parsed.optBoolean("authRequired", false) || error?.contains("SSH Auth required", ignoreCase = true) == true)
    // Sudo elevation prompt when SSH succeeded, but the command/inspection needed root privileges.
    val isSudoPrompt = isOnline && !pending && !cancelled && !hostKeyChanged && !awaitingConfirm && !isAuthPrompt && sudoRequired

    val accentGreen = Color(0xFF00E676)
    val accentCyan = Color(0xFF00E5FF)
    val accentAmber = Color(0xFFFFB300)
    val accentRed = Color(0xFFFF5252)

    val statusColor = when {
        vpnDisconnected || blockedReason != null || hostKeyChanged -> accentRed
        cancelled -> MaterialTheme.colorScheme.onSurfaceVariant
        awaitingConfirm -> accentAmber
        pending || isRebootInFlight -> accentCyan
        !isOnline -> accentRed
        isAuthPrompt || isSudoPrompt -> accentAmber
        error != null || (isControlAction && exitCode > 0) -> accentAmber
        else -> accentGreen
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = statusColor.copy(alpha = 0.6f),
                shape = RoundedCornerShape(14.dp)
            )
    ) {
        Column(Modifier.padding(12.dp)) {
            // Header Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(statusColor.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            vpnDisconnected -> Icons.Rounded.CloudOff
                            hostKeyChanged -> Icons.Rounded.GppBad
                            isAuthPrompt -> Icons.Rounded.VpnKey
                            isSudoPrompt -> Icons.Rounded.Lock
                            isResidentRelay -> Icons.Rounded.Hub
                            action == "pqc_audit" -> Icons.Rounded.Shield
                            isControlAction -> Icons.Rounded.Terminal
                            else -> Icons.Rounded.Lan
                        },
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = statusColor
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val actionPrefix = when {
                            isResidentRelay -> if (residentName.isNotBlank()) "COMMS // ${residentName.uppercase()} @ " else "COMMS // "
                            isInvestigate -> "INVESTIGATE // "
                            inspectCategory != null -> inspectCategory.cardPrefix
                            action == "exec" -> "EXEC // "
                            action == "reboot" -> "REBOOT // "
                            action == "shutdown" -> "SHUTDOWN // "
                            action == "update_check" -> "UPDATES // "
                            action == "update_apply" -> "UPGRADE // "
                            action == "install_pkg" -> "INSTALL // "
                            action == "pqc_audit" -> "PQC // "
                            else -> "✦ "
                        }
                        Text(
                            text = "$actionPrefix$nodeName",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "[$persona]",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = accentCyan
                        )
                        if (osInfo.isNotBlank() && osInfo != "Linux") {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "• $osInfo",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Text(
                        text = when {
                            vpnDisconnected -> "Tailscale VPN Disconnected • Connect VPN to reach node"
                            pending -> when {
                                isResidentRelay -> "Contacting ${residentName.ifBlank { persona }} on $ip" +
                                    (if (inspectArg.isNotBlank()) " (`$inspectArg`)" else "") + "…"
                                isInvestigate -> "Investigating " +
                                    (if (inspectArg.isNotBlank()) "`$inspectArg` on " else "") + "$ip…"
                                inspectCategory != null -> "Inspecting ${inspectCategory.chipLabel.lowercase()}" +
                                    (if (inspectArg.isNotBlank()) " ($inspectArg)" else "") + " on $ip…"
                                action == "exec" -> "Running `$command` on $ip…"
                                action == "reboot" -> "Preparing reboot for $ip…"
                                action == "shutdown" -> "Preparing graceful shutdown for $ip…"
                                action == "update_check" -> "Checking package updates on $ip…"
                                action == "update_apply" -> "Applying system updates on $ip…"
                                action == "install_pkg" -> "Installing `$command` on $ip…"
                                action == "pqc_audit" -> "Auditing Hybrid PQC KEX & host pin on $ip…"
                                else -> "Establishing secure Tailnet probe ($ip)..."
                            }
                            cancelled -> "Cancelled by user — no changes made on $nodeName."
                            awaitingConfirm -> summary.ifBlank { "Confirmation required before executing on $nodeName" }
                            hostKeyChanged -> "⚠ SSH host key mismatch (TOFU pin changed)"
                            blockedReason != null -> blockedReason
                            isRebootInFlight -> summary.ifBlank { "Rebooting $nodeName (${recoverySeconds}s elapsed) — polling Tailnet…" }
                            isSudoPrompt -> "$ip • Sudo password required (Enter below to elevate & retry)"
                            isControlAction && summary.isNotBlank() -> summary
                            !isOnline -> "Host Unreachable on $ip"
                            isAuthPrompt -> "$ip • SSH Password Required (Enter below to connect)"
                            error != null -> "$ip • $error"
                            else -> "$ip • Latency: ${latencyMs}ms • $uptime"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            vpnDisconnected || blockedReason != null || hostKeyChanged -> accentRed
                            cancelled -> MaterialTheme.colorScheme.onSurfaceVariant
                            awaitingConfirm -> accentAmber
                            isRebootInFlight -> accentCyan
                            !isOnline -> accentRed
                            isAuthPrompt || isSudoPrompt || error != null -> accentAmber
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                if (pqcTier.isNotBlank() && !pending && !awaitingConfirm && !cancelled) {
                    val pqcColor = if (isPqcHybrid) accentCyan else accentAmber
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = pqcColor.copy(alpha = 0.14f),
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        Text(
                            text = if (isPqcHybrid) "🛡 $pqcTier" else pqcTier,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 9.sp,
                            color = pqcColor,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                    }
                }

                if (isControlAction && !pending) {
                    val badgeText = when {
                        cancelled -> "CANCELLED"
                        awaitingConfirm -> "CONFIRM"
                        hostKeyChanged -> "PIN!"
                        blockedReason != null -> "BLOCKED"
                        isSudoPrompt -> "SUDO"
                        isResidentRelay -> if (directResident) "DIRECT" else "RELAY"
                        isInvestigate && exitCode == 0 -> "CHECKED"
                        action == "reboot" -> rebootState.ifBlank { "REBOOT" }
                        action == "shutdown" -> if (rebootState == "SHUTDOWN_DISPATCHED") "POWEROFF" else rebootState.ifBlank { "SHUTDOWN" }
                        exitCode == 0 -> "EXIT 0"
                        exitCode > 0 -> "EXIT $exitCode"
                        else -> "SSH"
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = statusColor.copy(alpha = 0.16f),
                        modifier = Modifier.padding(end = 6.dp)
                    ) {
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            color = statusColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                        )
                    }
                }

                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isRebootInFlight) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                    color = accentCyan,
                    trackColor = accentCyan.copy(alpha = 0.2f)
                )
            }

            // Inline Confirmation Gate for Chat-Triggered Reboots & Upgrades
            if (awaitingConfirm && !cancelled && messageId >= 0) {
                val nodeTarget = remember(nodeName, ip) {
                    FleetRegistry.ALL_NODES.firstOrNull { it.hostname == nodeName || it.ip == ip }
                        ?: FleetNode(nodeName, ip, "Linux", listOf(persona), sshUser.ifBlank { persona.substringBefore(',').trim().lowercase() }, isExitNode = isExitNode)
                }
                val scope = rememberCoroutineScope()
                val context = LocalContext.current
                var executingConfirm by remember(messageId) { mutableStateOf(false) }
                var authGateError by remember(messageId) { mutableStateOf<String?>(null) }

                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, (if (isExitNode) accentRed else accentAmber).copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            text = when (action) {
                                FleetControlIntent.ACTION_REBOOT ->
                                    "CONFIRM REBOOT // ${nodeTarget.hostname.uppercase()}" + if (isExitNode) " (EXIT NODE)" else ""
                                FleetControlIntent.ACTION_SHUTDOWN ->
                                    "CONFIRM SHUTDOWN // ${nodeTarget.hostname.uppercase()}" + if (isExitNode) " (EXIT NODE)" else ""
                                else ->
                                    "CONFIRM SYSTEM UPGRADE // ${nodeTarget.hostname.uppercase()}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = if (action == FleetControlIntent.ACTION_SHUTDOWN || (isExitNode && action == FleetControlIntent.ACTION_REBOOT)) accentRed else accentAmber
                        )
                        Text(
                            text = when (action) {
                                FleetControlIntent.ACTION_REBOOT ->
                                    if (isExitNode) "Warning: ${nodeTarget.hostname} is a Tailscale Exit Node. Rebooting will interrupt routed exit traffic until it recovers."
                                    else "Dispatches a graceful kernel reboot on ${nodeTarget.hostname} ($ip) and tracks Tailnet recovery."
                                FleetControlIntent.ACTION_SHUTDOWN ->
                                    if (isExitNode) "⚠ Warning: ${nodeTarget.hostname} is a Tailscale Exit Node. Shutting it down will cut routed exit traffic and keep the node offline until physically powered back on."
                                    else "⚠ Powers off ${nodeTarget.hostname} ($ip) completely. The machine will remain offline until turned back on manually or via Wake-on-LAN."
                                else ->
                                    "Applies unattended OS/package updates on ${nodeTarget.hostname} ($ip)."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val updated = JSONObject(payload)
                                            .put("awaitingConfirm", false)
                                            .put("cancelled", true)
                                            .put("summary", "Cancelled by user.")
                                        AppGraph.db.messageDao().updateContent(messageId, updated.toString())
                                    }
                                },
                                enabled = !executingConfirm,
                                modifier = Modifier.weight(1f)
                            ) { Text("Cancel") }
                            Button(
                                onClick = {
                                    authGateError = null
                                    val gateTitle = when (action) {
                                        FleetControlIntent.ACTION_REBOOT -> "Authorize Node Reboot"
                                        FleetControlIntent.ACTION_SHUTDOWN -> "Authorize Node Shutdown"
                                        else -> "Authorize System Upgrade"
                                    }
                                    BiometricGate.authenticate(
                                        context = context,
                                        title = gateTitle,
                                        subtitle = "Confirm privileged action on ${nodeTarget.hostname} ($ip)",
                                        sessionReuseTtlMs = 120_000L,
                                        onSuccess = {
                                            executingConfirm = true
                                            FleetControlPlane.launchConfirmedChatAction(
                                                context = context,
                                                messageRowId = messageId,
                                                node = nodeTarget,
                                                action = action,
                                                existingPayloadJson = payload,
                                            )
                                        },
                                        onError = { err -> authGateError = err },
                                    )
                                },
                                enabled = !executingConfirm,
                                colors = if (action == FleetControlIntent.ACTION_REBOOT || action == FleetControlIntent.ACTION_SHUTDOWN) {
                                    ButtonDefaults.buttonColors(containerColor = accentRed)
                                } else {
                                    ButtonDefaults.buttonColors()
                                },
                                modifier = Modifier.weight(1.2f)
                            ) {
                                if (executingConfirm) {
                                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(
                                    when (action) {
                                        FleetControlIntent.ACTION_REBOOT -> "Confirm Reboot"
                                        FleetControlIntent.ACTION_SHUTDOWN -> "Confirm Shutdown"
                                        else -> "Confirm Upgrade"
                                    }
                                )
                            }
                        }
                        if (!authGateError.isNullOrBlank()) {
                            Text(
                                text = "⚠ $authGateError",
                                style = MaterialTheme.typography.labelSmall,
                                color = accentRed,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                    }
                }
            }

            // TOFU Host-Key Mismatch Alert & Re-Trust Control
            if (hostKeyChanged && !pending) {
                val mismatch = remember(ip, sshPort) { FleetHostKeyStore.shared().getMismatchFor(ip, sshPort) }
                var pinResetStatus by remember(messageId) { mutableStateOf("") }
                val pinScope = rememberCoroutineScope()
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = accentRed.copy(alpha = 0.1f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, accentRed.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.GppBad, null, tint = accentRed, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "SSH HOST KEY CHANGED // TOFU ALERT",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = accentRed
                            )
                        }
                        Text(
                            text = "Connection to $nodeName ($ip) was aborted because its SSH host key no longer matches the pinned fingerprint. Only reset if you reinstalled or rotated keys on this node.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                        if (mismatch != null) {
                            Text(
                                text = "Pinned : ${mismatch.expectedType} ${mismatch.expectedFingerprint}\nSeen   : ${mismatch.actualType} ${mismatch.actualFingerprint}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                        Row(
                            modifier = Modifier.padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    pinScope.launch {
                                        withContext(Dispatchers.IO) {
                                            FleetHostKeyStore.shared().clearPinsForIp(ip)
                                            FleetSshPool.invalidateHost(ip)
                                            runCatching { AppGraph.pqcTunnels.invalidateHost(ip) }
                                        }
                                        pinResetStatus = "✓ Pin cleared — retry message to re-pin via TOFU."
                                    }
                                }
                            ) {
                                Text("Reset Host Pin", color = accentRed, style = MaterialTheme.typography.labelSmall)
                            }
                            if (pinResetStatus.isNotBlank()) {
                                Text(pinResetStatus, style = MaterialTheme.typography.labelSmall, color = accentGreen)
                            }
                        }
                    }
                }
            }

            // Interactive First-Connection Password Prompt
            if (isAuthPrompt) {
                val nodeTarget = remember(nodeName, ip) {
                    FleetRegistry.ALL_NODES.firstOrNull { it.hostname == nodeName || it.ip == ip }
                        ?: FleetNode(nodeName, ip, "Linux", listOf(persona), persona.substringBefore(',').trim().lowercase())
                }
                var userInput by remember(nodeTarget) { mutableStateOf(nodeTarget.defaultUser) }
                var passwordInput by remember { mutableStateOf("") }
                var passwordVisible by remember { mutableStateOf(false) }
                var isAuthenticating by remember { mutableStateOf(false) }
                var authFeedback by remember { mutableStateOf("") }
                val scope = rememberCoroutineScope()
                val context = LocalContext.current

                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, accentAmber.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.VpnKey, null, tint = accentAmber, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "MIMI AUTH // FIRST CONNECTION",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = accentAmber
                            )
                        }
                        Text(
                            text = "Authenticate on $nodeName as ${userInput.ifBlank { nodeTarget.defaultUser }} to automatically deploy passwordless key for Mimi:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 6.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = userInput,
                                onValueChange = { userInput = it },
                                label = { Text("User", style = MaterialTheme.typography.labelSmall) },
                                singleLine = true,
                                modifier = Modifier.weight(0.9f)
                            )
                            OutlinedTextField(
                                value = passwordInput,
                                onValueChange = { passwordInput = it },
                                label = { Text("SSH Password", style = MaterialTheme.typography.labelSmall) },
                                singleLine = true,
                                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                        Icon(
                                            if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1.1f)
                            )
                        }
                        Row(
                            modifier = Modifier.padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    if (passwordInput.isBlank()) return@Button
                                    isAuthenticating = true
                                    val targetUser = userInput.trim().ifBlank { nodeTarget.defaultUser }
                                    authFeedback = "Authenticating as $targetUser & deploying key..."
                                    scope.launch {
                                        val prefs = AppGraph.preferences
                                        val port = prefs.fleetSshPort.first()
                                        val keyInfo = FleetKeyManager.getOrGenerateKeyPair(context)

                                        // 1. Deploy key to node (verifies key-only login afterwards)
                                        val deployRes = FleetKeyManager.deployPublicKey(
                                            context = context,
                                            node = nodeTarget,
                                            password = passwordInput,
                                            port = port,
                                            username = targetUser
                                        )

                                        // 2. Only persist password/account when auth actually succeeded (never pollute vault/prefs with typos)
                                        if (deployRes.isSuccess) {
                                            prefs.setFleetSshPassword(passwordInput)
                                            prefs.setFleetNodeAccount(nodeTarget.hostname, targetUser)
                                            prefs.setFleetNodeKeyed(nodeTarget.hostname, true)
                                            withContext(Dispatchers.IO) {
                                                AppGraph.sudoVault.storePassword(nodeTarget.hostname, passwordInput)
                                            }
                                        }

                                        // 3. Re-run the original action (control command, deep inspect, or telemetry probe) with new credentials
                                        if (isControlAction && action != FleetControlIntent.ACTION_REBOOT && action != FleetControlIntent.ACTION_SHUTDOWN) {
                                            val rerun = when {
                                                isInvestigate || isResidentRelay -> {
                                                    val inv = FleetTroubleshooter.investigate(
                                                        context = context,
                                                        node = nodeTarget,
                                                        userQuestion = command,
                                                        serviceHint = inspectArg,
                                                        username = targetUser,
                                                        password = passwordInput,
                                                        privateKey = keyInfo.privateKey,
                                                        port = port,
                                                    )
                                                    FleetControlPlane.investigationToCommandResult(
                                                        inv = inv,
                                                        action = action,
                                                        commandLabel = command,
                                                        residentName = residentName,
                                                        residentDesignation = residentDesignation,
                                                        residentReport = residentReport,
                                                        directResident = directResident,
                                                    )
                                                }
                                                inspectCategory != null -> FleetControlPlane.runInspect(
                                                    context, nodeTarget, inspectCategory, inspectArg, targetUser, passwordInput, keyInfo.privateKey, port
                                                )
                                                action == FleetControlIntent.ACTION_EXEC -> FleetControlPlane.executeCommand(
                                                    context, nodeTarget, command, targetUser, passwordInput, keyInfo.privateKey, port
                                                )
                                                action == FleetControlIntent.ACTION_UPDATE_CHECK -> FleetControlPlane.runNodeUpdate(
                                                    context, nodeTarget, apply = false, targetUser, passwordInput, keyInfo.privateKey, port
                                                )
                                                action == FleetControlIntent.ACTION_UPDATE_APPLY -> FleetControlPlane.runNodeUpdate(
                                                    context, nodeTarget, apply = true, targetUser, passwordInput, keyInfo.privateKey, port
                                                )
                                                action == FleetControlIntent.ACTION_INSTALL_PKG -> FleetControlPlane.runNodeInstall(
                                                    context, nodeTarget, command, targetUser, passwordInput, keyInfo.privateKey, port
                                                )
                                                action == FleetControlIntent.ACTION_PQC_AUDIT -> FleetControlPlane.runPqcAudit(
                                                    context, nodeTarget, targetUser, passwordInput, keyInfo.privateKey, port
                                                )
                                                else -> null
                                            }
                                            isAuthenticating = false
                                            if (rerun != null && rerun.error == null) {
                                                authFeedback = "✓ Passwordless key deployed! Action completed."
                                                if (messageId >= 0) {
                                                    AppGraph.db.messageDao().updateContent(messageId, FleetControlPlane.toJson(rerun).toString())
                                                }
                                            } else {
                                                authFeedback = "Auth failed: ${rerun?.error ?: deployRes.exceptionOrNull()?.message}"
                                            }
                                        } else {
                                            val newTelemetry = FleetSshClient.probe(
                                                node = nodeTarget,
                                                username = targetUser,
                                                password = passwordInput,
                                                privateKey = keyInfo.privateKey,
                                                port = port,
                                                context = context
                                            )

                                            isAuthenticating = false
                                            if (newTelemetry.isOnline && newTelemetry.error == null) {
                                                authFeedback = "✓ Passwordless key deployed! Metrics refreshed."
                                                if (messageId >= 0) {
                                                    val updatedJson = JSONObject(payload)
                                                        .put("pending", false)
                                                        .put("online", true)
                                                        .put("authRequired", false)
                                                        .put("hostKeyChanged", false)
                                                        .put("uptime", newTelemetry.uptime)
                                                        .put("loadAvg", newTelemetry.loadAvg)
                                                        .put("load1", newTelemetry.load1)
                                                        .put("memUsedMb", newTelemetry.memUsedMb)
                                                        .put("memTotalMb", newTelemetry.memTotalMb)
                                                        .put("memPct", newTelemetry.memPct)
                                                        .put("diskUsed", newTelemetry.diskUsed)
                                                        .put("diskTotal", newTelemetry.diskTotal)
                                                        .put("diskPct", newTelemetry.diskPct)
                                                        .put("osInfo", newTelemetry.osInfo)
                                                        .put("kex", newTelemetry.kex)
                                                        .put("pqcTier", newTelemetry.pqcTier)
                                                        .put("port", newTelemetry.port)
                                                        .put("sshUser", targetUser)
                                                        .put("rawOutput", newTelemetry.rawOutput)
                                                    updatedJson.remove("error")
                                                    AppGraph.db.messageDao().updateContent(messageId, updatedJson.toString())
                                                }
                                            } else {
                                                authFeedback = "Auth failed: ${newTelemetry.error ?: deployRes.exceptionOrNull()?.message}"
                                            }
                                        }
                                    }
                                },
                                enabled = !isAuthenticating && passwordInput.isNotBlank()
                            ) {
                                if (isAuthenticating) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text("Unlock & Deploy Key")
                            }

                            if (authFeedback.isNotBlank()) {
                                Text(
                                    text = authFeedback,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (authFeedback.startsWith("✓")) accentGreen else accentAmber,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            // Interactive Sudo Elevation Prompt when a command/inspection needs root privileges
            if (isSudoPrompt && messageId >= 0) {
                val nodeTarget = remember(nodeName, ip) {
                    FleetRegistry.ALL_NODES.firstOrNull { it.hostname == nodeName || it.ip == ip }
                        ?: FleetNode(nodeName, ip, "Linux", listOf(persona), sshUser.ifBlank { persona.substringBefore(',').trim().lowercase() }, isExitNode = isExitNode)
                }
                val context = LocalContext.current
                var sudoPass by remember(messageId) { mutableStateOf("") }
                var sudoPassVisible by remember(messageId) { mutableStateOf(false) }
                var grantNopasswd by remember(messageId) { mutableStateOf(true) }
                var saveToNodeVault by remember(messageId) { mutableStateOf(true) }
                var saveFleetPass by remember(messageId) { mutableStateOf(false) }
                var isElevating by remember(messageId) { mutableStateOf(false) }
                val sudoRejected = stderr.contains("incorrect password", true) ||
                    stderr.contains("Sorry, try again", true) ||
                    stderr.contains("Authentication failed", true)

                LaunchedEffect(messageId) {
                    if (AppGraph.preferences.fleetSshPassword.first().isBlank()) {
                        saveFleetPass = true
                    }
                }

                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, (if (sudoRejected) accentRed else accentAmber).copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Lock, null, tint = if (sudoRejected) accentRed else accentAmber, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "SUDO ELEVATION // ${nodeTarget.hostname.uppercase()}",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = if (sudoRejected) accentRed else accentAmber
                            )
                        }
                        if (sudoRejected) {
                            Text(
                                text = "⚠ Sudo password was rejected — enter the correct password for ${sshUser.ifBlank { nodeTarget.defaultUser }}:",
                                style = MaterialTheme.typography.bodySmall,
                                color = accentRed,
                                modifier = Modifier.padding(top = 6.dp, bottom = 4.dp)
                            )
                        } else {
                            Text(
                                text = "This check on ${nodeTarget.hostname} needs sudo privileges for ${sshUser.ifBlank { nodeTarget.defaultUser }}. Enter password to elevate & retry:",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        }
                        OutlinedTextField(
                            value = sudoPass,
                            onValueChange = { sudoPass = it },
                            label = { Text("Sudo Password", style = MaterialTheme.typography.labelSmall) },
                            singleLine = true,
                            visualTransformation = if (sudoPassVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { sudoPassVisible = !sudoPassVisible }) {
                                    Icon(
                                        if (sudoPassVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { grantNopasswd = !grantNopasswd }
                                .padding(top = 4.dp)
                        ) {
                            Checkbox(
                                checked = grantNopasswd,
                                onCheckedChange = { grantNopasswd = it },
                                modifier = Modifier.size(32.dp)
                            )
                            Text(
                                text = "Grant Overseer NOPASSWD on ${nodeTarget.hostname} (skip future prompts)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { saveToNodeVault = !saveToNodeVault }
                        ) {
                            Checkbox(
                                checked = saveToNodeVault,
                                onCheckedChange = { saveToNodeVault = it },
                                modifier = Modifier.size(32.dp)
                            )
                            Text(
                                text = "Store in PQC Sudo Vault (ML-KEM-768) for ${nodeTarget.hostname}",
                                style = MaterialTheme.typography.labelSmall,
                                color = accentCyan
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { saveFleetPass = !saveFleetPass }
                        ) {
                            Checkbox(
                                checked = saveFleetPass,
                                onCheckedChange = { saveFleetPass = it },
                                modifier = Modifier.size(32.dp)
                            )
                            Text(
                                text = "Also save as fleet-wide default in PQC Vault",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    if (sudoPass.isBlank()) return@Button
                                    isElevating = true
                                    FleetControlPlane.launchSudoElevationRetry(
                                        context = context,
                                        messageRowId = messageId,
                                        node = nodeTarget,
                                        action = action,
                                        command = command,
                                        inspectArg = inspectArg,
                                        existingPayloadJson = payload,
                                        sudoPassword = sudoPass,
                                        grantOverseerNopasswd = grantNopasswd,
                                        saveAsFleetPassword = saveFleetPass,
                                        saveToNodePqcVault = saveToNodeVault,
                                    )
                                },
                                enabled = !isElevating && sudoPass.isNotBlank(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (isElevating) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(Modifier.width(6.dp))
                                } else {
                                    Icon(Icons.Rounded.Lock, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(if (grantNopasswd) "Elevate & Retry" else "One-Time Sudo & Retry")
                            }
                        }
                    }
                }
            }

            // Resident Operative Field Report Box (for Mimi-orchestrated Comms Relay)
            if (isResidentRelay && residentReport.isNotBlank() && !pending && !directResident) {
                val resProfile = remember(residentName) { ResidentRegistry.byNameOrAlias(residentName) }
                val resColor = remember(resProfile) { Color(resProfile?.accentColorHex ?: 0xFF00E5FF) }
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = resColor.copy(alpha = 0.08f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, resColor.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text(
                            text = buildString {
                                if (residentDesignation.isNotBlank()) append(residentDesignation).append(" • ")
                                append(residentName.ifBlank { persona }.uppercase())
                                append(" @ ").append(nodeName)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = resColor
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = residentReport,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            // One-Tap Gated Suggested Fix (offered when investigation/relay confirms a crashed unit/container)
            if (suggestedFixCmd.isNotBlank() && !pending && !cancelled && !hostKeyChanged && !isAuthPrompt && messageId >= 0) {
                val nodeTarget = remember(nodeName, ip) {
                    FleetRegistry.ALL_NODES.firstOrNull { it.hostname == nodeName || it.ip == ip }
                        ?: FleetNode(nodeName, ip, "Linux", listOf(persona), sshUser.ifBlank { persona.substringBefore(',').trim().lowercase() }, isExitNode = isExitNode)
                }
                val context = LocalContext.current
                var confirmFix by remember(messageId, suggestedFixCmd) { mutableStateOf(false) }
                var runningFix by remember(messageId, suggestedFixCmd) { mutableStateOf(false) }
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, accentAmber.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "SUGGESTED FIX // ${suggestedFixLabel.ifBlank { "Remediation" }}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = accentAmber
                            )
                            Text(
                                text = "$ $suggestedFixCmd",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(
                            onClick = {
                                if (!confirmFix) {
                                    confirmFix = true
                                } else {
                                    runningFix = true
                                    FleetControlPlane.launchSuggestedFix(
                                        context = context,
                                        messageRowId = messageId,
                                        node = nodeTarget,
                                        fixCommand = suggestedFixCmd,
                                        existingPayloadJson = payload,
                                    )
                                }
                            },
                            enabled = !runningFix,
                            colors = if (confirmFix) ButtonDefaults.buttonColors(containerColor = accentAmber, contentColor = Color.Black)
                                     else ButtonDefaults.buttonColors()
                        ) {
                            Text(
                                text = if (runningFix) "Running…" else if (confirmFix) "Confirm?" else "Run Fix",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }

            // Metrics Section (when online and not VPN-disconnected and not blocked by auth)
            if (isOnline && !vpnDisconnected && !isAuthPrompt) {
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // CPU Load Chip
                    if (loadAvg.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                            modifier = Modifier.weight(1f)
                        ) {
                            Column(Modifier.padding(8.dp)) {
                                Text(
                                    text = "CPU LOAD",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = loadAvg,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = accentGreen
                                )
                            }
                        }
                    }

                    // RAM Usage Chip
                    if (memTotalMb > 0L) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                            modifier = Modifier.weight(1f)
                        ) {
                            Column(Modifier.padding(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "RAM ($memPct%)",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = "${memUsedMb / 1024}G / ${memTotalMb / 1024}G",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 9.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = accentCyan
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                LinearProgressIndicator(
                                    progress = { (memPct / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(2.dp)),
                                    color = if (memPct > 85) accentRed else accentCyan,
                                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                                )
                            }
                        }
                    }

                    // Disk Usage Chip
                    if (diskTotal.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                            modifier = Modifier.weight(1f)
                        ) {
                            Column(Modifier.padding(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "DISK ($diskPct%)",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = "$diskUsed/$diskTotal",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 9.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = accentGreen
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                LinearProgressIndicator(
                                    progress = { (diskPct / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(2.dp)),
                                    color = if (diskPct > 90) accentRed else accentGreen,
                                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Expanded Terminal Diagnostic View
            AnimatedVisibility(visible = expanded) {
                Column(Modifier.padding(top = 10.dp)) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color.Black.copy(alpha = 0.85f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Rounded.Terminal,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = accentGreen
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = buildString {
                                        append("tailnet-ssh://")
                                        if (sshUser.isNotBlank()) append(sshUser).append('@')
                                        append(nodeName).append(':').append(sshPort)
                                        if (kex.isNotBlank()) append(" • ").append(kex)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    color = accentGreen
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = rawOutput ?: error ?: "No terminal output captured.",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = Color.White.copy(alpha = 0.85f)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Cyberpunk styled SitRep overview card summarizing the entire 27-node constellation grid.
 */
@Composable
fun ConstellationSitRepCard(parsed: JSONObject, messageId: Long = -1L) {
    var matrixExpanded by remember { mutableStateOf(false) }
    var unlockHost by remember(messageId) { mutableStateOf<String?>(null) }
    val context = LocalContext.current

    val pending = parsed.optBoolean("pending", false)
    val vpnDisconnected = parsed.optBoolean("vpnDisconnected", false)
    val totalNodes = parsed.optInt("totalNodes", 27)
    val onlineCount = parsed.optInt("onlineCount", 0)
    val offlineCount = parsed.optInt("offlineCount", 0)
    val pqcCount = parsed.optInt("pqcCount", 0)
    val avgLatencyMs = parsed.optLong("avgLatencyMs", 0L)
    val error = parsed.optString("error").takeIf { it.isNotBlank() }

    val alerts = remember(parsed) {
        val arr = parsed.optJSONArray("alerts") ?: org.json.JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it) }
    }
    val nodes = remember(parsed) {
        val arr = parsed.optJSONArray("nodes") ?: org.json.JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    val osCounts = remember(nodes) {
        nodes.mapNotNull { it.optString("osInfo").takeIf { s -> s.isNotBlank() && s != "Linux" } }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
    }

    val accentGreen = Color(0xFF00E676)
    val accentCyan = Color(0xFF00E5FF)
    val accentAmber = Color(0xFFFFB300)
    val accentRed = Color(0xFFFF5252)

    val borderColor = when {
        vpnDisconnected -> accentRed.copy(alpha = 0.7f)
        pending -> accentCyan.copy(alpha = 0.6f)
        offlineCount > 0 || alerts.isNotEmpty() -> accentAmber.copy(alpha = 0.7f)
        else -> accentGreen.copy(alpha = 0.6f)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, borderColor, RoundedCornerShape(14.dp))
    ) {
        Column(Modifier.padding(14.dp)) {
            // Header Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .background(borderColor.copy(alpha = 0.15f), CircleShape)
                            .border(1.dp, borderColor.copy(alpha = 0.4f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Hub,
                            contentDescription = "SitRep",
                            tint = borderColor,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "CONSTELLATION // SITREP",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = borderColor
                        )
                        Text(
                            text = "O1-000 OVERSEER SWEEP • $totalNodes NODES",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Status chip
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = borderColor.copy(alpha = 0.15f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, borderColor.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = when {
                            vpnDisconnected -> "TAILNET OFF"
                            pending -> "SWEEPING…"
                            offlineCount > 0 || alerts.isNotEmpty() -> "$onlineCount/$totalNodes ONLINE"
                            else -> "$totalNodes/$totalNodes ALL GREEN"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = borderColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (pending) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                    color = accentCyan,
                    trackColor = accentCyan.copy(alpha = 0.2f)
                )
                Text(
                    text = "Polling 27 machines over Headscale mesh…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp)
                )
            } else if (vpnDisconnected) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = error ?: "Tailscale VPN is disconnected. Reconnect to query the fleet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = accentRed
                )
            } else {
                // Key metrics row
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SitRepMetricBadge(
                        label = "REACHABLE",
                        value = "$onlineCount/$totalNodes",
                        color = if (offlineCount == 0) accentGreen else accentAmber,
                        modifier = Modifier.weight(1f)
                    )
                    SitRepMetricBadge(
                        label = "AVG PING",
                        value = if (avgLatencyMs > 0) "${avgLatencyMs}ms" else "—",
                        color = accentCyan,
                        modifier = Modifier.weight(1f)
                    )
                    if (pqcCount > 0) {
                        SitRepMetricBadge(
                            label = "PQC SSH",
                            value = "$pqcCount/$onlineCount",
                            color = accentCyan,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    SitRepMetricBadge(
                        label = "ALERTS",
                        value = "${alerts.size}",
                        color = if (alerts.isEmpty()) accentGreen else accentAmber,
                        modifier = Modifier.weight(1f)
                    )
                }

                // Alerts section
                if (alerts.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(accentAmber.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                            .border(1.dp, accentAmber.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "⚠ ATTENTION REQUIRED (${alerts.size})",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = accentAmber
                        )
                        alerts.forEach { a ->
                            Text(
                                text = "• ${a.optString("node")} (${a.optString("persona")}): ${a.optString("issue")}",
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                // Detected OS badges (Void, Fedora, Bazzite, Armbian, etc.)
                if (osCounts.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "OS:",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        osCounts.take(4).forEach { (os, count) ->
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Text(
                                    text = "$os: $count",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                // Expandable Full Grid Matrix
                if (nodes.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { matrixExpanded = !matrixExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (matrixExpanded) "Hide Full Grid Matrix" else "Show Full Grid Matrix ($totalNodes)",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = accentCyan
                        )
                        Icon(
                            imageVector = if (matrixExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = accentCyan,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    AnimatedVisibility(visible = matrixExpanded) {
                        Column(
                            modifier = Modifier.padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            nodes.forEach { n ->
                                val isOnline = n.optBoolean("online", false)
                                val hkChanged = n.optBoolean("hostKeyChanged", false)
                                val authReq = n.optBoolean("authRequired", false)
                                val hasErr = n.optString("error").isNotBlank()
                                val tier = n.optString("pqcTier", "")
                                val isPqc = tier.startsWith("ML-KEM", true) || tier.startsWith("SNTRUP", true)
                                val nodeColor = when {
                                    !isOnline || hkChanged -> accentRed
                                    authReq || hasErr -> accentAmber
                                    else -> accentGreen
                                }
                                val os = n.optString("osInfo").takeIf { s -> s.isNotBlank() && s != "Linux" }
                                val hostName = n.optString("node")
                                val canTapUnlock = isOnline && authReq && !hkChanged && messageId >= 0
                                Column(Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                                            .then(if (canTapUnlock) Modifier.clickable { unlockHost = if (unlockHost == hostName) null else hostName } else Modifier)
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                            Box(
                                                modifier = Modifier
                                                    .size(6.dp)
                                                    .background(nodeColor, CircleShape)
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = hostName,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                fontFamily = FontFamily.Monospace
                                            )
                                            Text(
                                                text = " (${n.optString("persona")})",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 10.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            if (os != null) {
                                                Text(
                                                    text = " • $os",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontSize = 9.sp,
                                                    color = accentCyan
                                                )
                                            }
                                        }

                                        Text(
                                            text = when {
                                                !isOnline -> "OFFLINE"
                                                hkChanged -> "PIN!"
                                                authReq -> "${n.optLong("latencyMs")}ms • KEY ▾"
                                                hasErr -> "${n.optLong("latencyMs")}ms • SSH"
                                                isPqc -> "🛡 ${n.optLong("latencyMs")}ms"
                                                else -> "${n.optLong("latencyMs")}ms"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            color = nodeColor,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }

                                    if (canTapUnlock && unlockHost == hostName) {
                                        val targetNode = remember(hostName) { FleetRegistry.byHostname(hostName) }
                                        var uUser by remember(hostName) { mutableStateOf(targetNode?.defaultUser.orEmpty()) }
                                        var uPass by remember(hostName) { mutableStateOf("") }
                                        var uVis by remember(hostName) { mutableStateOf(false) }
                                        var uBusy by remember(hostName) { mutableStateOf(false) }
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 4.dp, bottom = 2.dp)
                                                .border(1.dp, accentAmber.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                                        ) {
                                            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(
                                                    text = "UNLOCK SSH // ${hostName.uppercase()}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontWeight = FontWeight.Bold,
                                                    color = accentAmber
                                                )
                                                val rowErr = n.optString("error")
                                                if (rowErr.isNotBlank()) {
                                                    Text(rowErr, style = MaterialTheme.typography.labelSmall, color = accentRed)
                                                }
                                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    OutlinedTextField(
                                                        value = uUser,
                                                        onValueChange = { uUser = it },
                                                        label = { Text("User", style = MaterialTheme.typography.labelSmall) },
                                                        singleLine = true,
                                                        modifier = Modifier.weight(0.85f)
                                                    )
                                                    OutlinedTextField(
                                                        value = uPass,
                                                        onValueChange = { uPass = it },
                                                        label = { Text("Password", style = MaterialTheme.typography.labelSmall) },
                                                        singleLine = true,
                                                        visualTransformation = if (uVis) VisualTransformation.None else PasswordVisualTransformation(),
                                                        trailingIcon = {
                                                            IconButton(onClick = { uVis = !uVis }) {
                                                                Icon(if (uVis) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null, Modifier.size(16.dp))
                                                            }
                                                        },
                                                        modifier = Modifier.weight(1.15f)
                                                    )
                                                }
                                                Button(
                                                    onClick = {
                                                        if (uPass.isBlank()) return@Button
                                                        uBusy = true
                                                        FleetControlPlane.launchSweepUnlockNode(
                                                            context = context,
                                                            messageRowId = messageId,
                                                            hostname = hostName,
                                                            username = uUser,
                                                            sshPassword = uPass,
                                                            isUpdateSweep = false,
                                                            existingPayloadJson = parsed.toString(),
                                                        )
                                                        unlockHost = null
                                                    },
                                                    enabled = !uBusy && uPass.isNotBlank(),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Icon(Icons.Rounded.VpnKey, null, Modifier.size(14.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text("Deploy Key & Re-Probe", style = MaterialTheme.typography.labelSmall)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SitRepMetricBadge(
    label: String,
    value: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
        border = androidx.compose.foundation.BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = color
            )
        }
    }
}

/**
 * Cyberpunk styled Hybrid PQC & TOFU Audit HUD card summarizing post-quantum KEX coverage across
 * all 27 Constellation nodes and active Zero-Touch PQC HTTP tunnels.
 */
@Composable
fun ConstellationPqcAuditCard(parsed: JSONObject) {
    var matrixExpanded by remember { mutableStateOf(false) }

    val pending = parsed.optBoolean("pending", false)
    val vpnDisconnected = parsed.optBoolean("vpnDisconnected", false)
    val totalNodes = parsed.optInt("totalNodes", 27)
    val mlkemCount = parsed.optInt("mlkemCount", 0)
    val sntrupCount = parsed.optInt("sntrupCount", 0)
    val classicalCount = parsed.optInt("classicalCount", 0)
    val offlineCount = parsed.optInt("offlineCount", 0)
    val mismatchCount = parsed.optInt("mismatchCount", 0)
    val wrapMode = parsed.optString("wrapMode", "AUTO")
    val bastionHost = parsed.optString("bastionHost", "demo-bastion")
    val error = parsed.optString("error").takeIf { it.isNotBlank() }

    val nodes = remember(parsed) {
        val arr = parsed.optJSONArray("nodes") ?: org.json.JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it) }
    }
    val tunnels = remember(parsed) {
        val arr = parsed.optJSONArray("tunnels") ?: org.json.JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    val accentGreen = Color(0xFF00E676)
    val accentCyan = Color(0xFF00E5FF)
    val accentAmber = Color(0xFFFFB300)
    val accentRed = Color(0xFFFF5252)

    val pqcTotal = mlkemCount + sntrupCount
    val borderColor = when {
        vpnDisconnected || mismatchCount > 0 -> accentRed.copy(alpha = 0.75f)
        pending -> accentCyan.copy(alpha = 0.6f)
        classicalCount > 0 || offlineCount > 0 -> accentAmber.copy(alpha = 0.7f)
        else -> accentGreen.copy(alpha = 0.65f)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, borderColor, RoundedCornerShape(14.dp))
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .background(borderColor.copy(alpha = 0.15f), CircleShape)
                            .border(1.dp, borderColor.copy(alpha = 0.45f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (mismatchCount > 0) Icons.Rounded.GppBad else Icons.Rounded.Shield,
                            contentDescription = "PQC Audit",
                            tint = borderColor,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "HYBRID PQC // ZERO-TOUCH AUDIT",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = borderColor
                        )
                        Text(
                            text = "WRAP: $wrapMode" + if (bastionHost.isNotBlank()) " • BASTION: $bastionHost" else " • DIRECT ONLY",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = borderColor.copy(alpha = 0.15f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, borderColor.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = when {
                            vpnDisconnected -> "TAILNET OFF"
                            pending -> "AUDITING…"
                            mismatchCount > 0 -> "$mismatchCount PIN ALERT"
                            else -> "$pqcTotal/$totalNodes PQC"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = borderColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (pending) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                    color = accentCyan,
                    trackColor = accentCyan.copy(alpha = 0.2f)
                )
                Text(
                    text = "Inspecting ML-KEM-768 / SNTRUP761 negotiation & TOFU pins across $totalNodes nodes…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp)
                )
            } else if (vpnDisconnected) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = error ?: "Tailscale VPN is disconnected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = accentRed
                )
            } else {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SitRepMetricBadge("ML-KEM", "$mlkemCount", accentGreen, Modifier.weight(1f))
                    SitRepMetricBadge("SNTRUP", "$sntrupCount", accentCyan, Modifier.weight(1f))
                    SitRepMetricBadge(
                        "CLASSIC",
                        "$classicalCount",
                        if (classicalCount == 0) accentGreen else accentAmber,
                        Modifier.weight(1f)
                    )
                    SitRepMetricBadge(
                        "OFFLINE",
                        "$offlineCount",
                        if (offlineCount == 0) accentGreen else accentRed,
                        Modifier.weight(1f)
                    )
                }

                if (tunnels.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(accentCyan.copy(alpha = 0.08f), RoundedCornerShape(8.dp))
                            .border(1.dp, accentCyan.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "ACTIVE WRAPPED HTTP ROUTES (${tunnels.size})",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = accentCyan
                        )
                        tunnels.forEach { t ->
                            Text(
                                text = "• ${t.optString("target")} → ${t.optString("badge")}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                if (nodes.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { matrixExpanded = !matrixExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (matrixExpanded) "Hide Per-Node KEX Matrix" else "Show Per-Node KEX Matrix ($totalNodes)",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = accentCyan
                        )
                        Icon(
                            imageVector = if (matrixExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = accentCyan,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    AnimatedVisibility(visible = matrixExpanded) {
                        Column(
                            modifier = Modifier.padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            nodes.forEach { n ->
                                val isOnline = n.optBoolean("online", false)
                                val tier = n.optString("pqcTier", "")
                                val hkChanged = n.optBoolean("hostKeyChanged", false)
                                val pinned = n.optBoolean("pinned", false)
                                val isPqc = tier.startsWith("ML-KEM", true) || tier.startsWith("SNTRUP", true)
                                val rowColor = when {
                                    hkChanged -> accentRed
                                    !isOnline -> accentRed
                                    isPqc -> accentGreen
                                    else -> accentAmber
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                        Box(Modifier.size(6.dp).background(rowColor, CircleShape))
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = n.optString("node"),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            fontFamily = FontFamily.Monospace
                                        )
                                        if (pinned) {
                                            Text(
                                                text = " 📌",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 10.sp
                                            )
                                        }
                                    }
                                    Text(
                                        text = when {
                                            hkChanged -> "PIN MISMATCH!"
                                            !isOnline -> "OFFLINE"
                                            tier.isNotBlank() -> tier
                                            n.optBoolean("authRequired", false) -> "AUTH REQ"
                                            else -> "SSH ERR"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = rowColor
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Cyberpunk styled Fleet Update Sweep HUD card summarizing dry-run package update status across
 * all 27 Constellation nodes (`/updates all`).
 */
@Composable
fun ConstellationUpdateSweepCard(parsed: JSONObject, messageId: Long = -1L) {
    var matrixExpanded by remember { mutableStateOf(false) }
    var batchSudoOpen by remember(messageId) { mutableStateOf(false) }
    var activeRowHost by remember(messageId) { mutableStateOf<String?>(null) }
    var busyHosts by remember(messageId) { mutableStateOf<Set<String>>(emptySet()) }
    val context = LocalContext.current

    val pending = parsed.optBoolean("pending", false)
    val vpnDisconnected = parsed.optBoolean("vpnDisconnected", false)
    val totalNodes = parsed.optInt("totalNodes", 27)
    val upToDateCount = parsed.optInt("upToDateCount", 0)
    val pendingUpdateCount = parsed.optInt("pendingUpdateCount", 0)
    val sudoNeededCount = parsed.optInt("sudoNeededCount", 0)
    val offlineCount = parsed.optInt("offlineCount", 0)
    val error = parsed.optString("error").takeIf { it.isNotBlank() }

    val nodes = remember(parsed) {
        val arr = parsed.optJSONArray("nodes") ?: org.json.JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it) }
    }
    LaunchedEffect(parsed) {
        // Clear busy indicators whenever Room pushes updated sweep results
        busyHosts = emptySet()
    }

    val accentGreen = Color(0xFF00E676)
    val accentCyan = Color(0xFF00E5FF)
    val accentAmber = Color(0xFFFFB300)
    val accentRed = Color(0xFFFF5252)

    val borderColor = when {
        vpnDisconnected -> accentRed.copy(alpha = 0.75f)
        pending -> accentCyan.copy(alpha = 0.6f)
        pendingUpdateCount > 0 || sudoNeededCount > 0 || offlineCount > 0 -> accentAmber.copy(alpha = 0.7f)
        else -> accentGreen.copy(alpha = 0.65f)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, borderColor, RoundedCornerShape(14.dp))
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .background(borderColor.copy(alpha = 0.15f), CircleShape)
                            .border(1.dp, borderColor.copy(alpha = 0.45f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SystemUpdateAlt,
                            contentDescription = "Update Sweep",
                            tint = borderColor,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "CONSTELLATION // UPDATE SWEEP",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = borderColor
                        )
                        Text(
                            text = "DRY-RUN PACKAGE AUDIT • $totalNodes NODES",
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = borderColor.copy(alpha = 0.15f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, borderColor.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = when {
                            vpnDisconnected -> "TAILNET OFF"
                            pending -> "CHECKING…"
                            pendingUpdateCount > 0 -> "$pendingUpdateCount UPDATES"
                            else -> "$upToDateCount/$totalNodes CURRENT"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = borderColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (pending) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                    color = accentCyan,
                    trackColor = accentCyan.copy(alpha = 0.2f)
                )
                Text(
                    text = "Checking xbps, rpm-ostree, dnf, apt & pacman across $totalNodes nodes…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp)
                )
            } else if (vpnDisconnected) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = error ?: "Tailscale VPN is disconnected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = accentRed
                )
            } else {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SitRepMetricBadge(
                        "UPDATES",
                        "$pendingUpdateCount",
                        if (pendingUpdateCount == 0) accentGreen else accentAmber,
                        Modifier.weight(1f)
                    )
                    SitRepMetricBadge("CURRENT", "$upToDateCount", accentGreen, Modifier.weight(1f))
                    SitRepMetricBadge(
                        "SUDO",
                        "$sudoNeededCount",
                        if (sudoNeededCount == 0) accentCyan else accentAmber,
                        Modifier.weight(1f)
                    )
                    SitRepMetricBadge(
                        "OFFLINE",
                        "$offlineCount",
                        if (offlineCount == 0) accentGreen else accentRed,
                        Modifier.weight(1f)
                    )
                }

                // Batch sudo elevation shortcut when 1+ nodes need sudo
                if (sudoNeededCount > 0 && messageId >= 0) {
                    val sudoHosts = remember(nodes) {
                        nodes.filter { it.optBoolean("online", false) && it.optBoolean("sudoRequired", false) }
                            .map { it.optString("node") }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { batchSudoOpen = !batchSudoOpen },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Lock, null, tint = accentAmber, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (batchSudoOpen) "Hide Batch Sudo Prompt"
                                   else "Elevate All $sudoNeededCount SUDO Node(s)",
                            style = MaterialTheme.typography.labelSmall,
                            color = accentAmber
                        )
                    }
                    AnimatedVisibility(visible = batchSudoOpen) {
                        var bPass by remember(messageId) { mutableStateOf("") }
                        var bVis by remember(messageId) { mutableStateOf(false) }
                        var bGrant by remember(messageId) { mutableStateOf(true) }
                        var bSave by remember(messageId) { mutableStateOf(false) }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp)
                                .border(1.dp, accentAmber.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        ) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "BATCH SUDO // ${sudoHosts.joinToString(", ")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = accentAmber
                                )
                                OutlinedTextField(
                                    value = bPass,
                                    onValueChange = { bPass = it },
                                    label = { Text("Sudo password", style = MaterialTheme.typography.labelSmall) },
                                    singleLine = true,
                                    visualTransformation = if (bVis) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { bVis = !bVis }) {
                                            Icon(if (bVis) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null, Modifier.size(16.dp))
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { bGrant = !bGrant }) {
                                    Checkbox(checked = bGrant, onCheckedChange = { bGrant = it }, modifier = Modifier.size(28.dp))
                                    Text("Grant Overseer NOPASSWD on these nodes", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { bSave = !bSave }) {
                                    Checkbox(checked = bSave, onCheckedChange = { bSave = it }, modifier = Modifier.size(28.dp))
                                    Text("Save as encrypted fleet password", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Button(
                                    onClick = {
                                        if (bPass.isBlank() || sudoHosts.isEmpty()) return@Button
                                        busyHosts = busyHosts + sudoHosts
                                        batchSudoOpen = false
                                        FleetControlPlane.launchSweepUpdateAction(
                                            context = context,
                                            messageRowId = messageId,
                                            hostnames = sudoHosts,
                                            apply = false,
                                            sudoPassword = bPass,
                                            grantOverseerNopasswd = bGrant,
                                            saveAsFleetPassword = bSave,
                                            existingPayloadJson = parsed.toString(),
                                        )
                                    },
                                    enabled = bPass.isNotBlank() && busyHosts.isEmpty(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(if (bGrant) "Elevate & Re-Check All" else "One-Time Sudo & Re-Check All", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }

                if (nodes.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { matrixExpanded = !matrixExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (matrixExpanded) "Hide Per-Node Update Matrix" else "Show Per-Node Update Matrix ($totalNodes)",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = accentCyan
                        )
                        Icon(
                            imageVector = if (matrixExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = accentCyan,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    AnimatedVisibility(visible = matrixExpanded) {
                        Column(
                            modifier = Modifier.padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            nodes.forEach { n ->
                                val hostName = n.optString("node")
                                val isOnline = n.optBoolean("online", false)
                                val hasUpdates = n.optBoolean("hasUpdates", false)
                                val isCurrent = n.optBoolean("upToDate", false)
                                val sudoReq = n.optBoolean("sudoRequired", false)
                                val authReq = n.optBoolean("authRequired", false)
                                val rowBusy = hostName in busyHosts
                                val os = n.optString("osInfo", "").takeIf { it.isNotBlank() && it != "Linux" }
                                val actionable = isOnline && messageId >= 0 && (sudoReq || hasUpdates || authReq)
                                val rowColor = when {
                                    !isOnline -> accentRed
                                    rowBusy -> accentCyan
                                    hasUpdates || sudoReq || authReq -> accentAmber
                                    isCurrent -> accentGreen
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                                Column(Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                                            .then(if (actionable) Modifier.clickable { activeRowHost = if (activeRowHost == hostName) null else hostName } else Modifier)
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                            Box(Modifier.size(6.dp).background(rowColor, CircleShape))
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = hostName,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                fontFamily = FontFamily.Monospace
                                            )
                                            if (os != null) {
                                                Text(
                                                    text = " • $os",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontSize = 9.sp,
                                                    color = accentCyan
                                                )
                                            }
                                        }
                                        Text(
                                            text = when {
                                                !isOnline -> "OFFLINE"
                                                rowBusy -> "WORKING…"
                                                hasUpdates -> "UPDATES ▾"
                                                sudoReq -> "SUDO ▾"
                                                authReq -> "AUTH ▾"
                                                isCurrent -> "CURRENT"
                                                else -> "CHECKED"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = rowColor
                                        )
                                    }

                                    if (actionable && activeRowHost == hostName) {
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 4.dp, bottom = 2.dp)
                                                .border(1.dp, accentAmber.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                                        ) {
                                            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                val rowSummary = n.optString("summary")
                                                if (rowSummary.isNotBlank()) {
                                                    Text(rowSummary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                when {
                                                    sudoReq -> {
                                                        var rPass by remember(hostName, n) { mutableStateOf("") }
                                                        var rVis by remember(hostName) { mutableStateOf(false) }
                                                        var rGrant by remember(hostName) { mutableStateOf(true) }
                                                        val rowStderr = n.optString("stderr")
                                                        val rowRejected = rowStderr.contains("incorrect password", true) ||
                                                            rowStderr.contains("Sorry, try again", true) ||
                                                            rowStderr.contains("Authentication failed", true)
                                                        if (rowRejected) {
                                                            Text(
                                                                text = "⚠ Sudo password was rejected — please try again.",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = accentRed
                                                            )
                                                        }
                                                        OutlinedTextField(
                                                            value = rPass,
                                                            onValueChange = { rPass = it },
                                                            label = { Text("Sudo password for $hostName", style = MaterialTheme.typography.labelSmall) },
                                                            singleLine = true,
                                                            visualTransformation = if (rVis) VisualTransformation.None else PasswordVisualTransformation(),
                                                            trailingIcon = {
                                                                IconButton(onClick = { rVis = !rVis }) {
                                                                    Icon(if (rVis) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null, Modifier.size(16.dp))
                                                                }
                                                            },
                                                            modifier = Modifier.fillMaxWidth()
                                                        )
                                                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { rGrant = !rGrant }) {
                                                            Checkbox(checked = rGrant, onCheckedChange = { rGrant = it }, modifier = Modifier.size(28.dp))
                                                            Text("Grant Overseer NOPASSWD", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                        }
                                                        Button(
                                                            onClick = {
                                                                if (rPass.isBlank()) return@Button
                                                                busyHosts = busyHosts + hostName
                                                                activeRowHost = null
                                                                FleetControlPlane.launchSweepUpdateAction(
                                                                    context = context,
                                                                    messageRowId = messageId,
                                                                    hostnames = listOf(hostName),
                                                                    apply = false,
                                                                    sudoPassword = rPass,
                                                                    grantOverseerNopasswd = rGrant,
                                                                    saveAsFleetPassword = false,
                                                                    existingPayloadJson = parsed.toString(),
                                                                )
                                                            },
                                                            enabled = !rowBusy && rPass.isNotBlank(),
                                                            modifier = Modifier.fillMaxWidth()
                                                        ) {
                                                            Text(if (rGrant) "Elevate & Re-Check" else "One-Time Sudo & Re-Check", style = MaterialTheme.typography.labelSmall)
                                                        }
                                                    }
                                                    hasUpdates -> {
                                                        var confirmUpg by remember(hostName) { mutableStateOf(false) }
                                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                            OutlinedButton(
                                                                onClick = { activeRowHost = null },
                                                                modifier = Modifier.weight(1f)
                                                            ) { Text("Close", style = MaterialTheme.typography.labelSmall) }
                                                            Button(
                                                                onClick = {
                                                                    if (!confirmUpg) {
                                                                        confirmUpg = true
                                                                    } else {
                                                                        busyHosts = busyHosts + hostName
                                                                        activeRowHost = null
                                                                        FleetControlPlane.launchSweepUpdateAction(
                                                                            context = context,
                                                                            messageRowId = messageId,
                                                                            hostnames = listOf(hostName),
                                                                            apply = true,
                                                                            sudoPassword = null,
                                                                            grantOverseerNopasswd = true,
                                                                            saveAsFleetPassword = false,
                                                                            existingPayloadJson = parsed.toString(),
                                                                        )
                                                                    }
                                                                },
                                                                enabled = !rowBusy,
                                                                modifier = Modifier.weight(1.3f)
                                                            ) {
                                                                Text(if (confirmUpg) "Confirm Upgrade?" else "Upgrade $hostName", style = MaterialTheme.typography.labelSmall)
                                                            }
                                                        }
                                                    }
                                                    authReq -> {
                                                        val targetNode = remember(hostName) { FleetRegistry.byHostname(hostName) }
                                                        var aUser by remember(hostName) { mutableStateOf(targetNode?.defaultUser.orEmpty()) }
                                                        var aPass by remember(hostName) { mutableStateOf("") }
                                                        var aVis by remember(hostName) { mutableStateOf(false) }
                                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                            OutlinedTextField(
                                                                value = aUser,
                                                                onValueChange = { aUser = it },
                                                                label = { Text("User", style = MaterialTheme.typography.labelSmall) },
                                                                singleLine = true,
                                                                modifier = Modifier.weight(0.85f)
                                                            )
                                                            OutlinedTextField(
                                                                value = aPass,
                                                                onValueChange = { aPass = it },
                                                                label = { Text("Password", style = MaterialTheme.typography.labelSmall) },
                                                                singleLine = true,
                                                                visualTransformation = if (aVis) VisualTransformation.None else PasswordVisualTransformation(),
                                                                trailingIcon = {
                                                                    IconButton(onClick = { aVis = !aVis }) {
                                                                        Icon(if (aVis) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null, Modifier.size(16.dp))
                                                                    }
                                                                },
                                                                modifier = Modifier.weight(1.15f)
                                                            )
                                                        }
                                                        Button(
                                                            onClick = {
                                                                if (aPass.isBlank()) return@Button
                                                                busyHosts = busyHosts + hostName
                                                                activeRowHost = null
                                                                FleetControlPlane.launchSweepUnlockNode(
                                                                    context = context,
                                                                    messageRowId = messageId,
                                                                    hostname = hostName,
                                                                    username = aUser,
                                                                    sshPassword = aPass,
                                                                    isUpdateSweep = true,
                                                                    existingPayloadJson = parsed.toString(),
                                                                )
                                                            },
                                                            enabled = !rowBusy && aPass.isNotBlank(),
                                                            modifier = Modifier.fillMaxWidth()
                                                        ) {
                                                            Text("Unlock Key & Re-Check", style = MaterialTheme.typography.labelSmall)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
