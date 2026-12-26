package com.chirasu.mimiai.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.crypto.BiometricGate
import com.chirasu.mimiai.crypto.PqcCryptoEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PqcSecurityScreen(nav: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audit by AppGraph.pqcIdentity.audit.collectAsState()
    val peers by AppGraph.pqcIdentity.trustedPeers.collectAsState()
    val sudoStatus by AppGraph.sudoVault.status.collectAsState()
    val biometricLock by AppGraph.preferences.biometricLockEnabled.collectAsState(initial = false)
    val biometricGrace by AppGraph.preferences.biometricGraceSec.collectAsState(initial = 60)
    val syncHost by AppGraph.preferences.syncHost.collectAsState(initial = "demo-lab")
    val lastSyncSummary by AppGraph.preferences.lastSyncSummary.collectAsState(initial = "")
    val pqcAutoSync by AppGraph.preferences.pqcAutoSyncEnabled.collectAsState(initial = false)
    val pqcSyncPeerId by AppGraph.preferences.pqcSyncPeerId.collectAsState(initial = "")

    var peerCardInput by remember { mutableStateOf("") }
    var selfTestOutput by remember { mutableStateOf<String?>(null) }
    var runningTest by remember { mutableStateOf(false) }
    var mirrorSyncing by remember { mutableStateOf(false) }
    var mirrorStatus by remember { mutableStateOf<String?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Post-Quantum Security Fortress") },
                navigationIcon = {
                    IconButton(onClick = { nav.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                    }
                },
            )
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Spacer(Modifier.height(4.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.VerifiedUser, null, tint = Color(0xFF00E5FF))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "NIST FIPS 203 / 204 / 205 Active",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        AuditRow("Device Identity", audit.deviceId)
                        AuditRow("Hybrid KEM (FIPS 203)", audit.kemAlgorithm, audit.kemFingerprint)
                        AuditRow("Signatures (FIPS 204)", audit.sigAlgorithm, audit.mlDsaFingerprint)
                        AuditRow("Archival Root (FIPS 205)", audit.rootSigAlgorithm, audit.slhDsaFingerprint)
                        AuditRow(
                            "Hardware Keystore",
                            if (audit.strongBoxBacked) "Android StrongBox HSM"
                            else if (audit.hardwareBacked) "Android Keystore TEE"
                            else "Software",
                        )
                        AuditRow(
                            "Database at Rest",
                            audit.dbEncryptionDetail,
                            if (audit.dbEncryptedSqlCipher) "ENCRYPTED" else "FALLBACK",
                        )
                        AuditRow(
                            "PQC Sudo Vault",
                            "${sudoStatus.algorithm} (${sudoStatus.totalEntries} keys)",
                        )
                        AuditRow(
                            "Verified Signed Manifests",
                            "${audit.verifiedManifestsCount} verified artifacts",
                        )
                        if (audit.keyCreatedAtMs > 0L) {
                            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(audit.keyCreatedAtMs))
                            AuditRow("Identity Key Age", "Created $fmt")
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    if (runningTest) return@Button
                                    runningTest = true
                                    scope.launch {
                                        val report = withContext(Dispatchers.Default) {
                                            runLivePqcSelfTest()
                                        }
                                        selfTestOutput = report
                                        runningTest = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                enabled = !runningTest,
                            ) {
                                Icon(Icons.Rounded.Security, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (runningTest) "Testing…" else "Run PQC Self-Test")
                            }
                            OutlinedButton(
                                onClick = {
                                    BiometricGate.authenticate(
                                        context = context,
                                        title = "Rotate PQC Identity Keys",
                                        subtitle = "Generate fresh ML-KEM-1024, ML-DSA-65 & SLH-DSA keys",
                                        onSuccess = {
                                            scope.launch(Dispatchers.Default) {
                                                AppGraph.pqcIdentity.rotateIdentityKeys()
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(context, "Rotated all NIST PQC identity keys.", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        },
                                        onError = { msg ->
                                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        },
                                    )
                                },
                            ) {
                                Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Rotate")
                            }
                        }

                        selfTestOutput?.let { out ->
                            Surface(
                                color = Color(0xFF0A1622),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    out,
                                    modifier = Modifier.padding(10.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = Color(0xFF7CF7D4),
                                )
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Rounded.Lock, null, tint = Color(0xFF00E5FF))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Biometric App Lock", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text(
                                    "Require fingerprint or device unlock after leaving Mimi-AI",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = biometricLock,
                                onCheckedChange = { enabled ->
                                    scope.launch { AppGraph.preferences.setBiometricLockEnabled(enabled) }
                                },
                            )
                        }
                        if (biometricLock) {
                            Text("Lock Grace Timer", style = MaterialTheme.typography.labelMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0 to "Immediate", 60 to "1 min", 300 to "5 min", 900 to "15 min").forEach { (sec, label) ->
                                    FilterChip(
                                        selected = biometricGrace == sec,
                                        onClick = { scope.launch { AppGraph.preferences.setBiometricGraceSec(sec) } },
                                        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Sync, null, tint = Color(0xFF4ADE80))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "1-Tap PQC Mirror Sync (Merge)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Text(
                            "Conflict-safely merges chats, memories, and Knowledge Vault docs between your S25 Ultra and Pixel via Tailnet SFTP relay ($syncHost) using zero-knowledge MIMIPEER2 envelopes — no database server required.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (lastSyncSummary.isNotBlank()) {
                            Text(
                                "Last sync: $lastSyncSummary",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF7CF7D4),
                            )
                        }
                        if (peers.isEmpty()) {
                            Text(
                                "Pair your other phone below first to enable 1-Tap PQC Mirror Sync.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "Auto-Sync on Tailnet (30m + Reconnect)",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        "Automatically merges chats, Vault docs, fleet accounts & known hosts whenever Tailscale connects.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = pqcAutoSync,
                                    onCheckedChange = { on ->
                                        scope.launch {
                                            val chosenPeer = pqcSyncPeerId.ifBlank { peers.firstOrNull()?.deviceId.orEmpty() }
                                            if (chosenPeer.isNotBlank()) {
                                                AppGraph.preferences.setPqcSyncPeerId(chosenPeer)
                                            }
                                            AppGraph.preferences.setPqcAutoSyncEnabled(on)
                                            com.chirasu.mimiai.worker.PqcAutoSyncWorker.syncSchedule(context, on)
                                        }
                                    },
                                )
                            }
                            peers.forEach { peer ->
                                Button(
                                    enabled = !mirrorSyncing,
                                    onClick = {
                                        val relay = com.chirasu.mimiai.data.FleetRegistry.byHostname(syncHost)
                                            ?: com.chirasu.mimiai.data.FleetRegistry.ALL_NODES.firstOrNull()
                                        if (relay == null) {
                                            mirrorStatus = "No Tailnet relay node available."
                                            return@Button
                                        }
                                        mirrorSyncing = true
                                        mirrorStatus = "Merging & sealing for ${peer.displayName} via ${relay.hostname}…"
                                        scope.launch {
                                            AppGraph.preferences.setPqcSyncPeerId(peer.deviceId)
                                            val res = runCatching {
                                                com.chirasu.mimiai.util.TailnetSyncManager.mirrorSyncPqc(context, relay, peer.deviceId)
                                            }
                                            mirrorSyncing = false
                                            mirrorStatus = res.fold(
                                                onSuccess = { r ->
                                                    val mergedPart = if (r.pulledFromPeer && r.mergeStats != null) {
                                                        "Merged from ${r.senderId}: ${r.mergeStats.summary()}. "
                                                    } else "No newer peer inbox yet. "
                                                    "${mergedPart}Pushed ${(r.pushedBytes / 1024).coerceAtLeast(1)} KB PQC mailbox to ${r.relayHost}."
                                                },
                                                onFailure = { e -> "Mirror sync failed: ${e.message}" },
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Icon(Icons.Rounded.Sync, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (mirrorSyncing) "Syncing…" else "Mirror Sync with ${peer.displayName}")
                                }
                            }
                        }
                        mirrorStatus?.let { st ->
                            Text(
                                st,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Key, null, tint = Color(0xFF00E5FF))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "Zero-Knowledge Peer Pairing (S25 Ultra ↔ Pixel)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Text(
                            "Copy this device's public PQC Identity Card (ML-KEM-1024 + X25519 + ML-DSA-65 + SLH-DSA) and import it on your other phone for signed, quantum-safe Tailnet sync.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = {
                                val card = AppGraph.pqcIdentity.exportIdentityCard()
                                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cb.setPrimaryClip(ClipData.newPlainText("Mimi PQC Identity Card", card))
                                Toast.makeText(context, "Copied PQC Identity Card (${card.length} chars)", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.ContentCopy, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Copy My PQC Identity Card")
                        }

                        OutlinedTextField(
                            value = peerCardInput,
                            onValueChange = { peerCardInput = it },
                            label = { Text("Paste Peer MIMI_ID_V1: Card") },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 3,
                        )
                        Button(
                            onClick = {
                                val res = runCatching { AppGraph.pqcIdentity.importPeerCard(peerCardInput) }
                                res.onSuccess { peer ->
                                    peerCardInput = ""
                                    Toast.makeText(context, "Paired ${peer.displayName} (${peer.fingerprint})", Toast.LENGTH_LONG).show()
                                }.onFailure { e ->
                                    Toast.makeText(context, e.message ?: "Invalid card", Toast.LENGTH_LONG).show()
                                }
                            },
                            enabled = peerCardInput.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.PersonAdd, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Trust Paired Peer Device")
                        }
                    }
                }
            }

            if (peers.isNotEmpty()) {
                item {
                    Text(
                        "Trusted PQC Peer Devices (${peers.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                items(peers, key = { it.deviceId }) { peer ->
                    Card(shape = RoundedCornerShape(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Lock, null, tint = Color(0xFF4ADE80))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(peer.displayName, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${peer.deviceId} · ${peer.fingerprint}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { AppGraph.pqcIdentity.removePeer(peer.deviceId) }) {
                                Icon(Icons.Rounded.Delete, "Unpair")
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun AuditRow(label: String, value: String, badge: String? = null) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (badge != null) {
                Text(
                    badge,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFF00E5FF),
                )
            }
        }
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun runLivePqcSelfTest(): String {
    val msg = "Mimi-AI Quantum-Resistant Verification Payload".toByteArray(Charsets.UTF_8)
    val t0 = System.nanoTime()
    val kem = PqcCryptoEngine.generateHybridKemKeyPair()
    val enc = PqcCryptoEngine.hybridEncrypt(msg, kem.publicKey)
    val dec = PqcCryptoEngine.hybridDecrypt(enc, kem)
    val tKemMs = (System.nanoTime() - t0) / 1_000_000

    val t1 = System.nanoTime()
    val dsa = PqcCryptoEngine.generateMlDsaKeyPair()
    val sig = PqcCryptoEngine.signMlDsa(msg, dsa.privateKey)
    val dsaOk = PqcCryptoEngine.verifyMlDsa(msg, sig, dsa.publicKey)
    val tDsaMs = (System.nanoTime() - t1) / 1_000_000

    val t2 = System.nanoTime()
    val slh = PqcCryptoEngine.generateSlhDsaKeyPair()
    val slhSig = PqcCryptoEngine.signSlhDsa(msg, slh.privateKey)
    val slhOk = PqcCryptoEngine.verifySlhDsa(msg, slhSig, slh.publicKey)
    val tSlhMs = (System.nanoTime() - t2) / 1_000_000

    val kemOk = dec.contentEquals(msg)
    return buildString {
        appendLine("FIPS 203 ML-KEM-1024+X25519: ${if (kemOk) "PASS" else "FAIL"} (${tKemMs}ms, ct=${enc.size}B)")
        appendLine("FIPS 204 ML-DSA-65 Sign/Verify: ${if (dsaOk) "PASS" else "FAIL"} (${tDsaMs}ms, sig=${sig.size}B)")
        append("FIPS 205 SLH-DSA-128f Root Sig: ${if (slhOk) "PASS" else "FAIL"} (${tSlhMs}ms, sig=${slhSig.size}B)")
    }
}
