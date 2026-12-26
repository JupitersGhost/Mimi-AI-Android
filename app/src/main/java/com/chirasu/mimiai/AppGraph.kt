package com.chirasu.mimiai

import android.content.Context
import com.chirasu.mimiai.crypto.PqcIdentityStore
import com.chirasu.mimiai.data.AppDatabase
import com.chirasu.mimiai.data.AppPreferences
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.SeedRepository
import com.chirasu.mimiai.network.FleetHostKeyStore
import com.chirasu.mimiai.network.InferenceRouter
import com.chirasu.mimiai.network.LocalGgufManager
import com.chirasu.mimiai.network.PqcTunnelManager
import com.chirasu.mimiai.network.PqcTunnelSocketFactory
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.SearxngClient
import com.chirasu.mimiai.network.VisionClient
import com.chirasu.mimiai.rag.KnowledgeVaultEngine
import com.chirasu.mimiai.util.AvatarStore
import com.chirasu.mimiai.util.ImageRefs
import com.chirasu.mimiai.util.ImageStore
import com.chirasu.mimiai.util.PqcSudoVault
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object AppGraph {
    lateinit var pqcIdentity: PqcIdentityStore
        private set
    lateinit var db: AppDatabase
        private set
    lateinit var preferences: AppPreferences
        private set
    lateinit var hostKeyStore: FleetHostKeyStore
        private set
    lateinit var sudoVault: PqcSudoVault
        private set
    lateinit var pqcTunnels: PqcTunnelManager
        private set
    lateinit var http: OkHttpClient
        private set
    lateinit var localGguf: LocalGgufManager
        private set
    lateinit var inferenceRouter: InferenceRouter
        private set
    lateinit var routeMonitor: RouteMonitor
        private set
    lateinit var search: SearxngClient
        private set
    lateinit var vision: VisionClient
        private set
    lateinit var knowledgeVault: KnowledgeVaultEngine
        private set

    private lateinit var appCtxRef: Context

    fun init(context: Context) {
        val appCtx = context.applicationContext
        appCtxRef = appCtx
        pqcIdentity = PqcIdentityStore.init(appCtx)
        db = AppDatabase.create(appCtx, pqcIdentity)
        preferences = AppPreferences(appCtx)
        com.chirasu.mimiai.data.FleetRegistry.initSyncStore(appCtx)
        hostKeyStore = FleetHostKeyStore.init(appCtx)
        sudoVault = PqcSudoVault.init(appCtx)
        pqcTunnels = PqcTunnelManager().apply { bind(appCtx, preferences) }
        http = OkHttpClient.Builder()
            .socketFactory(PqcTunnelSocketFactory(pqcTunnels))
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(150, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
        localGguf = LocalGgufManager(appCtx, http)
        inferenceRouter = InferenceRouter(http, localGguf)
        routeMonitor = RouteMonitor(db.routeDao(), inferenceRouter)
        search = SearxngClient(http)
        vision = VisionClient(http)
        knowledgeVault = KnowledgeVaultEngine(appCtx, db, pqcIdentity)
    }

    suspend fun seed() = SeedRepository(db).ensureSeeded(if (::appCtxRef.isInitialized) appCtxRef else null)

    suspend fun clearStaleStreaming() {
        SeedRepository(db).clearStaleStreaming()
        runCatching { db.memoryDao().deleteCorruptedMemories() }
    }

    /** Sweeps avatar files no longer referenced by any character or mode. */
    suspend fun pruneAvatars(context: Context) {
        val refs = db.characterDao().getAll().map { it.avatarRef } +
            db.characterDao().getAllModes().map { it.avatarRef }
        AvatarStore.pruneUnused(context, refs)
        // Chat attachments are swept on the same pass. A deleted message or a wiped conversation
        // otherwise leaves its image on disk forever, and every backup would zip the pile.
        ImageStore.pruneUnused(
            context,
            db.messageDao().getAll().flatMap { ImageRefs.decode(it.imageRef) },
        )
    }

    /**
     * One-time repair for installs seeded before the built-in Yui modes switched to inheriting
     * effort. They shipped with effortOverride hard-set, which made the character's own
     * "Default Effort" switch permanently unreachable.
     */
    suspend fun repairModeEffortInherit() {
        if (preferences.modeEffortRepaired.first()) return
        db.characterDao().clearModeEffort(
            listOf(BuiltIns.MODE_YUI_CASUAL, BuiltIns.MODE_YUI_SECRETARY)
        )
        preferences.setModeEffortRepaired(true)
    }

    /**
     * One-time network repair:
     * - ROG Ally's Tailscale IP is 100.64.99.17; installs seeded with an older host keep the stale
     *   value forever because seeding never overwrites existing rows.
     * - Existing chats may carry route/effort overrides set before the "• this chat" indicator
     *   existed; clear them once so every chat starts from the character's actual settings.
     */
    /**
     * Built-in prompts live in code, but seeding never overwrites existing rows — so prompt
     * rewrites would never reach an installed app. Bump [BUILTIN_PROMPTS_VERSION] whenever the
     * built-in core prompts or mode overlays change and they'll refresh on next launch.
     * Only read-only built-in text is replaced; user-editable behaviorModifier is left alone.
     */
    const val BUILTIN_PROMPTS_VERSION = 10

    suspend fun refreshBuiltInPrompts() {
        if (preferences.promptsVersion.first() >= BUILTIN_PROMPTS_VERSION) return
        val characterDao = db.characterDao()
        characterDao.updateBuiltInCorePrompt(BuiltIns.CHARACTER_MIMI, BuiltIns.MIMI_CORE)
        characterDao.updateBuiltInCorePrompt(BuiltIns.CHARACTER_TESSA, BuiltIns.TESSA_CORE)
        characterDao.updateBuiltInCorePrompt(BuiltIns.CHARACTER_YUI, BuiltIns.YUI_CORE)
        characterDao.updateBuiltInCorePrompt(BuiltIns.CHARACTER_AOI, BuiltIns.AOI_CORE)
        characterDao.updateModeOverlay(BuiltIns.MODE_TESSA_LAB, BuiltIns.TESSA_LAB)
        characterDao.updateModeOverlay(BuiltIns.MODE_TESSA_LOCKIN, BuiltIns.TESSA_LOCKIN)
        characterDao.updateModeOverlay(BuiltIns.MODE_TESSA_CHAMELEON, BuiltIns.TESSA_CHAMELEON)
        characterDao.updateModeOverlay(BuiltIns.MODE_YUI_CASUAL, BuiltIns.YUI_CASUAL)
        characterDao.updateModeOverlay(BuiltIns.MODE_YUI_SECRETARY, BuiltIns.YUI_SECRETARY)
        characterDao.updateModeOverlay(BuiltIns.MODE_AOI_DAYLIGHT, BuiltIns.AOI_DAYLIGHT)
        characterDao.updateModeOverlay(BuiltIns.MODE_AOI_VEIL, BuiltIns.AOI_VEIL)
        preferences.setPromptsVersion(BUILTIN_PROMPTS_VERSION)
    }

    suspend fun repairNetworkDefaults() {
        if (preferences.networkRepairV2.first()) return
        db.routeDao().updateBuiltInHost(BuiltIns.ROUTE_ROG, "100.64.99.17")
        db.conversationDao().clearAllOverrides()
        preferences.setNetworkRepairV2(true)
    }
}
