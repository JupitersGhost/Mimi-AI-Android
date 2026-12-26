package com.chirasu.mimiai.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        RouteEntity::class,
        CharacterEntity::class,
        CharacterModeEntity::class,
        ConversationEntity::class,
        MessageEntity::class,
        MemoryEntity::class,
        KnowledgeDocEntity::class,
        KnowledgeChunkEntity::class,
        FleetSnapshotEntity::class,
        FleetIncidentEntity::class,
        FleetAuditEntity::class,
        FleetPlaybookEntity::class,
        FleetHardwareEntity::class,
        SreRemediationPlanEntity::class,
    ],
    version = 13,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun routeDao(): RouteDao
    abstract fun characterDao(): CharacterDao
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun memoryDao(): MemoryDao
    abstract fun knowledgeDao(): KnowledgeDao
    abstract fun fleetDao(): FleetDao

    companion object {
        /**
         * v1 -> v2 adds CharacterEntity.voiceName for per-character TTS voices.
         * A real migration, not destructive fallback — existing chats and memories must survive.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE characters ADD COLUMN voiceName TEXT")
            }
        }

        /**
         * v2 -> v3 added ConversationEntity.searchEnabled (per-chat web search arming).
         * v5 removes it again — kept here because a device on v2 still has to pass through v3.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN searchEnabled INTEGER")
            }
        }

        /** v3 -> v4 adds RouteEntity.thinkingSupport (per-device thinking override). */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE routes ADD COLUMN thinkingSupport TEXT")
            }
        }

        /**
         * v4 -> v5 drops the dead ConversationEntity.searchEnabled column.
         *
         * Search arming moved to a single global preference, so the per-chat flag has had no
         * reader since; leaving it in place meant every backup and every schema check carried a
         * field nothing could set. SQLite before 3.35 (Android 12) has no DROP COLUMN, and minSdk
         * here is 29, so this is the standard rebuild: new table, copy, drop, rename, re-index.
         *
         * The dangerous part is `DROP TABLE conversations`: if foreign keys happen to be enabled,
         * SQLite runs an implicit DELETE first and the ON DELETE CASCADE from `messages` takes the
         * user's entire chat history with it. Room runs migrations with foreign keys off, so in
         * practice it does not fire — but "in practice" is not a good enough guarantee for someone
         * else's messages, and neither `PRAGMA foreign_keys = OFF` nor `defer_foreign_keys` can be
         * relied on from inside the transaction Room has already opened (the first is a no-op mid
         * transaction, the second defers enforcement without suppressing the cascade). So the rows
         * are copied aside first and put back afterwards; INSERT OR IGNORE makes the restore a
         * no-op in the normal case where nothing was lost.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Constraint-free copy, so it survives whatever happens to the parent table.
                db.execSQL("CREATE TABLE `messages_backup_v5` AS SELECT * FROM `messages`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `conversations_new` (" +
                        "`id` TEXT NOT NULL, `characterId` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "`currentModeId` TEXT, `routeOverrideId` TEXT, `effortOverride` INTEGER, " +
                        "`summary` TEXT NOT NULL, `summaryUpToMessageId` INTEGER, " +
                        "`pinned` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`characterId`) REFERENCES `characters`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL(
                    "INSERT INTO `conversations_new` (`id`, `characterId`, `title`, `createdAt`, " +
                        "`updatedAt`, `currentModeId`, `routeOverrideId`, `effortOverride`, " +
                        "`summary`, `summaryUpToMessageId`, `pinned`) " +
                        "SELECT `id`, `characterId`, `title`, `createdAt`, `updatedAt`, " +
                        "`currentModeId`, `routeOverrideId`, `effortOverride`, `summary`, " +
                        "`summaryUpToMessageId`, `pinned` FROM `conversations`"
                )
                db.execSQL("DROP TABLE `conversations`")
                db.execSQL("ALTER TABLE `conversations_new` RENAME TO `conversations`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_conversations_characterId` " +
                        "ON `conversations` (`characterId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_conversations_updatedAt` " +
                        "ON `conversations` (`updatedAt`)"
                )
                db.execSQL("INSERT OR IGNORE INTO `messages` SELECT * FROM `messages_backup_v5`")
                db.execSQL("DROP TABLE `messages_backup_v5`")
            }
        }

        /**
         * v5 -> v6 adds RouteEntity.capability and MessageEntity.imageRef for image attachments.
         * Both are plain ADD COLUMNs, so unlike v4->v5 there is no table rebuild and no risk to
         * message history. capability is NOT NULL with a DEFAULT so existing rows become TEXT
         * routes, which is what every route was before this migration existed.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE routes ADD COLUMN capability TEXT NOT NULL DEFAULT 'TEXT'")
                db.execSQL("ALTER TABLE messages ADD COLUMN imageRef TEXT")
            }
        }

        /**
         * v6 -> v7 adds RouteEntity.contextWindow for configurable context token budget.
         * Null = auto-detect / model default. Integer = user-configured context window.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE routes ADD COLUMN contextWindow INTEGER")
            }
        }

        /**
         * v7 -> v8 adds Sovereign Offline Maps (map_pins, offline_pois, offline_map_packs),
         * Encrypted Local RAG (knowledge_docs, knowledge_chunks), and PQC Live Constellation
         * Map beacons (fleet_beacons). Purely additive — zero existing tables touched.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `map_pins` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `category` TEXT NOT NULL, " +
                        "`lat` REAL NOT NULL, `lon` REAL NOT NULL, `address` TEXT NOT NULL, " +
                        "`notes` TEXT NOT NULL, `isFavorite` INTEGER NOT NULL, " +
                        "`linkedMemoryId` INTEGER, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_map_pins_category` ON `map_pins` (`category`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_map_pins_createdAt` ON `map_pins` (`createdAt`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `offline_pois` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `category` TEXT NOT NULL, " +
                        "`lat` REAL NOT NULL, `lon` REAL NOT NULL, `address` TEXT NOT NULL, " +
                        "`phone` TEXT NOT NULL, `hours` TEXT NOT NULL, `sourcePackId` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_offline_pois_name` ON `offline_pois` (`name`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_offline_pois_category` ON `offline_pois` (`category`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_offline_pois_lat_lon` ON `offline_pois` (`lat`, `lon`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `offline_map_packs` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `region` TEXT NOT NULL, " +
                        "`packType` TEXT NOT NULL, `filePath` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, " +
                        "`minLat` REAL NOT NULL, `maxLat` REAL NOT NULL, `minLon` REAL NOT NULL, `maxLon` REAL NOT NULL, " +
                        "`sha3Hex` TEXT NOT NULL, `pqcVerified` INTEGER NOT NULL, `pqcAlgorithm` TEXT NOT NULL, " +
                        "`downloadedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_offline_map_packs_packType` ON `offline_map_packs` (`packType`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `knowledge_docs` (" +
                        "`id` TEXT NOT NULL, `title` TEXT NOT NULL, `mimeType` TEXT NOT NULL, " +
                        "`sourceUri` TEXT NOT NULL, `tags` TEXT NOT NULL, `chunkCount` INTEGER NOT NULL, " +
                        "`sizeBytes` INTEGER NOT NULL, `pqcEncrypted` INTEGER NOT NULL, `sha3Hex` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_docs_updatedAt` ON `knowledge_docs` (`updatedAt`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `knowledge_chunks` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `docId` TEXT NOT NULL, " +
                        "`chunkIndex` INTEGER NOT NULL, `encryptedPayloadB64` TEXT NOT NULL, " +
                        "`keywordTokens` TEXT NOT NULL, `preview` TEXT NOT NULL, " +
                        "FOREIGN KEY(`docId`) REFERENCES `knowledge_docs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_knowledge_chunks_docId` ON `knowledge_chunks` (`docId`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `fleet_beacons` (" +
                        "`deviceId` TEXT NOT NULL, `displayName` TEXT NOT NULL, `tailnetIp` TEXT NOT NULL, " +
                        "`lat` REAL NOT NULL, `lon` REAL NOT NULL, `altitudeM` REAL NOT NULL, " +
                        "`speedMps` REAL NOT NULL, `bearingDeg` REAL NOT NULL, `batteryPct` INTEGER NOT NULL, " +
                        "`pqcVerified` INTEGER NOT NULL, `pqcSigner` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`deviceId`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_beacons_updatedAt` ON `fleet_beacons` (`updatedAt`)")
            }
        }

        /**
         * v8 -> v9 removes the temporary map/location tables (map_pins, offline_pois,
         * offline_map_packs, fleet_beacons) while keeping all chats, memories, routes, and
         * PQC Knowledge Vault tables intact with zero data loss.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `map_pins`")
                db.execSQL("DROP TABLE IF EXISTS `offline_pois`")
                db.execSQL("DROP TABLE IF EXISTS `offline_map_packs`")
                db.execSQL("DROP TABLE IF EXISTS `fleet_beacons`")
            }
        }

        /**
         * v9 -> v10 adds per-message long-press telemetry JSON, shared cross-character memories,
         * and per-conversation pinned Knowledge Vault document IDs. Purely additive.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `telemetryJson` TEXT")
                db.execSQL("ALTER TABLE `memories` ADD COLUMN `isShared` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `conversations` ADD COLUMN `pinnedDocIds` TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v10 -> v11 adds persistent Overseer telemetry history (`fleet_snapshots`),
         * incident tracking (`fleet_incidents`), command audit trail (`fleet_audit_log`),
         * and saved fleet playbooks (`fleet_playbooks`). Purely additive — zero data loss.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `fleet_snapshots` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `hostname` TEXT NOT NULL, " +
                        "`isOnline` INTEGER NOT NULL, `latencyMs` INTEGER NOT NULL, " +
                        "`load1` REAL NOT NULL, `memPct` INTEGER NOT NULL, `diskPct` INTEGER NOT NULL, " +
                        "`gpuTempC` INTEGER, `gpuUtilPct` INTEGER, `timestamp` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_snapshots_hostname` ON `fleet_snapshots` (`hostname`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_snapshots_timestamp` ON `fleet_snapshots` (`timestamp`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `fleet_incidents` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `hostname` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, `severity` TEXT NOT NULL, `detail` TEXT NOT NULL, " +
                        "`openedAt` INTEGER NOT NULL, `resolvedAt` INTEGER)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_incidents_hostname` ON `fleet_incidents` (`hostname`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_incidents_resolvedAt` ON `fleet_incidents` (`resolvedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_incidents_openedAt` ON `fleet_incidents` (`openedAt`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `fleet_audit_log` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `hostname` TEXT NOT NULL, " +
                        "`action` TEXT NOT NULL, `command` TEXT NOT NULL, `exitCode` INTEGER NOT NULL, " +
                        "`summary` TEXT NOT NULL, `deviceName` TEXT NOT NULL, `timestamp` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_audit_log_hostname` ON `fleet_audit_log` (`hostname`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_audit_log_timestamp` ON `fleet_audit_log` (`timestamp`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `fleet_playbooks` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, " +
                        "`targetScope` TEXT NOT NULL, `command` TEXT NOT NULL, " +
                        "`isDestructive` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_playbooks_sortOrder` ON `fleet_playbooks` (`sortOrder`)")
            }
        }

        /**
         * v11 -> v12 adds Out-of-Band Hardware/WoL/ESP32/RPC/Quarantine metadata (`fleet_hardware`)
         * and Closed-Loop Autonomous SRE Remediation Plans (`sre_plans`). Purely additive.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `fleet_hardware` (" +
                        "`hostname` TEXT NOT NULL, `macAddress` TEXT NOT NULL, `broadcastIp` TEXT NOT NULL, " +
                        "`jumpHost` TEXT NOT NULL, `osKind` TEXT NOT NULL, `wolEnabled` INTEGER NOT NULL, " +
                        "`idleSuspendMin` INTEGER NOT NULL, `esp32Endpoint` TEXT NOT NULL, " +
                        "`powerRelayUrl` TEXT NOT NULL, `ggufModelsDir` TEXT NOT NULL, " +
                        "`rpcPort` INTEGER NOT NULL, `quarantined` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`hostname`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_hardware_osKind` ON `fleet_hardware` (`osKind`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_fleet_hardware_quarantined` ON `fleet_hardware` (`quarantined`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sre_plans` (" +
                        "`id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `hostname` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, `rationale` TEXT NOT NULL, `command` TEXT NOT NULL, " +
                        "`verifyCommand` TEXT NOT NULL, `riskTier` TEXT NOT NULL, `status` TEXT NOT NULL, " +
                        "`outputLog` TEXT NOT NULL, `verificationOutput` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `executedAt` INTEGER, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sre_plans_conversationId` ON `sre_plans` (`conversationId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sre_plans_hostname` ON `sre_plans` (`hostname`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sre_plans_status` ON `sre_plans` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sre_plans_createdAt` ON `sre_plans` (`createdAt`)")
            }
        }

        /**
         * v12 -> v13 adds shared Overseer Bridge room metadata on `conversations`
         * (`isBridgeRoom`, `participantIds`, `banterLimit`, `bridgeAware`) and per-message
         * `speakerCharacterId` on `messages`. Purely additive — zero data loss.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `conversations` ADD COLUMN `isBridgeRoom` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `conversations` ADD COLUMN `participantIds` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `conversations` ADD COLUMN `banterLimit` INTEGER NOT NULL DEFAULT 2")
                db.execSQL("ALTER TABLE `conversations` ADD COLUMN `bridgeAware` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `speakerCharacterId` TEXT")
            }
        }

        fun create(
            context: Context,
            pqcIdentity: com.chirasu.mimiai.crypto.PqcIdentityStore? = null,
        ): AppDatabase {
            val builder = Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "mimi_ai.db",
            ).addMigrations(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_11_12,
                MIGRATION_12_13,
            )
            if (pqcIdentity != null) {
                val crypto = com.chirasu.mimiai.crypto.DatabaseCryptoManager.prepareOpenHelperFactory(
                    context.applicationContext,
                    pqcIdentity,
                )
                if (crypto.factory != null) {
                    builder.openHelperFactory(crypto.factory)
                }
            }
            return builder.build()
        }
    }
}

