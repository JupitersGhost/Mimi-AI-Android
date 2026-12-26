package com.chirasu.mimiai.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chirasu.mimiai.util.DevicePlatform

enum class MoeState {
    POLLING,
    SYNTHESIZING,
    SYNTHESIZED,
    NONE
}

data class MoeParsedInfo(
    val isMoe: Boolean,
    val state: MoeState,
    val nodeCount: Int,
    val nodes: List<String>,
    val cleanContent: String,
)

fun parseMoeInfo(raw: String): MoeParsedInfo {
    if (!raw.startsWith("[MOE:") && !raw.contains("[MOE:")) {
        // Also support legacy prefix if present
        if (raw.startsWith("✧ [MoE]")) {
            val lines = raw.lines()
            val contentLines = lines.filterNot { it.startsWith("✧ [MoE]") }
            return MoeParsedInfo(
                isMoe = true,
                state = if (contentLines.any { it.isNotBlank() }) MoeState.SYNTHESIZED else MoeState.POLLING,
                nodeCount = 3,
                nodes = listOf("GTX 1080 Ti", "RX 640", "Pixel Nano"),
                cleanContent = contentLines.joinToString("\n").trim(),
            )
        }
        return MoeParsedInfo(false, MoeState.NONE, 0, emptyList(), raw)
    }

    val match = Regex("\\[MOE:(POLLING|SYNTHESIZING|SYNTHESIZED)(?::([^\\]]+))?\\]").find(raw)
    if (match == null) return MoeParsedInfo(false, MoeState.NONE, 0, emptyList(), raw)

    val action = match.groupValues[1]
    val payload = match.groupValues.getOrNull(2).orEmpty()
    val clean = raw.replace(match.value, "").trimStart()

    val state = when (action) {
        "POLLING" -> MoeState.POLLING
        "SYNTHESIZING" -> MoeState.SYNTHESIZING
        "SYNTHESIZED" -> MoeState.SYNTHESIZED
        else -> MoeState.NONE
    }

    var count = 0
    val nodes = mutableListOf<String>()

    if (payload.isNotBlank()) {
        val parts = payload.split(":")
        if (state == MoeState.POLLING) {
            nodes.addAll(parts[0].split(",").map { it.trim() }.filter { it.isNotEmpty() })
            count = nodes.size
        } else {
            count = parts.getOrNull(0)?.toIntOrNull() ?: 0
            if (parts.size > 1) {
                nodes.addAll(parts[1].split(",").map { it.trim() }.filter { it.isNotEmpty() })
            }
        }
    }

    return MoeParsedInfo(
        isMoe = true,
        state = state,
        nodeCount = if (count > 0) count else nodes.size,
        nodes = nodes,
        cleanContent = clean,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MoeConsensusCard(
    state: MoeState,
    nodeCount: Int,
    nodes: List<String>,
    isStreaming: Boolean,
    modifier: Modifier = Modifier,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "moe_pulse")

    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "alpha_anim",
    )

    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0.95f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "scale_anim",
    )

    val isDone = state == MoeState.SYNTHESIZED && !isStreaming

    val gradientBrush = Brush.linearGradient(
        colors = listOf(
            MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.08f),
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        )
    )

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color.Transparent,
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .border(
                width = 1.dp,
                color = if (isDone) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
                else MaterialTheme.colorScheme.primary.copy(alpha = pulseAlpha * 0.7f),
                shape = RoundedCornerShape(14.dp),
            )
            .background(gradientBrush, RoundedCornerShape(14.dp)),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .scale(if (isDone) 1.0f else pulseScale)
                            .background(
                                color = if (isDone) MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                                else MaterialTheme.colorScheme.primary.copy(alpha = pulseAlpha * 0.3f),
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isDone) Icons.Rounded.CheckCircle else Icons.Rounded.Hub,
                            contentDescription = null,
                            tint = if (isDone) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(16.dp),
                        )
                    }

                    Spacer(Modifier.width(8.dp))

                    Column {
                        Text(
                            text = if (isDone) "✧ MoE Consensus Synthesized (◕‿◕)✨" else "✧ Mixture of Experts Consensus",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = when (state) {
                                MoeState.POLLING -> "Querying cluster neural nodes in parallel…"
                                MoeState.SYNTHESIZING -> "👑 Mimi (O1-000) synthesizing definitive response…"
                                MoeState.SYNTHESIZED -> if (isStreaming) "👑 Mimi streaming synthesized truth…" else "Verified across $nodeCount active nodes"
                                MoeState.NONE -> "Cluster consensus active"
                            },
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        )
                    }
                }

                if (!isDone) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .alpha(pulseAlpha)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                    )
                }
            }

            // Animated progress bar during polling or initial synthesis
            if (!isDone && (state == MoeState.POLLING || state == MoeState.SYNTHESIZING)) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }

            // Expert Node Badges
            val displayNodes = if (nodes.isNotEmpty()) nodes else listOf("GTX 1080 Ti", "RX 640", "ROG Ally", DevicePlatform.onboardRouteDisplayName)
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                displayNodes.forEach { node ->
                    MoeNodeChip(
                        name = node,
                        isActive = true,
                        isDone = isDone,
                        pulseAlpha = if (isDone) 1f else pulseAlpha,
                    )
                }
            }
        }
    }
}

@Composable
private fun MoeNodeChip(
    name: String,
    isActive: Boolean,
    isDone: Boolean,
    pulseAlpha: Float,
) {
    val cleanName = when {
        name.contains("1080", ignoreCase = true) -> "⚡ GTX 1080 Ti"
        name.contains("640", ignoreCase = true) || name.contains("Ayatoki", ignoreCase = true) -> "⚡ RX 640"
        name.contains("ROG", ignoreCase = true) -> "⚡ ROG Ally"
        name.contains("GGUF", ignoreCase = true) || name.contains("Local LLM", ignoreCase = true) -> DevicePlatform.moeLocalGgufChipLabel
        name.contains("Nano", ignoreCase = true) || name.contains("Pixel", ignoreCase = true) || name.contains("S25", ignoreCase = true) || name.contains("Galaxy", ignoreCase = true) || name.contains("Onboard", ignoreCase = true) -> DevicePlatform.moeOnboardChipLabel
        else -> "✦ $name"
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isDone) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        else MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
        border = androidx.compose.foundation.BorderStroke(
            0.5.dp,
            if (isDone) MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.primary.copy(alpha = pulseAlpha * 0.5f),
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(
                        if (isDone) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.tertiary.copy(alpha = pulseAlpha),
                        CircleShape,
                    )
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = cleanName,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
