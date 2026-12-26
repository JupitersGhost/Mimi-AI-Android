package com.chirasu.mimiai.util

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.CharacterEntity
import com.chirasu.mimiai.data.CharacterModeEntity
import com.chirasu.mimiai.data.ConversationEntity
import com.chirasu.mimiai.data.MemoryEntity
import com.chirasu.mimiai.data.MessageEntity
import com.chirasu.mimiai.data.RouteCapability
import com.chirasu.mimiai.data.RouteEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

object BackupManager {
    /**
     * 1 = original.
     * 2 = RouteEntity.capability, MessageEntity.imageRef, attachments folder.
     * 3 = MessageEntity.telemetryJson, MemoryEntity.isShared, ConversationEntity.pinnedDocIds,
     *     and decrypted Knowledge Vault docs (re-encrypted under the target device's PQC key on import/merge).
     * 4 = SSH TOFU host-key pins (`knownHostsTsv`), `fleetNodeAccounts`, `fleetKeyedNodes`,
     *     saved `fleetPlaybooks`, and recent `fleetAuditLog` entries for full Pixel <-> S25 Ultra Overseer parity.
     * 5 = Room v12 `fleetHardware` (WoL MACs, ESP32/relay URLs, GGUF dirs, RPC ports, quarantine flags)
     *     and Collector 2.0 HA / ntfy / Tier-0 SRE / GPU Auto-Wake preferences.
     * 6 = Room v13 Overseer Bridge fields (`isBridgeRoom`, `participantIds`, `banterLimit`, `bridgeAware`,
     *     and `speakerCharacterId` on messages).
     */
    const val BACKUP_VERSION = 6

    data class MergeStats(
        val conversationsAdded: Int = 0,
        val conversationsUpdated: Int = 0,
        val messagesAdded: Int = 0,
        val memoriesAdded: Int = 0,
        val charactersAdded: Int = 0,
        val vaultDocsAdded: Int = 0,
        val hostPinsAdded: Int = 0,
        val playbooksAdded: Int = 0,
    ) {
        fun summary(): String = buildList {
            if (conversationsAdded > 0) add("+$conversationsAdded chats")
            if (messagesAdded > 0) add("+$messagesAdded msgs")
            if (memoriesAdded > 0) add("+$memoriesAdded memories")
            if (vaultDocsAdded > 0) add("+$vaultDocsAdded vault docs")
            if (charactersAdded > 0) add("+$charactersAdded characters")
            if (hostPinsAdded > 0) add("+$hostPinsAdded SSH pins")
            if (playbooksAdded > 0) add("+$playbooksAdded playbooks")
        }.joinToString(", ").ifBlank { "Already up to date" }
    }

    suspend fun export(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        context.contentResolver.openOutputStream(uri)?.use { raw ->
            writeZipToStream(context, raw)
        } ?: error("Unable to open export destination")
    }

    /**
     * Streams the complete Mimi-AI backup archive directly to a temporary cache file (avoiding
     * large heap allocations when chat attachments grow large). Caller should delete the returned
     * file once transmitted.
     */
    suspend fun exportToFile(context: Context): File = withContext(Dispatchers.IO) {
        val out = File(context.cacheDir, "mimi_sync_export_${System.currentTimeMillis()}.zip")
        out.outputStream().buffered().use { writeZipToStream(context, it) }
        out
    }

    /** Produces the complete Mimi-AI backup archive in memory (used by encrypted cross-device Tailnet sync). */
    suspend fun exportToBytes(context: Context): ByteArray = withContext(Dispatchers.IO) {
        val tmp = exportToFile(context)
        try {
            tmp.readBytes()
        } finally {
            runCatching { tmp.delete() }
        }
    }

    private suspend fun writeZipToStream(context: Context, out: OutputStream) {
        val db = AppGraph.db
        val root = JSONObject()
        root.put("format", "Mimi-AI Phase 1")
        // v2 adds RouteEntity.capability and MessageEntity.imageRef, plus the attachments
        // folder. Both readers tolerate their absence, so a v1 archive still restores.
        root.put("version", BACKUP_VERSION)
        root.put("routes", JSONArray(db.routeDao().getAll().map(::routeJson)))
        root.put("characters", JSONArray(db.characterDao().getAll().map(::characterJson)))
        root.put("modes", JSONArray(db.characterDao().getAllModes().map(::modeJson)))
        root.put("conversations", JSONArray(db.conversationDao().getAll().map(::conversationJson)))
        root.put("messages", JSONArray(db.messageDao().getAll().map(::messageJson)))
        root.put("memories", JSONArray(db.memoryDao().getAll().map(::memoryJson)))
        val vaultDocs = runCatching { AppGraph.knowledgeVault.exportDecryptedDocs() }.getOrDefault(emptyList())
        root.put("knowledgeDocs", JSONArray(vaultDocs.map(::vaultDocJson)))
        root.put("knownHostsTsv", runCatching { com.chirasu.mimiai.network.FleetHostKeyStore.shared().exportTsv() }.getOrDefault(""))
        val fleetNodeAccounts = runCatching { AppGraph.preferences.fleetNodeAccounts.first() }.getOrDefault(emptyMap())
        root.put("fleetNodeAccounts", JSONObject().apply { fleetNodeAccounts.forEach { (k, v) -> put(k, v) } })
        val fleetKeyedNodes = runCatching { AppGraph.preferences.fleetKeyedNodes.first() }.getOrDefault(emptySet())
        root.put("fleetKeyedNodes", JSONArray(fleetKeyedNodes.sorted()))
        val playbooks = runCatching { db.fleetDao().getAllPlaybooks() }.getOrDefault(emptyList())
        root.put("fleetPlaybooks", JSONArray(playbooks.map(::playbookJson)))
        val hardwareRows = runCatching { db.fleetDao().getAllHardware() }.getOrDefault(emptyList())
        root.put("fleetHardware", JSONArray(hardwareRows.map(::hardwareJson)))
        val audits = runCatching { db.fleetDao().getRecentAuditLog(100) }.getOrDefault(emptyList())
        root.put("fleetAuditLog", JSONArray(audits.map(::auditJson)))
        root.put("preferences", JSONObject()
            .put("selectedCharacterId", AppGraph.preferences.selectedCharacterId.first())
            .put("lastConversationId", AppGraph.preferences.lastConversationId.first() ?: JSONObject.NULL)
            .put("notifyReplies", AppGraph.preferences.notifyReplies.first())
            .put("notificationPreview", AppGraph.preferences.notificationPreview.first())
            .put("autoMemory", AppGraph.preferences.autoMemory.first())
            .put("ttsEngine", AppGraph.preferences.ttsEngine.first() ?: JSONObject.NULL)
            .put("autoSpeak", AppGraph.preferences.autoSpeak.first())
            .put("sttOnDevice", AppGraph.preferences.sttOnDevice.first())
            .put("searchUrl", AppGraph.preferences.searchUrl.first())
            .put("searchMaxResults", AppGraph.preferences.searchMaxResults.first())
            .put("searchSnippetChars", AppGraph.preferences.searchSnippetChars.first())
            .put("promptOverride", AppGraph.preferences.promptOverride.first())
            .put("autoFailover", AppGraph.preferences.autoFailover.first())
            .put("fleetConfirmDestructive", AppGraph.preferences.fleetConfirmDestructive.first())
            .put("pqcWrapMode", AppGraph.preferences.pqcWrapMode.first())
            .put("pqcBastionHost", AppGraph.preferences.pqcBastionHost.first())
            .put("visionEnabled", AppGraph.preferences.visionEnabled.first())
            .put("visionRouteId", AppGraph.preferences.visionRouteId.first() ?: JSONObject.NULL)
            .put("visionModel", AppGraph.preferences.visionModel.first())
            .put("onboardVoiceName", AppGraph.preferences.onboardVoiceName.first() ?: JSONObject.NULL)
            .put("fleetSshPort", AppGraph.preferences.fleetSshPort.first())
            .put("fleetFullRootOverseer", AppGraph.preferences.fleetFullRootOverseer.first())
            .put("sreAutoHealTier0", AppGraph.preferences.sreAutoHealTier0.first())
            .put("overseerCollectorUrl", AppGraph.preferences.overseerCollectorUrl.first())
            .put("overseerSecondaryCollectorUrl", AppGraph.preferences.overseerSecondaryCollectorUrl.first())
            .put("overseerNtfyUrl", AppGraph.preferences.overseerNtfyUrl.first())
            .put("headscaleApiUrl", AppGraph.preferences.headscaleApiUrl.first())
            .put("autoWakeGpuRoutes", AppGraph.preferences.autoWakeGpuRoutes.first())
            .put("idleGpuSuspendMin", AppGraph.preferences.idleGpuSuspendMin.first())
            .put("fleetConfigRagAutoSync", AppGraph.preferences.fleetConfigRagAutoSync.first())
        )

        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("mimi-ai.json"))
            zip.write(root.toString(2).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            val avatarDir = File(context.filesDir, "avatars")
            avatarDir.listFiles()?.filter { it.isFile }?.forEach { file ->
                zip.putNextEntry(ZipEntry("avatars/${file.name}"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            // Chat attachments travel with the messages that reference them; without this a
            // restored conversation would show a broken image next to her reaction to it.
            val attachmentDir = File(context.filesDir, "attachments")
            attachmentDir.listFiles()?.filter { it.isFile }?.forEach { file ->
                zip.putNextEntry(ZipEntry("attachments/${file.name}"))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    suspend fun import(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.use { raw ->
            importFromStream(context, raw)
        } ?: error("Unable to open backup")
    }

    /** Restores a Mimi-AI backup archive directly from a disk file without loading the ZIP into RAM. */
    suspend fun importFromFile(context: Context, zipFile: File) = withContext(Dispatchers.IO) {
        zipFile.inputStream().buffered().use { raw ->
            importFromStream(context, raw)
        }
    }

    /** Restores a Mimi-AI backup archive from an in-memory `.zip` byte array. */
    suspend fun importFromBytes(context: Context, zipBytes: ByteArray) = withContext(Dispatchers.IO) {
        ByteArrayInputStream(zipBytes).use { raw ->
            importFromStream(context, raw)
        }
    }

    /**
     * Conflict-safe delta merge of a Mimi-AI backup/sync archive streamed from a file on disk.
     */
    suspend fun mergeFromFile(context: Context, zipFile: File): MergeStats = withContext(Dispatchers.IO) {
        zipFile.inputStream().buffered().use { raw ->
            mergeFromStream(context, raw)
        }
    }

    /**
     * Conflict-safe delta merge of a Mimi-AI backup/sync archive into THIS device's database.
     * Never wipes local chats, memories, or Knowledge Vault docs:
     * - Conversations: adds missing conversations; updates existing ones only if remote `updatedAt` is newer.
     * - Messages: adds remote messages not already present (matched by `(conversationId, role, createdAt, contentPrefix)`).
     * - Memories: deduplicates via [com.chirasu.mimiai.data.MemoryDeduplicator] per character / shared crew.
     * - Custom characters & modes: adds any missing IDs without clobbering local edits.
     * - Knowledge Vault docs: merges missing docs and re-encrypts them under THIS device's ML-KEM-1024 key.
     */
    suspend fun mergeFromBytes(context: Context, zipBytes: ByteArray): MergeStats = withContext(Dispatchers.IO) {
        ByteArrayInputStream(zipBytes).use { raw ->
            mergeFromStream(context, raw)
        }
    }

    private suspend fun mergeFromStream(context: Context, raw: InputStream): MergeStats = withContext(Dispatchers.IO) {
        var jsonText: String? = null
        val avatarDir = File(context.filesDir, "avatars").apply { mkdirs() }
        val attachmentDir = File(context.filesDir, "attachments").apply { mkdirs() }
        ZipInputStream(raw).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                when {
                    entry.name == "mimi-ai.json" -> jsonText = zip.readBytes().toString(Charsets.UTF_8)
                    entry.name.startsWith("avatars/") && !entry.isDirectory -> {
                        val dst = File(avatarDir, File(entry.name).name)
                        if (!dst.exists()) dst.outputStream().use { zip.copyTo(it) }
                    }
                    entry.name.startsWith("attachments/") && !entry.isDirectory -> {
                        val dst = File(attachmentDir, File(entry.name).name)
                        if (!dst.exists()) dst.outputStream().use { zip.copyTo(it) }
                    }
                }
                zip.closeEntry()
            }
        }
        val root = JSONObject(jsonText ?: error("Sync payload is missing mimi-ai.json"))
        val version = root.optInt("version")
        require(version in 1..BACKUP_VERSION) { "Unsupported backup version: $version" }

        val incomingChars = root.getJSONArray("characters").mapObjects(::characterFromJson)
        val incomingModes = root.getJSONArray("modes").mapObjects(::modeFromJson)
        val incomingConvs = root.getJSONArray("conversations").mapObjects(::conversationFromJson)
        val incomingMsgs = root.getJSONArray("messages").mapObjects(::messageFromJson)
        val incomingMems = root.getJSONArray("memories").mapObjects(::memoryFromJson)
        val incomingVaultDocs = root.optJSONArray("knowledgeDocs")?.mapObjects(::vaultDocFromJson).orEmpty()
        val incomingKnownHostsTsv = root.optString("knownHostsTsv", "")
        val incomingPlaybooks = root.optJSONArray("fleetPlaybooks")?.mapObjects(::playbookFromJson).orEmpty()
        val incomingNodeAccounts = root.optJSONObject("fleetNodeAccounts")?.let { obj ->
            buildMap<String, String> {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k)
                    if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                }
            }
        }.orEmpty()
        val incomingKeyedNodes = root.optJSONArray("fleetKeyedNodes")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }.toSet()
        }.orEmpty()

        val db = AppGraph.db
        var charsAdded = 0
        var convsAdded = 0
        var convsUpdated = 0
        var msgsAdded = 0
        var memsAdded = 0

        db.withTransaction {
            val existingCharIds = db.characterDao().getAll().map { it.id }.toHashSet()
            incomingChars.forEach { c ->
                if (c.id !in existingCharIds) {
                    db.characterDao().upsert(c)
                    charsAdded++
                }
            }
            val existingModeIds = db.characterDao().getAllModes().map { it.id }.toHashSet()
            incomingModes.forEach { m ->
                if (m.id !in existingModeIds) {
                    db.characterDao().upsertMode(m)
                }
            }

            val existingConvs = db.conversationDao().getAll().associateBy { it.id }
            incomingConvs.forEach { c ->
                val local = existingConvs[c.id]
                if (local == null) {
                    db.conversationDao().upsert(c)
                    convsAdded++
                } else if (c.updatedAt > local.updatedAt) {
                    val mergedPinned = (local.pinnedDocIds.split(",") + c.pinnedDocIds.split(","))
                        .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")
                    db.conversationDao().upsert(
                        local.copy(
                            title = if (local.title == "New Chat" && c.title != "New Chat") c.title else local.title,
                            updatedAt = c.updatedAt,
                            summary = if (c.summary.length > local.summary.length) c.summary else local.summary,
                            pinned = local.pinned || c.pinned,
                            pinnedDocIds = mergedPinned,
                        )
                    )
                    convsUpdated++
                }
            }

            val existingMessages = db.messageDao().getAll()
            val msgFingerprints = existingMessages.map { m ->
                "${m.conversationId}|${m.role}|${m.createdAt / 1000L}|${m.content.trim().take(120)}"
            }.toHashSet()
            val newMsgs = incomingMsgs.filter { m ->
                val fp = "${m.conversationId}|${m.role}|${m.createdAt / 1000L}|${m.content.trim().take(120)}"
                msgFingerprints.add(fp)
            }.map { it.copy(id = 0, isStreaming = false) }
            if (newMsgs.isNotEmpty()) {
                db.messageDao().insertAll(newMsgs)
                msgsAdded = newMsgs.size
            }

            val existingMems = db.memoryDao().getAll()
            val memTextsByChar = existingMems.groupBy { it.characterId }.mapValues { (_, list) ->
                list.map { it.text }.toMutableList()
            }.toMutableMap()
            val sharedTexts = existingMems.filter { it.isShared }.map { it.text }.toMutableList()
            val newMems = mutableListOf<MemoryEntity>()
            for (mem in incomingMems) {
                val pool = if (mem.isShared) sharedTexts else memTextsByChar.getOrPut(mem.characterId) { mutableListOf() }
                if (!com.chirasu.mimiai.data.MemoryDeduplicator.isNearDuplicate(mem.text, pool)) {
                    pool.add(mem.text)
                    newMems.add(mem.copy(id = 0))
                }
            }
            if (newMems.isNotEmpty()) {
                db.memoryDao().insertAll(newMems)
                memsAdded = newMems.size
            }
        }

        val vaultAdded = runCatching { AppGraph.knowledgeVault.mergeDecryptedDocs(incomingVaultDocs) }.getOrDefault(0)
        val pinsAdded = if (incomingKnownHostsTsv.isNotBlank()) {
            runCatching { com.chirasu.mimiai.network.FleetHostKeyStore.shared().mergeTsv(incomingKnownHostsTsv) }.getOrDefault(0)
        } else 0
        if (incomingNodeAccounts.isNotEmpty()) {
            runCatching { AppGraph.preferences.mergeFleetNodeAccounts(incomingNodeAccounts) }
        }
        if (incomingKeyedNodes.isNotEmpty()) {
            runCatching { AppGraph.preferences.mergeFleetKeyedNodes(incomingKeyedNodes) }
        }
        var playbooksAdded = 0
        if (incomingPlaybooks.isNotEmpty()) {
            runCatching {
                val existingIds = db.fleetDao().getAllPlaybooks().map { it.id }.toHashSet()
                incomingPlaybooks.filter { it.id !in existingIds }.forEach { pb ->
                    db.fleetDao().upsertPlaybook(pb)
                    playbooksAdded++
                }
            }
        }
        root.optJSONArray("fleetHardware")?.mapObjects(::hardwareFromJson)?.takeIf { it.isNotEmpty() }?.let { incomingHw ->
            runCatching {
                val existingHw = db.fleetDao().getAllHardware().associateBy { it.hostname }
                incomingHw.forEach { hw ->
                    val local = existingHw[hw.hostname]
                    if (local == null || hw.updatedAt > local.updatedAt || (local.macAddress.isBlank() && hw.macAddress.isNotBlank())) {
                        db.fleetDao().upsertHardware(hw)
                    }
                }
            }
        }
        AppGraph.seed()
        MergeStats(
            conversationsAdded = convsAdded,
            conversationsUpdated = convsUpdated,
            messagesAdded = msgsAdded,
            memoriesAdded = memsAdded,
            charactersAdded = charsAdded,
            vaultDocsAdded = vaultAdded,
            hostPinsAdded = pinsAdded,
            playbooksAdded = playbooksAdded,
        )
    }

    private suspend fun importFromStream(context: Context, raw: InputStream) {
        var jsonText: String? = null
        val avatarDir = File(context.filesDir, "avatars").apply { mkdirs() }
        val attachmentDir = File(context.filesDir, "attachments").apply { mkdirs() }
        ZipInputStream(raw).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                when {
                    entry.name == "mimi-ai.json" -> jsonText = zip.readBytes().toString(Charsets.UTF_8)
                    entry.name.startsWith("avatars/") && !entry.isDirectory -> {
                        val safeName = File(entry.name).name
                        File(avatarDir, safeName).outputStream().use { zip.copyTo(it) }
                    }
                    entry.name.startsWith("attachments/") && !entry.isDirectory -> {
                        val safeName = File(entry.name).name
                        File(attachmentDir, safeName).outputStream().use { zip.copyTo(it) }
                    }
                }
                zip.closeEntry()
            }
        }
        val root = JSONObject(jsonText ?: error("Backup is missing mimi-ai.json"))
        val version = root.optInt("version")
        require(version in 1..BACKUP_VERSION) { "Unsupported backup version: $version" }

        val routes = root.getJSONArray("routes").mapObjects(::routeFromJson)
        val characters = root.getJSONArray("characters").mapObjects(::characterFromJson)
        val modes = root.getJSONArray("modes").mapObjects(::modeFromJson)
        val conversations = root.getJSONArray("conversations").mapObjects(::conversationFromJson)
        val messages = root.getJSONArray("messages").mapObjects(::messageFromJson)
        val memories = root.getJSONArray("memories").mapObjects(::memoryFromJson)
        val vaultDocs = root.optJSONArray("knowledgeDocs")?.mapObjects(::vaultDocFromJson).orEmpty()

        val db = AppGraph.db
        db.withTransaction {
            db.messageDao().clearAll()
            db.memoryDao().clearAll()
            db.conversationDao().clearAll()
            db.characterDao().clearModes()
            db.characterDao().clearCharacters()
            db.routeDao().clearAll()
            db.routeDao().upsertAll(routes)
            db.characterDao().upsertAll(characters)
            db.characterDao().upsertModes(modes)
            conversations.forEach { db.conversationDao().upsert(it) }
            db.messageDao().insertAll(messages)
            db.memoryDao().insertAll(memories)
        }
        if (vaultDocs.isNotEmpty()) {
            runCatching { AppGraph.knowledgeVault.mergeDecryptedDocs(vaultDocs) }
        }
        val knownHostsTsv = root.optString("knownHostsTsv", "")
        if (knownHostsTsv.isNotBlank()) {
            runCatching { com.chirasu.mimiai.network.FleetHostKeyStore.shared().mergeTsv(knownHostsTsv) }
        }
        root.optJSONObject("fleetNodeAccounts")?.let { obj ->
            val map = buildMap<String, String> {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k)
                    if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                }
            }
            if (map.isNotEmpty()) runCatching { AppGraph.preferences.mergeFleetNodeAccounts(map) }
        }
        root.optJSONArray("fleetKeyedNodes")?.let { arr ->
            val set = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }.toSet()
            if (set.isNotEmpty()) runCatching { AppGraph.preferences.mergeFleetKeyedNodes(set) }
        }
        root.optJSONArray("fleetPlaybooks")?.mapObjects(::playbookFromJson)?.takeIf { it.isNotEmpty() }?.let { pbs ->
            runCatching { db.fleetDao().upsertPlaybooks(pbs) }
        }
        root.optJSONArray("fleetHardware")?.mapObjects(::hardwareFromJson)?.takeIf { it.isNotEmpty() }?.let { hws ->
            runCatching { db.fleetDao().upsertAllHardware(hws) }
        }
        val prefs = root.optJSONObject("preferences")
        if (prefs != null) {
            val selectedCharacterId = prefs.optNullableString("selectedCharacterId")
            if (selectedCharacterId != null && db.characterDao().getById(selectedCharacterId) != null) {
                AppGraph.preferences.setSelectedCharacter(selectedCharacterId)
            }
            val lastConversationId = prefs.optNullableString("lastConversationId")
            if (lastConversationId != null && db.conversationDao().getById(lastConversationId) != null) {
                AppGraph.preferences.setLastConversation(lastConversationId)
            }
            AppGraph.preferences.setNotifyReplies(prefs.optBoolean("notifyReplies", true))
            AppGraph.preferences.setNotificationPreview(prefs.optBoolean("notificationPreview", false))
            AppGraph.preferences.setAutoMemory(prefs.optBoolean("autoMemory", true))
            // Voice + search config used to be dropped silently on restore.
            AppGraph.preferences.setTtsEngine(prefs.optNullableString("ttsEngine"))
            AppGraph.preferences.setAutoSpeak(prefs.optBoolean("autoSpeak", false))
            AppGraph.preferences.setSttOnDevice(prefs.optBoolean("sttOnDevice", true))
            AppGraph.preferences.setSearchUrl(prefs.optString("searchUrl").orEmpty())
            AppGraph.preferences.setSearchMaxResults(prefs.optInt("searchMaxResults", 5))
            AppGraph.preferences.setSearchSnippetChars(prefs.optInt("searchSnippetChars", 240))
            AppGraph.preferences.setPromptOverride(prefs.optBoolean("promptOverride", false))
            AppGraph.preferences.setAutoFailover(prefs.optBoolean("autoFailover", true))
            AppGraph.preferences.setFleetConfirmDestructive(prefs.optBoolean("fleetConfirmDestructive", true))
            prefs.optNullableString("pqcWrapMode")?.let { AppGraph.preferences.setPqcWrapMode(it) }
            if (prefs.has("pqcBastionHost") && !prefs.isNull("pqcBastionHost")) {
                AppGraph.preferences.setPqcBastionHost(prefs.optString("pqcBastionHost", "demo-bastion"))
            }
            if (prefs.has("visionEnabled")) {
                AppGraph.preferences.setVisionEnabled(prefs.optBoolean("visionEnabled", true))
            }
            if (prefs.has("visionRouteId")) {
                AppGraph.preferences.setVisionRouteId(prefs.optNullableString("visionRouteId"))
            }
            prefs.optNullableString("visionModel")?.let { AppGraph.preferences.setVisionModel(it) }
            if (prefs.has("onboardVoiceName")) {
                AppGraph.preferences.setOnboardVoiceName(prefs.optNullableString("onboardVoiceName"))
            }
            prefs.optInt("fleetSshPort", 22).takeIf { it in 1..65535 }?.let {
                AppGraph.preferences.setFleetSshPort(it)
            }
            if (prefs.has("fleetFullRootOverseer")) AppGraph.preferences.setFleetFullRootOverseer(prefs.optBoolean("fleetFullRootOverseer"))
            if (prefs.has("sreAutoHealTier0")) AppGraph.preferences.setSreAutoHealTier0(prefs.optBoolean("sreAutoHealTier0"))
            if (prefs.has("overseerCollectorUrl")) AppGraph.preferences.setOverseerCollectorUrl(prefs.optString("overseerCollectorUrl"))
            if (prefs.has("overseerSecondaryCollectorUrl")) AppGraph.preferences.setOverseerSecondaryCollectorUrl(prefs.optString("overseerSecondaryCollectorUrl"))
            if (prefs.has("overseerNtfyUrl")) AppGraph.preferences.setOverseerNtfyUrl(prefs.optString("overseerNtfyUrl"))
            if (prefs.has("headscaleApiUrl")) AppGraph.preferences.setHeadscaleApiUrl(prefs.optString("headscaleApiUrl"))
            if (prefs.has("autoWakeGpuRoutes")) AppGraph.preferences.setAutoWakeGpuRoutes(prefs.optBoolean("autoWakeGpuRoutes", true))
            if (prefs.has("idleGpuSuspendMin")) AppGraph.preferences.setIdleGpuSuspendMin(prefs.optInt("idleGpuSuspendMin", 0))
            if (prefs.has("fleetConfigRagAutoSync")) AppGraph.preferences.setFleetConfigRagAutoSync(prefs.optBoolean("fleetConfigRagAutoSync", true))
        }
        AppGraph.seed()
        runCatching { AppGraph.routeMonitor.checkAll() }
    }

    private inline fun <T> JSONArray.mapObjects(mapper: (JSONObject) -> T): List<T> =
        (0 until length()).map { mapper(getJSONObject(it)) }

    private fun routeJson(x: RouteEntity) = JSONObject()
        .put("id", x.id).put("displayName", x.displayName).put("host", x.host).put("port", x.port)
        .put("backendType", x.backendType).put("model", x.model).put("isBuiltIn", x.isBuiltIn)
        .put("isEnabled", x.isEnabled).put("sortOrder", x.sortOrder)
        .put("thinkingSupport", x.thinkingSupport ?: JSONObject.NULL)
        .put("capability", x.capability)
        .put("contextWindow", x.contextWindow ?: JSONObject.NULL)

    private fun routeFromJson(o: JSONObject) = RouteEntity(
        o.getString("id"), o.getString("displayName"), o.getString("host"), o.getInt("port"),
        o.getString("backendType"), o.getString("model"), o.optBoolean("isBuiltIn"),
        o.optBoolean("isEnabled", true), o.optInt("sortOrder"),
        o.optNullableString("thinkingSupport"),
        // Backups written before schema v6 have no capability; TEXT is what every route was.
        o.optString("capability").takeIf { it.isNotBlank() } ?: RouteCapability.TEXT,
        o.optNullableInt("contextWindow"),
    )

    private fun characterJson(x: CharacterEntity) = JSONObject()
        .put("id", x.id).put("name", x.name).put("corePrompt", x.corePrompt).put("behaviorModifier", x.behaviorModifier)
        .put("preferredRouteId", x.preferredRouteId).put("modelOverride", x.modelOverride ?: JSONObject.NULL)
        .put("temperature", x.temperature).put("topP", x.topP).put("maxTokens", x.maxTokens).put("defaultEffort", x.defaultEffort)
        .put("avatarRef", x.avatarRef).put("primaryHex", x.primaryHex).put("secondaryHex", x.secondaryHex)
        .put("accentHex", x.accentHex).put("backgroundHex", x.backgroundHex).put("surfaceHex", x.surfaceHex)
        .put("isBuiltIn", x.isBuiltIn).put("sortOrder", x.sortOrder)
        .put("voiceName", x.voiceName ?: JSONObject.NULL)

    private fun characterFromJson(o: JSONObject) = CharacterEntity(
        id = o.getString("id"), name = o.getString("name"), corePrompt = o.getString("corePrompt"),
        behaviorModifier = o.optString("behaviorModifier"), preferredRouteId = o.getString("preferredRouteId"),
        modelOverride = o.optNullableString("modelOverride"), temperature = o.optDouble("temperature", 0.7),
        topP = o.optDouble("topP", 0.9), maxTokens = o.optInt("maxTokens", 1024),
        defaultEffort = o.optBoolean("defaultEffort"), avatarRef = o.getString("avatarRef"),
        primaryHex = o.getString("primaryHex"), secondaryHex = o.getString("secondaryHex"), accentHex = o.getString("accentHex"),
        backgroundHex = o.getString("backgroundHex"), surfaceHex = o.getString("surfaceHex"),
        isBuiltIn = o.optBoolean("isBuiltIn"), sortOrder = o.optInt("sortOrder"),
        voiceName = o.optNullableString("voiceName"),
    )

    private fun modeJson(x: CharacterModeEntity) = JSONObject()
        .put("id", x.id).put("characterId", x.characterId).put("name", x.name).put("promptOverlay", x.promptOverlay)
        .put("avatarRef", x.avatarRef ?: JSONObject.NULL).put("primaryHex", x.primaryHex ?: JSONObject.NULL)
        .put("secondaryHex", x.secondaryHex ?: JSONObject.NULL).put("accentHex", x.accentHex ?: JSONObject.NULL)
        .put("backgroundHex", x.backgroundHex ?: JSONObject.NULL).put("surfaceHex", x.surfaceHex ?: JSONObject.NULL)
        .put("temperatureOverride", x.temperatureOverride ?: JSONObject.NULL).put("topPOverride", x.topPOverride ?: JSONObject.NULL)
        .put("maxTokensOverride", x.maxTokensOverride ?: JSONObject.NULL).put("effortOverride", x.effortOverride ?: JSONObject.NULL)
        .put("sortOrder", x.sortOrder)

    private fun modeFromJson(o: JSONObject) = CharacterModeEntity(
        id = o.getString("id"), characterId = o.getString("characterId"), name = o.getString("name"),
        promptOverlay = o.optString("promptOverlay"), avatarRef = o.optNullableString("avatarRef"),
        primaryHex = o.optNullableString("primaryHex"), secondaryHex = o.optNullableString("secondaryHex"),
        accentHex = o.optNullableString("accentHex"), backgroundHex = o.optNullableString("backgroundHex"),
        surfaceHex = o.optNullableString("surfaceHex"), temperatureOverride = o.optNullableDouble("temperatureOverride"),
        topPOverride = o.optNullableDouble("topPOverride"), maxTokensOverride = o.optNullableInt("maxTokensOverride"),
        effortOverride = o.optNullableBoolean("effortOverride"), sortOrder = o.optInt("sortOrder"),
    )

    private fun conversationJson(x: ConversationEntity) = JSONObject()
        .put("id", x.id).put("characterId", x.characterId).put("title", x.title).put("createdAt", x.createdAt).put("updatedAt", x.updatedAt)
        .put("currentModeId", x.currentModeId ?: JSONObject.NULL).put("routeOverrideId", x.routeOverrideId ?: JSONObject.NULL)
        .put("effortOverride", x.effortOverride ?: JSONObject.NULL).put("summary", x.summary)
        .put("summaryUpToMessageId", x.summaryUpToMessageId ?: JSONObject.NULL).put("pinned", x.pinned)
        .put("pinnedDocIds", x.pinnedDocIds)
        .put("isBridgeRoom", x.isBridgeRoom)
        .put("participantIds", x.participantIds)
        .put("banterLimit", x.banterLimit)
        .put("bridgeAware", x.bridgeAware)

    private fun conversationFromJson(o: JSONObject) = ConversationEntity(
        id = o.getString("id"), characterId = o.getString("characterId"), title = o.getString("title"),
        createdAt = o.getLong("createdAt"), updatedAt = o.getLong("updatedAt"), currentModeId = o.optNullableString("currentModeId"),
        routeOverrideId = o.optNullableString("routeOverrideId"), effortOverride = o.optNullableBoolean("effortOverride"),
        summary = o.optString("summary"), summaryUpToMessageId = o.optNullableLong("summaryUpToMessageId"), pinned = o.optBoolean("pinned"),
        pinnedDocIds = o.optString("pinnedDocIds", ""),
        isBridgeRoom = o.optBoolean("isBridgeRoom", false),
        participantIds = o.optString("participantIds", ""),
        banterLimit = o.optInt("banterLimit", 2),
        bridgeAware = o.optBoolean("bridgeAware", false),
        // Backups written before schema v5 carry a "searchEnabled" key; it is simply ignored.
    )

    private fun messageJson(x: MessageEntity) = JSONObject()
        .put("id", x.id).put("conversationId", x.conversationId).put("role", x.role).put("content", x.content).put("createdAt", x.createdAt)
        .put("modeId", x.modeId ?: JSONObject.NULL).put("routeId", x.routeId ?: JSONObject.NULL).put("model", x.model ?: JSONObject.NULL)
        .put("isStreaming", false).put("error", x.error ?: JSONObject.NULL).put("durationMs", x.durationMs ?: JSONObject.NULL)
        .put("imageRef", x.imageRef ?: JSONObject.NULL)
        .put("telemetryJson", x.telemetryJson ?: JSONObject.NULL)
        .put("speakerCharacterId", x.speakerCharacterId ?: JSONObject.NULL)

    private fun messageFromJson(o: JSONObject) = MessageEntity(
        id = o.getLong("id"), conversationId = o.getString("conversationId"), role = o.getString("role"), content = o.getString("content"),
        createdAt = o.getLong("createdAt"), modeId = o.optNullableString("modeId"), routeId = o.optNullableString("routeId"), model = o.optNullableString("model"),
        isStreaming = false, error = o.optNullableString("error"), durationMs = o.optNullableLong("durationMs"),
        imageRef = o.optNullableString("imageRef"),
        telemetryJson = o.optNullableString("telemetryJson"),
        speakerCharacterId = o.optNullableString("speakerCharacterId"),
    )

    private fun memoryJson(x: MemoryEntity) = JSONObject()
        .put("id", x.id).put("characterId", x.characterId).put("text", x.text).put("createdAt", x.createdAt)
        .put("pinned", x.pinned).put("enabled", x.enabled).put("isShared", x.isShared)

    private fun memoryFromJson(o: JSONObject) = MemoryEntity(
        id = o.getLong("id"), characterId = o.getString("characterId"), text = o.getString("text"), createdAt = o.getLong("createdAt"),
        pinned = o.optBoolean("pinned"), enabled = o.optBoolean("enabled", true), isShared = o.optBoolean("isShared", false),
    )

    private fun vaultDocJson(d: com.chirasu.mimiai.rag.DecryptedVaultDoc) = JSONObject()
        .put("id", d.id).put("title", d.title).put("mimeType", d.mimeType).put("tags", d.tags)
        .put("sha3Hex", d.sha3Hex).put("createdAt", d.createdAt).put("updatedAt", d.updatedAt).put("text", d.text)

    private fun vaultDocFromJson(o: JSONObject) = com.chirasu.mimiai.rag.DecryptedVaultDoc(
        id = o.getString("id"), title = o.getString("title"), mimeType = o.optString("mimeType", "text/markdown"),
        tags = o.optString("tags", ""), sha3Hex = o.optString("sha3Hex", ""),
        createdAt = o.optLong("createdAt", System.currentTimeMillis()),
        updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
        text = o.optString("text", ""),
    )

    private fun playbookJson(p: com.chirasu.mimiai.data.FleetPlaybookEntity) = JSONObject()
        .put("id", p.id).put("name", p.name).put("description", p.description)
        .put("targetScope", p.targetScope).put("command", p.command)
        .put("isDestructive", p.isDestructive).put("sortOrder", p.sortOrder).put("updatedAt", p.updatedAt)

    private fun playbookFromJson(o: JSONObject) = com.chirasu.mimiai.data.FleetPlaybookEntity(
        id = o.getString("id"), name = o.getString("name"), description = o.optString("description"),
        targetScope = o.optString("targetScope", "ALL_ONLINE"), command = o.getString("command"),
        isDestructive = o.optBoolean("isDestructive", false), sortOrder = o.optInt("sortOrder", 0),
        updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
    )

    private fun auditJson(a: com.chirasu.mimiai.data.FleetAuditEntity) = JSONObject()
        .put("hostname", a.hostname).put("action", a.action).put("command", a.command)
        .put("exitCode", a.exitCode).put("summary", a.summary).put("deviceName", a.deviceName)
        .put("timestamp", a.timestamp)

    private fun hardwareJson(h: com.chirasu.mimiai.data.FleetHardwareEntity) = JSONObject()
        .put("hostname", h.hostname).put("macAddress", h.macAddress).put("broadcastIp", h.broadcastIp)
        .put("jumpHost", h.jumpHost).put("osKind", h.osKind).put("wolEnabled", h.wolEnabled)
        .put("idleSuspendMin", h.idleSuspendMin).put("esp32Endpoint", h.esp32Endpoint)
        .put("powerRelayUrl", h.powerRelayUrl).put("ggufModelsDir", h.ggufModelsDir)
        .put("rpcPort", h.rpcPort).put("quarantined", h.quarantined).put("updatedAt", h.updatedAt)

    private fun hardwareFromJson(o: JSONObject) = com.chirasu.mimiai.data.FleetHardwareEntity(
        hostname = o.getString("hostname"),
        macAddress = o.optString("macAddress"),
        broadcastIp = o.optString("broadcastIp", "255.255.255.255"),
        jumpHost = o.optString("jumpHost", "demo-nexus"),
        osKind = o.optString("osKind", "LINUX"),
        wolEnabled = o.optBoolean("wolEnabled", false),
        idleSuspendMin = o.optInt("idleSuspendMin", 0),
        esp32Endpoint = o.optString("esp32Endpoint"),
        powerRelayUrl = o.optString("powerRelayUrl"),
        ggufModelsDir = o.optString("ggufModelsDir"),
        rpcPort = o.optInt("rpcPort", 50052),
        quarantined = o.optBoolean("quarantined", false),
        updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
    )

    private fun JSONObject.optNullableString(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
    private fun JSONObject.optNullableDouble(key: String): Double? = if (isNull(key)) null else optDouble(key)
    private fun JSONObject.optNullableInt(key: String): Int? = if (isNull(key)) null else optInt(key)
    private fun JSONObject.optNullableLong(key: String): Long? = if (isNull(key)) null else optLong(key)
    private fun JSONObject.optNullableBoolean(key: String): Boolean? = if (isNull(key)) null else optBoolean(key)
}
