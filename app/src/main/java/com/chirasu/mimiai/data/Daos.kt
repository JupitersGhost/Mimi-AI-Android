package com.chirasu.mimiai.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface RouteDao {
    @Query("SELECT * FROM routes ORDER BY sortOrder, displayName")
    fun observeAll(): Flow<List<RouteEntity>>

    @Query("SELECT * FROM routes ORDER BY sortOrder, displayName")
    suspend fun getAll(): List<RouteEntity>

    @Query("SELECT * FROM routes WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): RouteEntity?

    // @Upsert, not @Insert(REPLACE): REPLACE is DELETE+INSERT in SQLite, which fires
    // ON DELETE CASCADE and would silently wipe dependent rows.
    @Upsert
    suspend fun upsert(route: RouteEntity)

    @Upsert
    suspend fun upsertAll(routes: List<RouteEntity>)

    @Query("UPDATE routes SET host = :host WHERE id = :id AND isBuiltIn = 1")
    suspend fun updateBuiltInHost(id: String, host: String)

    @Query("DELETE FROM routes WHERE id = :id AND isBuiltIn = 0")
    suspend fun deleteCustom(id: String)

    @Query("DELETE FROM routes")
    suspend fun clearAll()
}

@Dao
interface CharacterDao {
    @Query("SELECT * FROM characters ORDER BY sortOrder, name")
    fun observeAll(): Flow<List<CharacterEntity>>

    @Query("SELECT * FROM characters ORDER BY sortOrder, name")
    suspend fun getAll(): List<CharacterEntity>

    @Query("SELECT * FROM characters WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<CharacterEntity?>

    @Query("SELECT * FROM characters WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): CharacterEntity?

    // @Upsert prevents CASCADE-deleting this character's modes, conversations and memories
    // every time the character is saved.
    @Upsert
    suspend fun upsert(character: CharacterEntity)

    @Upsert
    suspend fun upsertAll(characters: List<CharacterEntity>)

    @Update
    suspend fun update(character: CharacterEntity)

    @Query("DELETE FROM characters WHERE id = :id AND isBuiltIn = 0")
    suspend fun deleteCustom(id: String)

    @Query("SELECT * FROM character_modes WHERE characterId = :characterId ORDER BY sortOrder, name")
    fun observeModes(characterId: String): Flow<List<CharacterModeEntity>>

    @Query("SELECT * FROM character_modes WHERE characterId = :characterId ORDER BY sortOrder, name")
    suspend fun getModes(characterId: String): List<CharacterModeEntity>

    @Query("SELECT * FROM character_modes WHERE id = :id LIMIT 1")
    suspend fun getMode(id: String): CharacterModeEntity?

    @Query("SELECT * FROM character_modes ORDER BY characterId, sortOrder, name")
    suspend fun getAllModes(): List<CharacterModeEntity>

    @Upsert
    suspend fun upsertMode(mode: CharacterModeEntity)

    @Upsert
    suspend fun upsertModes(modes: List<CharacterModeEntity>)

    @Query("UPDATE character_modes SET effortOverride = NULL WHERE id IN (:ids)")
    suspend fun clearModeEffort(ids: List<String>)

    // Built-in core prompts / overlays are read-only in the UI, so refreshing them on upgrade
    // can't clobber user edits. behaviorModifier (user-editable) is deliberately untouched.
    @Query("UPDATE characters SET corePrompt = :prompt WHERE id = :id AND isBuiltIn = 1")
    suspend fun updateBuiltInCorePrompt(id: String, prompt: String)

    @Query("UPDATE character_modes SET promptOverlay = :overlay WHERE id = :id")
    suspend fun updateModeOverlay(id: String, overlay: String)

    @Query("DELETE FROM character_modes WHERE id = :id")
    suspend fun deleteMode(id: String)

    @Query("DELETE FROM character_modes")
    suspend fun clearModes()

    @Query("DELETE FROM characters")
    suspend fun clearCharacters()
}

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY pinned DESC, updatedAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE characterId = :characterId ORDER BY pinned DESC, updatedAt DESC")
    fun observeForCharacter(characterId: String): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC LIMIT 1")
    suspend fun latestOverall(): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE characterId = :characterId AND isBridgeRoom = 0 ORDER BY updatedAt DESC LIMIT 1")
    suspend fun latestForCharacter(characterId: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE isBridgeRoom = 1 ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getBridgeRoom(): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE isBridgeRoom = 1 ORDER BY updatedAt DESC LIMIT 1")
    fun observeBridgeRoom(): Flow<ConversationEntity?>

    @Query("""
        SELECT DISTINCT c.* FROM conversations c
        LEFT JOIN messages m
            ON m.conversationId = c.id AND m.role IN ('user', 'assistant')
        WHERE c.title LIKE '%' || :query || '%' OR m.content LIKE '%' || :query || '%'
        ORDER BY c.pinned DESC, c.updatedAt DESC
    """)
    fun search(query: String): Flow<List<ConversationEntity>>

    // @Upsert prevents CASCADE-deleting every message in the conversation on save.
    @Upsert
    suspend fun upsert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Query("UPDATE conversations SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: String, updatedAt: Long)

    @Query("UPDATE conversations SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun rename(id: String, title: String, updatedAt: Long)

    @Query("UPDATE conversations SET currentModeId = :modeId, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setMode(id: String, modeId: String?, updatedAt: Long)

    @Query("UPDATE conversations SET routeOverrideId = :routeId, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setRouteOverride(id: String, routeId: String?, updatedAt: Long)

    @Query("UPDATE conversations SET effortOverride = :enabled, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setEffortOverride(id: String, enabled: Boolean?, updatedAt: Long)

    @Query("UPDATE conversations SET pinned = :pinned, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setPinned(id: String, pinned: Boolean, updatedAt: Long)

    @Query("UPDATE conversations SET pinnedDocIds = :pinnedDocIds, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setPinnedDocIds(id: String, pinnedDocIds: String, updatedAt: Long)

    @Query("UPDATE conversations SET participantIds = :participantIds, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setParticipantIds(id: String, participantIds: String, updatedAt: Long)

    @Query("UPDATE conversations SET banterLimit = :banterLimit, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setBanterLimit(id: String, banterLimit: Int, updatedAt: Long)

    @Query("UPDATE conversations SET bridgeAware = :bridgeAware, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setBridgeAware(id: String, bridgeAware: Boolean, updatedAt: Long)

    // Per-chat overrides win over the character's settings. Without these, editing a character's
    // preferred backend or default effort has no visible effect on any chat that ever had an
    // override set from the chat screen.
    @Query("UPDATE conversations SET routeOverrideId = NULL WHERE characterId = :characterId")
    suspend fun clearRouteOverrides(characterId: String)

    @Query("UPDATE conversations SET effortOverride = NULL WHERE characterId = :characterId")
    suspend fun clearEffortOverrides(characterId: String)

    @Query("UPDATE conversations SET routeOverrideId = NULL, effortOverride = NULL")
    suspend fun clearAllOverrides()

    @Query("UPDATE conversations SET summary = :summary, summaryUpToMessageId = :upToId WHERE id = :id")
    suspend fun updateSummary(id: String, summary: String, upToId: Long)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM conversations")
    suspend fun clearAll()

    @Query("SELECT * FROM conversations")
    suspend fun getAll(): List<ConversationEntity>
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY id ASC")
    fun observeForConversation(conversationId: String): Flow<List<MessageEntity>>

    /** Newest [limit] messages, returned oldest-first so the UI can render them directly. */
    @Query(
        """
        SELECT * FROM (
            SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY id DESC LIMIT :limit
        ) ORDER BY id ASC
        """
    )
    fun observeRecent(conversationId: String, limit: Int): Flow<List<MessageEntity>>

    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId")
    fun observeCount(conversationId: String): Flow<Int>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY id ASC")
    suspend fun getAllForConversation(conversationId: String): List<MessageEntity>

    @Query("SELECT * FROM messages ORDER BY id ASC")
    suspend fun getAll(): List<MessageEntity>

    /**
     * Retrieves recent messages across conversations for a character for contextual memory RAG.
     */
    @Query(
        """
        SELECT m.* FROM messages m
        INNER JOIN conversations c ON m.conversationId = c.id
        WHERE c.characterId = :characterId AND m.error IS NULL AND m.content != ''
        ORDER BY m.id DESC LIMIT :limit
        """
    )
    suspend fun getRecentForCharacter(characterId: String, limit: Int = 120): List<MessageEntity>


    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): MessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(messages: List<MessageEntity>)

    @Query("UPDATE messages SET content = :content, isStreaming = :streaming, error = :error WHERE id = :id")
    suspend fun updateStreaming(id: Long, content: String, streaming: Boolean, error: String? = null)

    @Query("UPDATE messages SET content = :content WHERE id = :id")
    suspend fun updateContent(id: Long, content: String)

    @Query("SELECT * FROM messages WHERE role IN ('user', 'assistant') AND content LIKE '%' || :query || '%' ORDER BY createdAt DESC LIMIT :limit")
    suspend fun searchGlobal(query: String, limit: Int = 60): List<MessageEntity>

    @Query("UPDATE messages SET speakerCharacterId = :speakerCharacterId WHERE id = :id")
    suspend fun setSpeakerCharacterId(id: Long, speakerCharacterId: String?)

    @Query("UPDATE messages SET content = :content, isStreaming = 0, error = :error, routeId = :routeId, model = :model, modeId = :modeId, durationMs = :durationMs, telemetryJson = :telemetryJson WHERE id = :id")
    suspend fun finalizeAssistant(
        id: Long,
        content: String,
        error: String?,
        routeId: String?,
        model: String?,
        modeId: String?,
        durationMs: Long?,
        telemetryJson: String? = null,
    )

    // If the process was killed mid-stream the placeholder row stays isStreaming forever and
    // the chat shows a permanent "typing…" bubble. Swept once at app start.
    @Query("UPDATE messages SET isStreaming = 0, error = CASE WHEN content = '' THEN 'Generation was interrupted.' ELSE error END WHERE isStreaming = 1")
    suspend fun clearStaleStreaming()

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND id > :afterId")
    suspend fun deleteAfter(conversationId: String, afterId: Long)

    @Query("DELETE FROM messages")
    suspend fun clearAll()
}

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories WHERE characterId = :characterId ORDER BY pinned DESC, createdAt DESC")
    fun observeForCharacter(characterId: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE isShared = 1 ORDER BY pinned DESC, createdAt DESC")
    fun observeShared(): Flow<List<MemoryEntity>>

    // Candidate pool for MemoryRanker, not the set that gets injected — includes both this
    // character's isolated memories and user-approved Shared Crew (homelab/global) facts.
    @Query("SELECT * FROM memories WHERE (characterId = :characterId OR isShared = 1) AND enabled = 1 ORDER BY pinned DESC, createdAt DESC LIMIT :limit")
    suspend fun activeForCharacter(characterId: String, limit: Int = 200): List<MemoryEntity>

    @Query("SELECT * FROM memories ORDER BY id ASC")
    suspend fun getAll(): List<MemoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(memory: MemoryEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(memories: List<MemoryEntity>)

    @Update
    suspend fun update(memory: MemoryEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM memories WHERE text LIKE '%Onboard Gemini Nano unavailable%' OR text LIKE '%Onboard inference error%'")
    suspend fun deleteCorruptedMemories()

    @Query("DELETE FROM memories")
    suspend fun clearAll()
}

// ─── Offline Encrypted Personal Knowledge Base (Local RAG) ───

@Dao
interface KnowledgeDao {
    @Query("SELECT * FROM knowledge_docs ORDER BY updatedAt DESC")
    fun observeDocs(): Flow<List<KnowledgeDocEntity>>

    @Query("SELECT * FROM knowledge_docs ORDER BY updatedAt DESC")
    suspend fun getAllDocs(): List<KnowledgeDocEntity>

    @Query("SELECT * FROM knowledge_chunks WHERE docId = :docId ORDER BY chunkIndex ASC")
    suspend fun getChunksForDoc(docId: String): List<KnowledgeChunkEntity>

    @Query("SELECT * FROM knowledge_chunks")
    suspend fun getAllChunks(): List<KnowledgeChunkEntity>

    @Upsert
    suspend fun upsertDoc(doc: KnowledgeDocEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunks(chunks: List<KnowledgeChunkEntity>)

    @Query("DELETE FROM knowledge_chunks WHERE docId = :docId")
    suspend fun deleteChunksForDoc(docId: String)

    @Query("DELETE FROM knowledge_docs WHERE id = :docId")
    suspend fun deleteDoc(docId: String)
}

// ─── Persistent Fleet Overseer History, Incidents, Audit Log & Playbooks (Schema v11+) ───

@Dao
interface FleetDao {
    // Snapshots
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSnapshots(snapshots: List<FleetSnapshotEntity>)

    @Query("SELECT * FROM fleet_snapshots WHERE hostname = :hostname ORDER BY timestamp DESC LIMIT :limit")
    suspend fun recentSnapshotsForHost(hostname: String, limit: Int = 48): List<FleetSnapshotEntity>

    @Query("DELETE FROM fleet_snapshots WHERE timestamp < :olderThanMs")
    suspend fun pruneSnapshotsBefore(olderThanMs: Long)

    // Incidents
    @Query("SELECT * FROM fleet_incidents ORDER BY CASE WHEN resolvedAt IS NULL THEN 0 ELSE 1 END, openedAt DESC LIMIT :limit")
    fun observeRecentIncidents(limit: Int = 50): Flow<List<FleetIncidentEntity>>

    @Query("SELECT * FROM fleet_incidents WHERE resolvedAt IS NULL ORDER BY openedAt DESC")
    suspend fun getOpenIncidents(): List<FleetIncidentEntity>

    @Query("SELECT COUNT(*) FROM fleet_incidents WHERE resolvedAt IS NULL")
    suspend fun countOpenIncidents(): Int

    @Query("SELECT * FROM fleet_incidents WHERE hostname = :hostname AND kind = :kind AND resolvedAt IS NULL LIMIT 1")
    suspend fun findOpenIncident(hostname: String, kind: String): FleetIncidentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertIncident(incident: FleetIncidentEntity): Long

    @Query("UPDATE fleet_incidents SET resolvedAt = :resolvedAt WHERE hostname = :hostname AND kind = :kind AND resolvedAt IS NULL")
    suspend fun resolveIncident(hostname: String, kind: String, resolvedAt: Long = System.currentTimeMillis())

    @Query("UPDATE fleet_incidents SET resolvedAt = :resolvedAt WHERE id = :id")
    suspend fun resolveIncidentById(id: Long, resolvedAt: Long = System.currentTimeMillis())

    // Audit Log
    @Query("SELECT * FROM fleet_audit_log ORDER BY timestamp DESC LIMIT :limit")
    fun observeAuditLog(limit: Int = 100): Flow<List<FleetAuditEntity>>

    @Query("SELECT * FROM fleet_audit_log ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentAuditLog(limit: Int = 100): List<FleetAuditEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAudit(entry: FleetAuditEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAudits(entries: List<FleetAuditEntity>)

    @Query("DELETE FROM fleet_audit_log WHERE id NOT IN (SELECT id FROM fleet_audit_log ORDER BY timestamp DESC LIMIT :keep)")
    suspend fun pruneAuditLog(keep: Int = 300)

    // Playbooks
    @Query("SELECT * FROM fleet_playbooks ORDER BY sortOrder ASC, name ASC")
    fun observePlaybooks(): Flow<List<FleetPlaybookEntity>>

    @Query("SELECT * FROM fleet_playbooks ORDER BY sortOrder ASC, name ASC")
    suspend fun getAllPlaybooks(): List<FleetPlaybookEntity>

    @Query("SELECT * FROM fleet_playbooks WHERE id = :id LIMIT 1")
    suspend fun getPlaybook(id: String): FleetPlaybookEntity?

    @Upsert
    suspend fun upsertPlaybook(playbook: FleetPlaybookEntity)

    @Upsert
    suspend fun upsertPlaybooks(playbooks: List<FleetPlaybookEntity>)

    @Query("DELETE FROM fleet_playbooks WHERE id = :id")
    suspend fun deletePlaybook(id: String)

    // Hardware / Out-of-Band / WoL / Cluster / Quarantine (Schema v12+)
    @Query("SELECT * FROM fleet_hardware ORDER BY hostname ASC")
    fun observeHardware(): Flow<List<FleetHardwareEntity>>

    @Query("SELECT * FROM fleet_hardware ORDER BY hostname ASC")
    suspend fun getAllHardware(): List<FleetHardwareEntity>

    @Query("SELECT * FROM fleet_hardware WHERE hostname = :hostname LIMIT 1")
    suspend fun getHardware(hostname: String): FleetHardwareEntity?

    @Upsert
    suspend fun upsertHardware(entity: FleetHardwareEntity)

    @Upsert
    suspend fun upsertAllHardware(entities: List<FleetHardwareEntity>)

    @Query("UPDATE fleet_hardware SET quarantined = :quarantined, updatedAt = :updatedAt WHERE hostname = :hostname")
    suspend fun setQuarantined(hostname: String, quarantined: Boolean, updatedAt: Long = System.currentTimeMillis())

    // Closed-Loop SRE Remediation Plans (Schema v12+)
    @Query("SELECT * FROM sre_plans WHERE conversationId = :conversationId ORDER BY createdAt DESC")
    fun observePlansForConversation(conversationId: String): Flow<List<SreRemediationPlanEntity>>

    @Query("SELECT * FROM sre_plans ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecentPlans(limit: Int = 40): Flow<List<SreRemediationPlanEntity>>

    @Query("SELECT * FROM sre_plans ORDER BY createdAt DESC LIMIT :limit")
    suspend fun getRecentPlans(limit: Int = 40): List<SreRemediationPlanEntity>

    @Query("SELECT * FROM sre_plans WHERE id = :id LIMIT 1")
    suspend fun getPlan(id: String): SreRemediationPlanEntity?

    @Upsert
    suspend fun upsertPlan(plan: SreRemediationPlanEntity)

    @Query(
        "UPDATE sre_plans SET status = :status, outputLog = :outputLog, " +
            "verificationOutput = :verificationOutput, executedAt = :executedAt WHERE id = :id"
    )
    suspend fun updatePlanOutcome(
        id: String,
        status: String,
        outputLog: String,
        verificationOutput: String,
        executedAt: Long? = System.currentTimeMillis(),
    )
}
