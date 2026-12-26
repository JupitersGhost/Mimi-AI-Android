package com.chirasu.mimiai.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "routes")
data class RouteEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val backendType: String,
    val model: String,
    val isBuiltIn: Boolean = false,
    val isEnabled: Boolean = true,
    val sortOrder: Int = 0,
    /**
     * Thinking capability override: null = auto-detect, "on" / "off" = forced.
     * Auto-detection reads the chat template, which can't distinguish a Qwen3 hybrid from an
     * Instruct build that ships the same template but never reasons. Added in schema v4.
     */
    val thinkingSupport: String? = null,
    /**
     * What this node is for: TEXT, VISION or BOTH. Added in schema v6.
     * A VISION node is kept out of text failover and out of character route pickers, so a
     * describe-only host can never end up answering a conversation in a character's place.
     */
    val capability: String = RouteCapability.TEXT,
    /**
     * Context window token budget override: null = auto-detect / model default,
     * or explicit integer (e.g. 4096, 8192, 16384, 32768). Added in schema v7.
     */
    val contextWindow: Int? = null,
)


object RouteCapability {
    const val TEXT = "TEXT"
    const val VISION = "VISION"
    const val BOTH = "BOTH"
}

/** True when this route may answer a conversation. */
val RouteEntity.canText: Boolean
    get() = capability != RouteCapability.VISION

/** True when this route may describe an image. */
val RouteEntity.canSee: Boolean
    get() = capability == RouteCapability.VISION || capability == RouteCapability.BOTH

@Entity(tableName = "characters")
data class CharacterEntity(
    @PrimaryKey val id: String,
    val name: String,
    val corePrompt: String,
    val behaviorModifier: String = "",
    val preferredRouteId: String,
    val modelOverride: String? = null,
    val temperature: Double = 0.7,
    val topP: Double = 0.9,
    val maxTokens: Int = 768,
    val defaultEffort: Boolean = false,
    val avatarRef: String,
    val primaryHex: String,
    val secondaryHex: String,
    val accentHex: String,
    val backgroundHex: String,
    val surfaceHex: String,
    val isBuiltIn: Boolean = false,
    val sortOrder: Int = 0,
    /** TTS voice name for this character; null = the engine default. Added in schema v2. */
    val voiceName: String? = null,
)

@Entity(
    tableName = "character_modes",
    foreignKeys = [
        ForeignKey(
            entity = CharacterEntity::class,
            parentColumns = ["id"],
            childColumns = ["characterId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("characterId")],
)
data class CharacterModeEntity(
    @PrimaryKey val id: String,
    val characterId: String,
    val name: String,
    val promptOverlay: String,
    val avatarRef: String? = null,
    val primaryHex: String? = null,
    val secondaryHex: String? = null,
    val accentHex: String? = null,
    val backgroundHex: String? = null,
    val surfaceHex: String? = null,
    val temperatureOverride: Double? = null,
    val topPOverride: Double? = null,
    val maxTokensOverride: Int? = null,
    val effortOverride: Boolean? = null,
    val sortOrder: Int = 0,
)

@Entity(
    tableName = "conversations",
    foreignKeys = [
        ForeignKey(
            entity = CharacterEntity::class,
            parentColumns = ["id"],
            childColumns = ["characterId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("characterId"), Index("updatedAt")],
)
data class ConversationEntity(
    @PrimaryKey val id: String,
    val characterId: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val currentModeId: String? = null,
    val routeOverrideId: String? = null,
    val effortOverride: Boolean? = null,
    val summary: String = "",
    val summaryUpToMessageId: Long? = null,
    val pinned: Boolean = false,
    /** Comma-separated Knowledge Vault doc IDs pinned to this conversation (Schema v10). */
    val pinnedDocIds: String = "",
    /** True when this conversation is the shared multi-character Overseer Bridge room (Schema v13). */
    val isBridgeRoom: Boolean = false,
    /** Comma-separated character IDs currently present in a Bridge room (Schema v13). */
    val participantIds: String = "",
    /** Max automatic character-to-character handoff hops per user turn in a Bridge room (0..3, Schema v13). */
    val banterLimit: Int = 2,
    /** Optional opt-in on personal 1:1 chats to stay aware of recent Overseer Bridge activity (Schema v13). */
    val bridgeAware: Boolean = false,
    // searchEnabled lived here from schema v3 to v5, back when web search was armed per chat.
    // Arming is a global preference now (AppPreferences.searchArmed); v5 drops the column.
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("conversationId"), Index("createdAt")],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val conversationId: String,
    val role: String,
    val content: String,
    val createdAt: Long,
    val modeId: String? = null,
    val routeId: String? = null,
    val model: String? = null,
    val isStreaming: Boolean = false,
    val error: String? = null,
    val durationMs: Long? = null,
    /** `img:<file>` under app-private attachments when the user sent a picture. Schema v6. */
    val imageRef: String? = null,
    /** JSON telemetry blob (TTFT, tok/s, tokens, transport, auto-route reason). Inspect on long-press. Schema v10. */
    val telemetryJson: String? = null,
    /** Speaking character ID for multi-character Overseer Bridge messages (null = conversation lead). Schema v13. */
    val speakerCharacterId: String? = null,
)

@Entity(
    tableName = "memories",
    foreignKeys = [
        ForeignKey(
            entity = CharacterEntity::class,
            parentColumns = ["id"],
            childColumns = ["characterId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("characterId"), Index("createdAt")],
)
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val characterId: String,
    val text: String,
    val createdAt: Long,
    val pinned: Boolean = false,
    val enabled: Boolean = true,
    /** When true, this memory (e.g. homelab facts) is shared across all characters. Schema v10. */
    val isShared: Boolean = false,
)

// ─── Offline Encrypted Personal Knowledge Base / Local RAG (Schema v8+) ───

@Entity(
    tableName = "knowledge_docs",
    indices = [Index("updatedAt")],
)
data class KnowledgeDocEntity(
    @PrimaryKey val id: String,
    val title: String,
    val mimeType: String,
    val sourceUri: String = "",
    val tags: String = "",
    val chunkCount: Int = 0,
    val sizeBytes: Long = 0L,
    val pqcEncrypted: Boolean = true,
    val sha3Hex: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "knowledge_chunks",
    foreignKeys = [
        ForeignKey(
            entity = KnowledgeDocEntity::class,
            parentColumns = ["id"],
            childColumns = ["docId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [Index("docId")],
)
data class KnowledgeChunkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val docId: String,
    val chunkIndex: Int,
    val encryptedPayloadB64: String,
    val keywordTokens: String, // normalized searchable tokens for instant offline BM25
    val preview: String,
)

// ─── Persistent Fleet Overseer Telemetry, Incidents, Audit Log & Playbooks (Schema v11+) ───

@Entity(
    tableName = "fleet_snapshots",
    indices = [Index("hostname"), Index("timestamp")],
)
data class FleetSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val hostname: String,
    val isOnline: Boolean,
    val latencyMs: Long = 0L,
    val load1: Double = 0.0,
    val memPct: Int = 0,
    val diskPct: Int = 0,
    val gpuTempC: Int? = null,
    val gpuUtilPct: Int? = null,
    val timestamp: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "fleet_incidents",
    indices = [Index("hostname"), Index("resolvedAt"), Index("openedAt")],
)
data class FleetIncidentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val hostname: String,
    val kind: String, // "NODE_OFFLINE", "SERVICE_DOWN", "HIGH_TEMP", "HOSTKEY_MISMATCH"
    val severity: String = "WARN", // "INFO", "WARN", "CRITICAL"
    val detail: String = "",
    val openedAt: Long = System.currentTimeMillis(),
    val resolvedAt: Long? = null,
)

@Entity(
    tableName = "fleet_audit_log",
    indices = [Index("hostname"), Index("timestamp")],
)
data class FleetAuditEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val hostname: String,
    val action: String, // "exec", "reboot", "shutdown", "update_apply", "service_restart", "playbook", "headscale"
    val command: String,
    val exitCode: Int = 0,
    val summary: String = "",
    val deviceName: String = "",
    val timestamp: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "fleet_playbooks",
    indices = [Index("sortOrder")],
)
data class FleetPlaybookEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val targetScope: String = "ALL_ONLINE", // "ALL_ONLINE", "AI_NODES", "EXIT_NODES", or comma-separated hostnames
    val command: String,
    val isDestructive: Boolean = false,
    val sortOrder: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

// ─── Out-of-Band Hardware Bus, WoL, Cluster RPC & Closed-Loop SRE Plans (Schema v12+) ───

@Entity(
    tableName = "fleet_hardware",
    indices = [Index("osKind"), Index("quarantined")],
)
data class FleetHardwareEntity(
    @PrimaryKey val hostname: String,
    val macAddress: String = "",
    val broadcastIp: String = "255.255.255.255",
    val jumpHost: String = "demo-nexus",
    val osKind: String = "LINUX", // "LINUX", "WINDOWS", "ESP32"
    val wolEnabled: Boolean = false,
    val idleSuspendMin: Int = 0,
    val esp32Endpoint: String = "",
    val powerRelayUrl: String = "",
    val ggufModelsDir: String = "",
    val rpcPort: Int = 50052,
    val quarantined: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "sre_plans",
    indices = [Index("conversationId"), Index("hostname"), Index("status"), Index("createdAt")],
)
data class SreRemediationPlanEntity(
    @PrimaryKey val id: String,
    val conversationId: String = "",
    val hostname: String,
    val title: String,
    val rationale: String = "",
    val command: String,
    val verifyCommand: String = "",
    val riskTier: String = "TIER1_APPROVE", // "TIER0_AUTO", "TIER1_APPROVE", "TIER2_DESTRUCTIVE"
    val status: String = "PROPOSED", // "PROPOSED", "EXECUTING", "VERIFIED", "FAILED", "REJECTED"
    val outputLog: String = "",
    val verificationOutput: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val executedAt: Long? = null,
)
