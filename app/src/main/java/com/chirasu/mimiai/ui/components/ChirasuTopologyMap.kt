package com.chirasu.mimiai.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.GppBad
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chirasu.mimiai.data.ChirasuCardDeck
import com.chirasu.mimiai.data.FleetNode
import com.chirasu.mimiai.data.ResidentRegistry
import com.chirasu.mimiai.network.PingResult
import com.chirasu.mimiai.network.SshCryptoInfo
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

private val TopoCyan = Color(0xFF00E5FF)
private val TopoTeal = Color(0xFF00E5B8)
private val TopoGreen = Color(0xFF00E676)
private val TopoPurple = Color(0xFFB388FF)
private val TopoRed = Color(0xFFFF5252)
private val TopoAmber = Color(0xFFFFB300)

data class TopologyNodeVisual(
    val hostname: String,
    val ip: String,
    val resident: String,
    val ring: Int, // 0 = Core/Bastion, 1 = AI Compute Cluster, 2 = Constellation Perimeter
    val online: Boolean?,
    val isPqc: Boolean,
    val isQuarantined: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChirasuTopologyMapCard(
    linuxNodes: List<FleetNode>,
    pingResults: Map<String, PingResult>,
    collectorOnlineByHost: Map<String, Boolean>,
    cryptoByHost: Map<String, SshCryptoInfo>,
    quarantinedHosts: Set<String>,
    sseConnected: Boolean,
    onOpenDirectOperativeChat: (String, String) -> Unit, // (hostname, residentName)
    onSummonToBridge: ((String, String) -> Unit)? = null, // (hostname, residentName)
    onOpenTerminalSftp: (FleetNode, Int) -> Unit,
    onWakeNode: (String) -> Unit,
    onToggleQuarantine: (String, Boolean) -> Unit,
    onLaunchWarRoom: () -> Unit,
) {
    val coreSet = remember { setOf("demo-headscale", "demo-nexus", "demo-bastion") }
    val aiSet = remember { setOf("demo-gpu-02", "demo-gpu-win", "demo-handheld", "demo-lab", "demo-pi5", "demo-search") }

    val visuals = remember(linuxNodes, pingResults, collectorOnlineByHost, cryptoByHost, quarantinedHosts) {
        val list = mutableListOf<TopologyNodeVisual>()
        // Include both flagship GPU workstations right in the AI Compute Ring!
        list += TopologyNodeVisual(
            hostname = "demo-gpu-02",
            ip = "100.64.99.26",
            resident = "Tessa (32B)",
            ring = 1,
            online = collectorOnlineByHost["demo-gpu-02"],
            isPqc = true,
            isQuarantined = "demo-gpu-02" in quarantinedHosts,
        )
        list += TopologyNodeVisual(
            hostname = "demo-gpu-win",
            ip = "100.64.99.24",
            resident = "Yui (1080 Ti)",
            ring = 1,
            online = collectorOnlineByHost["demo-gpu-win"],
            isPqc = false,
            isQuarantined = "demo-gpu-win" in quarantinedHosts,
        )
        linuxNodes.forEach { n ->
            val ring = when (n.hostname) {
                in coreSet -> 0
                in aiSet -> 1
                else -> 2
            }
            val online = collectorOnlineByHost[n.hostname] ?: pingResults[n.hostname]?.isReachable
            val pqc = cryptoByHost[n.hostname]?.isHybridPqc == true
            list += TopologyNodeVisual(
                hostname = n.hostname,
                ip = n.ip,
                resident = n.primaryResident,
                ring = ring,
                online = online,
                isPqc = pqc,
                isQuarantined = n.hostname in quarantinedHosts,
            )
        }
        list
    }

    var selectedHost by remember { mutableStateOf("demo-gpu-02") }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    fun computePositions(size: IntSize): Map<String, Offset> {
        if (size.width <= 0 || size.height <= 0) return emptyMap()
        val cx = size.width / 2f
        val cy = size.height / 2f
        val maxR = min(cx, cy) * 0.86f
        val out = LinkedHashMap<String, Offset>()
        listOf(0 to 0.20f, 1 to 0.50f, 2 to 0.88f).forEach { (ringIdx, frac) ->
            val group = visuals.filter { it.ring == ringIdx }
            val r = maxR * frac
            group.forEachIndexed { i, item ->
                val angle = (2.0 * PI * i / group.size.coerceAtLeast(1)) - (PI / 2.0)
                out[item.hostname] = Offset(
                    x = cx + (r * cos(angle)).toFloat(),
                    y = cy + (r * sin(angle)).toFloat(),
                )
            }
        }
        return out
    }

    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("CHIRASU Live Constellation Topology", fontWeight = FontWeight.Bold)
                    Text(
                        if (sseConnected) "⚡ Collector 2.0 SSE Live Stream • Tap any node"
                        else "Orbital Mesh (Core → AI Compute → Perimeter) • Tap any node",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (sseConnected) TopoCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = onLaunchWarRoom) {
                    Icon(Icons.Rounded.Groups, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("War Room", fontSize = 12.sp)
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(290.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF070B12)),
            ) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(visuals) {
                            detectTapGestures { tap ->
                                val positions = computePositions(size)
                                val nearest = positions.entries.minByOrNull { (_, pos) ->
                                    hypot(tap.x - pos.x, tap.y - pos.y)
                                }
                                if (nearest != null && hypot(tap.x - nearest.value.x, tap.y - nearest.value.y) <= 46f) {
                                    selectedHost = nearest.key
                                }
                            }
                        }
                ) {
                    val intSz = IntSize(size.width.toInt(), size.height.toInt())
                    canvasSize = intSz
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val maxR = min(cx, cy) * 0.86f
                    val positions = computePositions(intSz)

                    // Concentric orbital rings
                    listOf(0.20f, 0.50f, 0.88f).forEach { frac ->
                        drawCircle(
                            color = Color(0xFF1A2838),
                            radius = maxR * frac,
                            center = Offset(cx, cy),
                            style = Stroke(width = 1.2f),
                        )
                    }

                    // Mesh links from Core anchors to AI Compute & active nodes
                    val hubPos = positions["demo-nexus"] ?: Offset(cx, cy)
                    val bastionPos = positions["demo-bastion"] ?: Offset(cx, cy)
                    visuals.forEach { v ->
                        val pos = positions[v.hostname] ?: return@forEach
                        if (v.ring == 1) {
                            drawLine(
                                color = if (v.isPqc) TopoCyan.copy(alpha = 0.25f) else TopoPurple.copy(alpha = 0.20f),
                                start = bastionPos,
                                end = pos,
                                strokeWidth = 1.6f,
                            )
                        } else if (v.ring == 2 && v.online == true) {
                            drawLine(
                                color = TopoGreen.copy(alpha = 0.13f),
                                start = hubPos,
                                end = pos,
                                strokeWidth = 1.0f,
                            )
                        }
                    }

                    // Nodes
                    visuals.forEach { v ->
                        val pos = positions[v.hostname] ?: return@forEach
                        val isSelected = v.hostname == selectedHost
                        val dotColor = when {
                            v.isQuarantined -> TopoRed
                            v.online == false -> TopoRed.copy(alpha = 0.75f)
                            v.isPqc -> TopoCyan
                            v.hostname == "demo-gpu-02" -> TopoTeal
                            v.online == true -> TopoGreen
                            else -> TopoAmber.copy(alpha = 0.7f)
                        }
                        val baseRadius = when (v.ring) {
                            0 -> 11f
                            1 -> 9.5f
                            else -> 6.8f
                        }
                        if (isSelected) {
                            drawCircle(
                                color = dotColor.copy(alpha = 0.30f),
                                radius = baseRadius + 10f,
                                center = pos,
                            )
                            drawCircle(
                                color = Color.White,
                                radius = baseRadius + 4f,
                                center = pos,
                                style = Stroke(width = 2f),
                            )
                        }
                        drawCircle(color = dotColor, radius = baseRadius, center = pos)
                    }
                }
            }

            // Legend
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                LegendDot(TopoCyan, "ML-KEM PQC")
                LegendDot(TopoTeal, "Qwen3.6 32B")
                LegendDot(TopoGreen, "Online")
                LegendDot(TopoRed, "Offline / Quarantine")
            }

            // Selected Node Interactive Action Deck
            val sel = visuals.firstOrNull { it.hostname == selectedHost }
            if (sel != null) {
                val fleetNode = remember(sel.hostname, linuxNodes) {
                    linuxNodes.firstOrNull { it.hostname == sel.hostname }
                        ?: FleetNode(sel.hostname, sel.ip, "Workstation", listOf(sel.resident.substringBefore(" ")), "tessa")
                }
                val hostResidents = remember(sel.hostname) {
                    ChirasuCardDeck.residentsForHost(sel.hostname)
                }
                var selectedResidentId by remember(sel.hostname) {
                    mutableStateOf(hostResidents.firstOrNull()?.id ?: sel.resident)
                }
                val opProfile = remember(sel.hostname, selectedResidentId, hostResidents) {
                    hostResidents.firstOrNull { it.id == selectedResidentId }
                        ?: ResidentRegistry.byNameOrAlias(selectedResidentId)
                        ?: hostResidents.firstOrNull()
                }
                val activeAvatarRef = remember(sel.hostname, opProfile) {
                    when (opProfile?.id) {
                        "tessa" -> "res:tessa_avatar"
                        "mimi" -> "res:mimi_avatar"
                        "aoi" -> "res:aoi_avatar"
                        "yui" -> "res:yui_secretary"
                        null -> when (sel.hostname) {
                            "demo-gpu-02" -> "res:tessa_avatar"
                            "demo-handheld" -> "res:mimi_avatar"
                            "demo-pi5" -> "res:aoi_avatar"
                            "demo-gpu-win" -> "res:yui_secretary"
                            else -> "roster:${sel.resident.lowercase()}"
                        }
                        else -> "roster:${opProfile.id}"
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    tonalElevation = 3.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CharacterAvatar(
                                ref = activeAvatarRef,
                                size = 38.dp,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "${sel.hostname} (${sel.ip}) — ${opProfile?.fullName ?: sel.resident}",
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    buildString {
                                        append(if (sel.isQuarantined) "🚨 QUARANTINED" else if (sel.online == true) "🟢 ONLINE" else if (sel.online == false) "🔴 OFFLINE" else "⚪ UNPROBED")
                                        if (sel.isPqc) append(" • PQC ML-KEM-768")
                                        opProfile?.designation?.let { append(" • $it") }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (sel.isQuarantined) TopoRed else TopoCyan,
                                )
                            }
                        }

                        if (hostResidents.size > 1) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                hostResidents.forEach { res ->
                                    val chosen = res.id == opProfile?.id
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = if (chosen) TopoCyan.copy(alpha = 0.22f)
                                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                        onClick = { selectedResidentId = res.id },
                                    ) {
                                        Text(
                                            "${res.name} (${res.designation})",
                                            fontSize = 11.sp,
                                            fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal,
                                            color = if (chosen) TopoCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        }

                        val targetToken = opProfile?.id ?: sel.resident
                        val shortLabel = opProfile?.name ?: sel.resident.substringBefore(" ")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { onOpenDirectOperativeChat(sel.hostname, targetToken) }) {
                                Icon(Icons.AutoMirrored.Rounded.Chat, null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("1:1 Tab ($shortLabel)", fontSize = 11.sp)
                            }
                            if (onSummonToBridge != null) {
                                OutlinedButton(onClick = { onSummonToBridge(sel.hostname, targetToken) }) {
                                    Icon(Icons.Rounded.Groups, null, modifier = Modifier.size(15.dp), tint = TopoCyan)
                                    Spacer(Modifier.width(4.dp))
                                    Text("✦ Bridge ($shortLabel)", fontSize = 11.sp)
                                }
                            }
                            OutlinedButton(onClick = { onOpenTerminalSftp(fleetNode, 0) }) {
                                Icon(Icons.Rounded.Terminal, null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("PTY / SFTP", fontSize = 11.sp)
                            }
                            OutlinedButton(onClick = { onWakeNode(sel.hostname) }) {
                                Icon(Icons.Rounded.Bolt, null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("WoL Wake", fontSize = 11.sp)
                            }
                            OutlinedButton(
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = if (sel.isQuarantined) TopoGreen else TopoRed,
                                ),
                                onClick = { onToggleQuarantine(sel.hostname, !sel.isQuarantined) },
                            ) {
                                Icon(
                                    if (sel.isQuarantined) Icons.Rounded.PowerSettingsNew else Icons.Rounded.GppBad,
                                    null,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (sel.isQuarantined) "Lift Quarantine" else "Red-Alert Quarantine", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp)
    }
}
