package com.chirasu.mimiai.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.chirasu.mimiai.agent.AutonomousSreEngine
import com.chirasu.mimiai.crypto.BiometricGate
import org.json.JSONObject

private val SreGreen = Color(0xFF00E676)
private val SreCyan = Color(0xFF00E5FF)
private val SreAmber = Color(0xFFFFB300)
private val SreRed = Color(0xFFFF5252)

@Composable
fun SrePlanCard(
    payloadJson: String,
    messageId: Long,
) {
    val context = LocalContext.current
    val obj = remember(payloadJson) { runCatching { JSONObject(payloadJson) }.getOrNull() } ?: return
    val planId = obj.optString("planId")
    val hostname = obj.optString("hostname")
    val title = obj.optString("title", "SRE Remediation Plan")
    val command = obj.optString("command")
    val verifyCmd = obj.optString("verifyCommand")
    val riskTier = obj.optString("riskTier", AutonomousSreEngine.RISK_TIER1_APPROVE)
    val status = obj.optString("status", AutonomousSreEngine.STATUS_PROPOSED)
    val outputLog = obj.optString("outputLog")
    val verifyOut = obj.optString("verificationOutput")

    val accent = when (status) {
        AutonomousSreEngine.STATUS_VERIFIED -> SreGreen
        AutonomousSreEngine.STATUS_FAILED, AutonomousSreEngine.STATUS_REJECTED -> SreRed
        AutonomousSreEngine.STATUS_EXECUTING -> SreCyan
        else -> if (riskTier == AutonomousSreEngine.RISK_TIER2_DESTRUCTIVE) SreRed else SreAmber
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = when (status) {
                        AutonomousSreEngine.STATUS_VERIFIED -> Icons.Rounded.CheckCircle
                        AutonomousSreEngine.STATUS_FAILED -> Icons.Rounded.ErrorOutline
                        else -> Icons.Rounded.Shield
                    },
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text("$title • $hostname", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Closed-Loop SRE • $riskTier • $status",
                        style = MaterialTheme.typography.labelSmall,
                        color = accent,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color(0xFF0A0E14),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("$ $command", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall, color = SreCyan)
                    if (verifyCmd.isNotBlank()) {
                        Text("✓ verify: $verifyCmd", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall, color = Color(0xFFB0BEC5))
                    }
                }
            }

            if (outputLog.isNotBlank()) {
                Text(
                    outputLog.take(600),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            if (verifyOut.isNotBlank()) {
                Text(
                    "Verification: $verifyOut",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (status == AutonomousSreEngine.STATUS_VERIFIED) SreGreen else SreAmber,
                )
            }

            if (status == AutonomousSreEngine.STATUS_EXECUTING) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = SreCyan)
                    Spacer(Modifier.width(8.dp))
                    Text("Executing over Hybrid-PQC SSH & verifying…", style = MaterialTheme.typography.labelSmall)
                }
            } else if (status == AutonomousSreEngine.STATUS_PROPOSED && planId.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            BiometricGate.authenticate(
                                context = context,
                                title = "Authorize SRE Remediation",
                                subtitle = "$hostname: $title",
                                sessionReuseTtlMs = 120_000L,
                                onSuccess = {
                                    AutonomousSreEngine.launchBiometricApprovedPlan(context, planId, messageId)
                                },
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.Fingerprint, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Authorize & Verify")
                    }
                    OutlinedButton(
                        onClick = { AutonomousSreEngine.rejectPlanAsync(planId, messageId) },
                    ) {
                        Text("Reject")
                    }
                }
            }
        }
    }
}
