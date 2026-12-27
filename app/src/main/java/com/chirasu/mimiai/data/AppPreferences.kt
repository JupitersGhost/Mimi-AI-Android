package com.chirasu.mimiai.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "mimi_ai_settings")

class AppPreferences(private val context: Context) {
    private object Keys {
        val selectedCharacter = stringPreferencesKey("selected_character")
        val lastConversation = stringPreferencesKey("last_conversation")
        val notifyReplies = booleanPreferencesKey("notify_replies")
        val notificationPreview = booleanPreferencesKey("notification_preview")
        val autoMemory = booleanPreferencesKey("auto_memory")
        val modeEffortRepaired = booleanPreferencesKey("mode_effort_inherit_repaired")
        val networkRepairV2 = booleanPreferencesKey("network_repair_v2")
        val ttsEngine = stringPreferencesKey("tts_engine")
        val autoSpeak = booleanPreferencesKey("auto_speak")
        val sttOnDevice = booleanPreferencesKey("stt_on_device")
        val promptsVersion = intPreferencesKey("builtin_prompts_version")
        val promptOverride = booleanPreferencesKey("prompt_override")
        val searchUrl = stringPreferencesKey("search_url")
        val searchMaxResults = intPreferencesKey("search_max_results")
        val searchSnippetChars = intPreferencesKey("search_snippet_chars")
        val autoFailover = booleanPreferencesKey("auto_failover")
        val searchArmed = booleanPreferencesKey("search_armed")
        val messagePageSize = intPreferencesKey("message_page_size")
        val visionRouteId = stringPreferencesKey("vision_route_id")
        val visionModel = stringPreferencesKey("vision_model")
        val visionEnabled = booleanPreferencesKey("vision_enabled")
        val geminiVoiceEnabled = booleanPreferencesKey("gemini_voice_enabled")
        val geminiApiKey = stringPreferencesKey("gemini_api_key")
        val geminiVoiceName = stringPreferencesKey("gemini_voice_name")
        val onboardVoiceName = stringPreferencesKey("onboard_voice_name")
        val lanTtsEnabled = booleanPreferencesKey("lan_tts_enabled")
        val lanTtsUrl = stringPreferencesKey("lan_tts_url")
        val lanTtsModel = stringPreferencesKey("lan_tts_model")
        val perCharacterVoices = booleanPreferencesKey("per_character_voices")
        val fleetSshUser = stringPreferencesKey("fleet_ssh_user")
        val fleetSshPassword = stringPreferencesKey("fleet_ssh_password")
        val fleetSshKey = stringPreferencesKey("fleet_ssh_key")
        val fleetSshPort = intPreferencesKey("fleet_ssh_port")
        val fleetKeyedNodes = stringPreferencesKey("fleet_keyed_nodes")
        val fleetNodeAccounts = stringPreferencesKey("fleet_node_accounts")
        val fleetAutoPingSec = intPreferencesKey("fleet_auto_ping_sec")
        val fleetConfirmDestructive = booleanPreferencesKey("fleet_confirm_destructive")
        val pqcWrapMode = stringPreferencesKey("pqc_wrap_mode")
        val pqcBastionHost = stringPreferencesKey("pqc_bastion_host")
        val syncHost = stringPreferencesKey("tailnet_sync_host")
        val syncPassphrase = stringPreferencesKey("tailnet_sync_passphrase")
        val lastSyncSummary = stringPreferencesKey("tailnet_last_sync_summary")
        val biometricLockEnabled = booleanPreferencesKey("biometric_lock_enabled")
        val biometricGraceSec = intPreferencesKey("biometric_grace_sec")
        val fleetWatchdogEnabled = booleanPreferencesKey("fleet_watchdog_enabled")
        val fleetWatchdogIntervalMin = intPreferencesKey("fleet_watchdog_interval_min")
        val fleetWatchdogLastStates = stringPreferencesKey("fleet_watchdog_last_states")
        val fleetWatchdogPendingFlaps = stringPreferencesKey("fleet_watchdog_pending_flaps")
        val fleetWatchdogLastSummary = stringPreferencesKey("fleet_watchdog_last_summary")
        val fleetWatchdogLastSweepMs = longPreferencesKey("fleet_watchdog_last_sweep_ms")
        val fleetFullRootOverseer = booleanPreferencesKey("fleet_full_root_overseer")
        val overseerCollectorUrl = stringPreferencesKey("overseer_collector_url")
        val headscaleApiUrl = stringPreferencesKey("headscale_api_url")
        val headscaleApiKey = stringPreferencesKey("headscale_api_key")
        val pqcAutoSyncEnabled = booleanPreferencesKey("pqc_auto_sync_enabled")
        val pqcSyncPeerId = stringPreferencesKey("pqc_sync_peer_id")
        val pqcLastConsumedInboxHash = stringPreferencesKey("pqc_last_consumed_inbox_hash")
        val sreAutoHealTier0 = booleanPreferencesKey("sre_auto_heal_tier0")
        val overseerSecondaryCollectorUrl = stringPreferencesKey("overseer_secondary_collector_url")
        val overseerNtfyUrl = stringPreferencesKey("overseer_ntfy_url")
        val autoWakeGpuRoutes = booleanPreferencesKey("auto_wake_gpu_routes")
        val idleGpuSuspendMin = intPreferencesKey("idle_gpu_suspend_min")
        val fleetConfigRagAutoSync = booleanPreferencesKey("fleet_config_rag_auto_sync")
    }

    val selectedCharacterId: Flow<String> = context.dataStore.data.map {
        it[Keys.selectedCharacter] ?: BuiltIns.CHARACTER_MIMI
    }

    val lastConversationId: Flow<String?> = context.dataStore.data.map { it[Keys.lastConversation] }
    val notifyReplies: Flow<Boolean> = context.dataStore.data.map { it[Keys.notifyReplies] ?: true }
    val notificationPreview: Flow<Boolean> = context.dataStore.data.map { it[Keys.notificationPreview] ?: false }
    val autoMemory: Flow<Boolean> = context.dataStore.data.map { it[Keys.autoMemory] ?: true }
    val modeEffortRepaired: Flow<Boolean> = context.dataStore.data.map { it[Keys.modeEffortRepaired] ?: false }
    val networkRepairV2: Flow<Boolean> = context.dataStore.data.map { it[Keys.networkRepairV2] ?: false }

    /** null = system default engine. */
    val ttsEngine: Flow<String?> = context.dataStore.data.map { it[Keys.ttsEngine]?.takeIf { e -> e.isNotBlank() } }
    val autoSpeak: Flow<Boolean> = context.dataStore.data.map { it[Keys.autoSpeak] ?: false }
    val sttOnDevice: Flow<Boolean> = context.dataStore.data.map { it[Keys.sttOnDevice] ?: true }
    val promptsVersion: Flow<Int> = context.dataStore.data.map { it[Keys.promptsVersion] ?: 0 }

    /** Unlocks direct editing of protected built-in core prompts and mode overlays. */
    val promptOverride: Flow<Boolean> = context.dataStore.data.map { it[Keys.promptOverride] ?: false }

    // Absent key -> ship the known instance so search works out of the box. An explicitly saved
    // blank stays blank, so clearing it in the UI still means "off".
    val searchUrl: Flow<String> = context.dataStore.data.map {
        it[Keys.searchUrl] ?: BuiltIns.DEFAULT_SEARCH_URL
    }
    // Defaults sized for a 4096-token context: ~5 results at 240 chars is roughly 400-500 tokens.
    val searchMaxResults: Flow<Int> = context.dataStore.data.map { it[Keys.searchMaxResults] ?: 5 }
    val searchSnippetChars: Flow<Int> = context.dataStore.data.map { it[Keys.searchSnippetChars] ?: 240 }

    /** Fall back to another online backend when the preferred one is unreachable. */
    val autoFailover: Flow<Boolean> = context.dataStore.data.map { it[Keys.autoFailover] ?: true }

    /**
     * Global, not per-conversation: arming search in one chat should mean every character can
     * use it. Per-chat arming meant a new chat, or switching to Yui, silently lost it.
     */
    val searchArmed: Flow<Boolean> = context.dataStore.data.map { it[Keys.searchArmed] ?: true }

    /**
     * One node describes images for every character, the way searchUrl is one instance for every
     * character. Per-character vision would mean configuring the same small model repeatedly for
     * a job that has nothing to do with who is talking.
     * null = fall back to whichever enabled route declares it can see.
     */
    val visionRouteId: Flow<String?> = context.dataStore.data.map {
        it[Keys.visionRouteId]?.takeIf { id -> id.isNotBlank() }
    }
    val visionModel: Flow<String> = context.dataStore.data.map {
        it[Keys.visionModel]?.takeIf { m -> m.isNotBlank() } ?: BuiltIns.DEFAULT_VISION_MODEL
    }
    val visionEnabled: Flow<Boolean> = context.dataStore.data.map { it[Keys.visionEnabled] ?: true }

    val geminiVoiceEnabled: Flow<Boolean> = context.dataStore.data.map { it[Keys.geminiVoiceEnabled] ?: false }
    val geminiApiKey: Flow<String> = context.dataStore.data.map { it[Keys.geminiApiKey] ?: "" }
    val geminiVoiceName: Flow<String> = context.dataStore.data.map { it[Keys.geminiVoiceName] ?: "Aoede" }
    val onboardVoiceName: Flow<String?> = context.dataStore.data.map { it[Keys.onboardVoiceName]?.takeIf { s -> s.isNotBlank() } }
    val lanTtsEnabled: Flow<Boolean> = context.dataStore.data.map { it[Keys.lanTtsEnabled] ?: false }
    val lanTtsUrl: Flow<String> = context.dataStore.data.map { it[Keys.lanTtsUrl] ?: "" }
    val lanTtsModel: Flow<String> = context.dataStore.data.map { it[Keys.lanTtsModel]?.takeIf { m -> m.isNotBlank() } ?: "kokoro" }
    val perCharacterVoices: Flow<Boolean> = context.dataStore.data.map { it[Keys.perCharacterVoices] ?: true }
    val fleetSshUser: Flow<String> = context.dataStore.data.map { it[Keys.fleetSshUser] ?: "meshadmin" }
    /** Decrypted on read; stored AES-GCM encrypted with an Android Keystore key. */
    val fleetSshPassword: Flow<String> = context.dataStore.data.map {
        com.chirasu.mimiai.util.SecretBox.decrypt(it[Keys.fleetSshPassword] ?: "")
    }
    val fleetSshKey: Flow<String> = context.dataStore.data.map { it[Keys.fleetSshKey] ?: "" }
    val fleetSshPort: Flow<Int> = context.dataStore.data.map { it[Keys.fleetSshPort] ?: 22 }

    suspend fun setSelectedCharacter(id: String) = context.dataStore.edit { it[Keys.selectedCharacter] = id }
    suspend fun setLastConversation(id: String) = context.dataStore.edit { it[Keys.lastConversation] = id }
    suspend fun setNotifyReplies(enabled: Boolean) = context.dataStore.edit { it[Keys.notifyReplies] = enabled }
    suspend fun setNotificationPreview(enabled: Boolean) = context.dataStore.edit { it[Keys.notificationPreview] = enabled }
    suspend fun setAutoMemory(enabled: Boolean) = context.dataStore.edit { it[Keys.autoMemory] = enabled }
    suspend fun setModeEffortRepaired(done: Boolean) = context.dataStore.edit { it[Keys.modeEffortRepaired] = done }
    suspend fun setNetworkRepairV2(done: Boolean) = context.dataStore.edit { it[Keys.networkRepairV2] = done }
    suspend fun setTtsEngine(pkg: String?) = context.dataStore.edit { it[Keys.ttsEngine] = pkg.orEmpty() }
    suspend fun setAutoSpeak(enabled: Boolean) = context.dataStore.edit { it[Keys.autoSpeak] = enabled }
    suspend fun setSttOnDevice(enabled: Boolean) = context.dataStore.edit { it[Keys.sttOnDevice] = enabled }
    suspend fun setPromptsVersion(v: Int) = context.dataStore.edit { it[Keys.promptsVersion] = v }
    suspend fun setPromptOverride(enabled: Boolean) = context.dataStore.edit { it[Keys.promptOverride] = enabled }
    suspend fun setSearchUrl(url: String) = context.dataStore.edit { it[Keys.searchUrl] = url.trim() }
    suspend fun setSearchMaxResults(n: Int) = context.dataStore.edit { it[Keys.searchMaxResults] = n }
    suspend fun setSearchSnippetChars(n: Int) = context.dataStore.edit { it[Keys.searchSnippetChars] = n }
    suspend fun setAutoFailover(enabled: Boolean) = context.dataStore.edit { it[Keys.autoFailover] = enabled }
    suspend fun setSearchArmed(enabled: Boolean) = context.dataStore.edit { it[Keys.searchArmed] = enabled }
    suspend fun setVisionRouteId(id: String?) = context.dataStore.edit { it[Keys.visionRouteId] = id.orEmpty() }
    suspend fun setVisionModel(model: String) = context.dataStore.edit { it[Keys.visionModel] = model.trim() }
    suspend fun setVisionEnabled(enabled: Boolean) = context.dataStore.edit { it[Keys.visionEnabled] = enabled }
    suspend fun setGeminiVoiceEnabled(enabled: Boolean) = context.dataStore.edit { it[Keys.geminiVoiceEnabled] = enabled }
    suspend fun setGeminiApiKey(key: String) = context.dataStore.edit { it[Keys.geminiApiKey] = key.trim() }
    suspend fun setGeminiVoiceName(name: String) = context.dataStore.edit { it[Keys.geminiVoiceName] = name.trim() }
    suspend fun setOnboardVoiceName(name: String?) = context.dataStore.edit { it[Keys.onboardVoiceName] = name.orEmpty() }
    suspend fun setLanTtsEnabled(enabled: Boolean) = context.dataStore.edit { it[Keys.lanTtsEnabled] = enabled }
    suspend fun setLanTtsUrl(url: String) = context.dataStore.edit { it[Keys.lanTtsUrl] = url.trim() }
    suspend fun setLanTtsModel(model: String) = context.dataStore.edit { it[Keys.lanTtsModel] = model.trim().ifBlank { "kokoro" } }
    suspend fun setPerCharacterVoices(enabled: Boolean) = context.dataStore.edit { it[Keys.perCharacterVoices] = enabled }
    suspend fun setFleetSshUser(u: String) = context.dataStore.edit { it[Keys.fleetSshUser] = u.trim() }
    suspend fun setFleetSshPassword(p: String) = context.dataStore.edit {
        it[Keys.fleetSshPassword] = com.chirasu.mimiai.util.SecretBox.encrypt(p)
    }

    /** One-time upgrade of a plaintext password saved by older builds. */
    suspend fun migrateFleetPasswordEncryption() = context.dataStore.edit { prefs ->
        val stored = prefs[Keys.fleetSshPassword].orEmpty()
        if (stored.isNotEmpty() && !com.chirasu.mimiai.util.SecretBox.isEncrypted(stored)) {
            prefs[Keys.fleetSshPassword] = com.chirasu.mimiai.util.SecretBox.encrypt(stored)
        }
    }
    suspend fun setFleetSshKey(k: String) = context.dataStore.edit { it[Keys.fleetSshKey] = k.trim() }
    suspend fun setFleetSshPort(p: Int) = context.dataStore.edit { it[Keys.fleetSshPort] = p }

    /** Seconds between automatic fleet ping sweeps while the Constellation tab is open; 0 = off. */
    val fleetAutoPingSec: Flow<Int> = context.dataStore.data.map { it[Keys.fleetAutoPingSec] ?: 0 }
    suspend fun setFleetAutoPingSec(s: Int) = context.dataStore.edit { it[Keys.fleetAutoPingSec] = s }

    /** Require inline Confirm / Cancel in chat before executing Reboot or Apply Updates. */
    val fleetConfirmDestructive: Flow<Boolean> = context.dataStore.data.map { it[Keys.fleetConfirmDestructive] ?: true }
    suspend fun setFleetConfirmDestructive(enabled: Boolean) = context.dataStore.edit { it[Keys.fleetConfirmDestructive] = enabled }

    /**
     * Zero-touch Hybrid PQC SSH wrapping for Tailnet HTTP traffic (Ollama, llama.cpp, Vision, SearXNG):
     * - "AUTO"   : wrap via direct PQC SSH or PQC bastion; fall back to direct WireGuard if unavailable.
     * - "STRICT" : require Hybrid PQC tunnel; refuse un-wrapped Tailnet HTTP connections.
     * - "OFF"    : disable SSH PQC wrapping for HTTP routes.
     */
    val pqcWrapMode: Flow<String> = context.dataStore.data.map {
        when (it[Keys.pqcWrapMode]?.uppercase()) {
            "OFF", "AUTO", "STRICT" -> it[Keys.pqcWrapMode]!!.uppercase()
            else -> "AUTO"
        }
    }
    suspend fun setPqcWrapMode(mode: String) = context.dataStore.edit {
        val clean = mode.trim().uppercase()
        it[Keys.pqcWrapMode] = if (clean in setOf("OFF", "AUTO", "STRICT")) clean else "AUTO"
    }

    /**
     * PQC-capable Linux bastion node used as a zero-touch relay when a target (such as a Windows
     * workstation or older OpenSSH host) cannot negotiate Hybrid PQC directly. Blank disables relay.
     */
    val pqcBastionHost: Flow<String> = context.dataStore.data.map {
        it[Keys.pqcBastionHost] ?: "demo-bastion"
    }
    suspend fun setPqcBastionHost(hostname: String) = context.dataStore.edit {
        it[Keys.pqcBastionHost] = hostname.trim()
    }

    /** Target Tailnet Linux host for encrypted cross-device snapshot sync (S25 Ultra ↔ Pixel). */
    val syncHost: Flow<String> = context.dataStore.data.map {
        it[Keys.syncHost]?.takeIf { h -> h.isNotBlank() } ?: "demo-lab"
    }
    suspend fun setSyncHost(hostname: String) = context.dataStore.edit {
        it[Keys.syncHost] = hostname.trim()
    }

    /** AES-256-GCM sync passphrase, stored encrypted via Android Keystore [SecretBox]. */
    val syncPassphrase: Flow<String> = context.dataStore.data.map {
        com.chirasu.mimiai.util.SecretBox.decrypt(it[Keys.syncPassphrase] ?: "")
    }
    suspend fun setSyncPassphrase(passphrase: String) = context.dataStore.edit {
        it[Keys.syncPassphrase] = if (passphrase.isBlank()) "" else com.chirasu.mimiai.util.SecretBox.encrypt(passphrase)
    }

    /** Human-readable status of the most recent Tailnet sync push/pull. */
    val lastSyncSummary: Flow<String> = context.dataStore.data.map { it[Keys.lastSyncSummary] ?: "" }
    suspend fun setLastSyncSummary(summary: String) = context.dataStore.edit {
        it[Keys.lastSyncSummary] = summary.trim()
    }

    /** Optional biometric / device-credential lock when returning to Mimi-AI after [biometricGraceSec]. */
    val biometricLockEnabled: Flow<Boolean> = context.dataStore.data.map { it[Keys.biometricLockEnabled] ?: false }
    suspend fun setBiometricLockEnabled(enabled: Boolean) = context.dataStore.edit { it[Keys.biometricLockEnabled] = enabled }

    /** Seconds in background before biometric lock triggers (0 = immediate, default 300 = 5 min). */
    val biometricGraceSec: Flow<Int> = context.dataStore.data.map { it[Keys.biometricGraceSec] ?: 300 }
    suspend fun setBiometricGraceSec(sec: Int) = context.dataStore.edit { it[Keys.biometricGraceSec] = sec.coerceAtLeast(0) }

    /** Proactive background Fleet Watchdog (notifies when Constellation nodes go Offline <-> Online). */
    val fleetWatchdogEnabled: Flow<Boolean> = context.dataStore.data.map { it[Keys.fleetWatchdogEnabled] ?: false }
    suspend fun setFleetWatchdogEnabled(enabled: Boolean) = context.dataStore.edit { it[Keys.fleetWatchdogEnabled] = enabled }

    /** Minutes between Fleet Watchdog background sweeps (15, 30, 60). */
    val fleetWatchdogIntervalMin: Flow<Int> = context.dataStore.data.map { it[Keys.fleetWatchdogIntervalMin] ?: 15 }
    suspend fun setFleetWatchdogIntervalMin(min: Int) = context.dataStore.edit { it[Keys.fleetWatchdogIntervalMin] = min.coerceAtLeast(15) }

    /** JSON map of hostname -> last known boolean online state for Fleet Watchdog transition diffing. */
    val fleetWatchdogLastStates: Flow<String> = context.dataStore.data.map { it[Keys.fleetWatchdogLastStates] ?: "" }
    suspend fun setFleetWatchdogLastStates(json: String) = context.dataStore.edit { it[Keys.fleetWatchdogLastStates] = json }

    /** JSON map of hostname -> pending boolean transition for 2-strike flap debouncing. */
    val fleetWatchdogPendingFlaps: Flow<String> = context.dataStore.data.map { it[Keys.fleetWatchdogPendingFlaps] ?: "" }
    suspend fun setFleetWatchdogPendingFlaps(json: String) = context.dataStore.edit { it[Keys.fleetWatchdogPendingFlaps] = json }

    /** Latest Watchdog summary string shown on home-screen widgets & Quick Settings tile. */
    val fleetWatchdogLastSummary: Flow<String> = context.dataStore.data.map { it[Keys.fleetWatchdogLastSummary] ?: "" }
    val fleetWatchdogLastSweepMs: Flow<Long> = context.dataStore.data.map { it[Keys.fleetWatchdogLastSweepMs] ?: 0L }
    suspend fun setFleetWatchdogSnapshot(summary: String, timestampMs: Long = System.currentTimeMillis()) = context.dataStore.edit {
        it[Keys.fleetWatchdogLastSummary] = summary.trim()
        it[Keys.fleetWatchdogLastSweepMs] = timestampMs
    }

    /**
     * Explicit opt-in for full `NOPASSWD: ALL` sudoers provisioning on Linux nodes.
     * Defaults to `false` (least-privilege scoped Overseer sudoers for telemetry, journals, and services).
     */
    val fleetFullRootOverseer: Flow<Boolean> = context.dataStore.data.map { it[Keys.fleetFullRootOverseer] ?: false }
    suspend fun setFleetFullRootOverseer(enabled: Boolean) = context.dataStore.edit { it[Keys.fleetFullRootOverseer] = enabled }

    /** Optional central Overseer Collector endpoint (e.g. `http://100.64.99.3:8787/snapshot`) to offload mobile polling. */
    val overseerCollectorUrl: Flow<String> = context.dataStore.data.map { it[Keys.overseerCollectorUrl] ?: "" }
    suspend fun setOverseerCollectorUrl(url: String) = context.dataStore.edit { it[Keys.overseerCollectorUrl] = url.trim() }

    /** Optional Headscale REST API URL (e.g. `http://100.64.99.3:8080`) for native Tailnet control plane operations. */
    val headscaleApiUrl: Flow<String> = context.dataStore.data.map { it[Keys.headscaleApiUrl] ?: "" }
    suspend fun setHeadscaleApiUrl(url: String) = context.dataStore.edit { it[Keys.headscaleApiUrl] = url.trim().trimEnd('/') }

    /** Headscale API bearer key, stored encrypted via Android Keystore [SecretBox]. */
    val headscaleApiKey: Flow<String> = context.dataStore.data.map {
        com.chirasu.mimiai.util.SecretBox.decrypt(it[Keys.headscaleApiKey] ?: "")
    }
    suspend fun setHeadscaleApiKey(apiKey: String) = context.dataStore.edit {
        it[Keys.headscaleApiKey] = if (apiKey.isBlank()) "" else com.chirasu.mimiai.util.SecretBox.encrypt(apiKey.trim())
    }

    /** Automatic PQC Mirror Sync with paired device over Tailnet relay. */
    val pqcAutoSyncEnabled: Flow<Boolean> = context.dataStore.data.map { it[Keys.pqcAutoSyncEnabled] ?: false }
    suspend fun setPqcAutoSyncEnabled(enabled: Boolean) = context.dataStore.edit { it[Keys.pqcAutoSyncEnabled] = enabled }

    /** Selected paired peer deviceId for 1-tap / automatic PQC Mirror Sync. */
    val pqcSyncPeerId: Flow<String> = context.dataStore.data.map { it[Keys.pqcSyncPeerId] ?: "" }
    suspend fun setPqcSyncPeerId(id: String) = context.dataStore.edit { it[Keys.pqcSyncPeerId] = id.trim() }

    /** SHA-256 hex digest of the last consumed PQC Mirror Sync peer inbox to skip redundant merges. */
    val pqcLastConsumedInboxHash: Flow<String> = context.dataStore.data.map { it[Keys.pqcLastConsumedInboxHash] ?: "" }
    suspend fun setPqcLastConsumedInboxHash(hash: String) = context.dataStore.edit { it[Keys.pqcLastConsumedInboxHash] = hash.trim() }

    /** Tier-0 Autonomous SRE Self-Healing for allowlisted crashed AI/search daemons & journal bloat. */
    val sreAutoHealTier0: Flow<Boolean> = context.dataStore.data.map { it[Keys.sreAutoHealTier0] ?: false }
    suspend fun setSreAutoHealTier0(enabled: Boolean) = context.dataStore.edit { it[Keys.sreAutoHealTier0] = enabled }

    /** Secondary HA Collector endpoint (e.g. `http://100.64.99.1:8787/snapshot` on demo-headscale). */
    val overseerSecondaryCollectorUrl: Flow<String> = context.dataStore.data.map { it[Keys.overseerSecondaryCollectorUrl] ?: "" }
    suspend fun setOverseerSecondaryCollectorUrl(url: String) = context.dataStore.edit { it[Keys.overseerSecondaryCollectorUrl] = url.trim() }

    /** Self-hosted Tailnet `ntfy` topic URL for sub-second event-driven alerts & pre-triage. */
    val overseerNtfyUrl: Flow<String> = context.dataStore.data.map { it[Keys.overseerNtfyUrl] ?: "" }
    suspend fun setOverseerNtfyUrl(url: String) = context.dataStore.edit { it[Keys.overseerNtfyUrl] = url.trim() }

    /** Automatically send Wake-on-LAN via jump SBC when a sleeping GPU route is requested. */
    val autoWakeGpuRoutes: Flow<Boolean> = context.dataStore.data.map { it[Keys.autoWakeGpuRoutes] ?: true }
    suspend fun setAutoWakeGpuRoutes(enabled: Boolean) = context.dataStore.edit { it[Keys.autoWakeGpuRoutes] = enabled }

    /** Optional idle minutes before suspending woken GPU rigs (0 = disabled). */
    val idleGpuSuspendMin: Flow<Int> = context.dataStore.data.map { it[Keys.idleGpuSuspendMin] ?: 0 }
    suspend fun setIdleGpuSuspendMin(min: Int) = context.dataStore.edit { it[Keys.idleGpuSuspendMin] = min.coerceAtLeast(0) }

    /** Automatically index sanitized fleet host configs into the PQC Knowledge Vault. */
    val fleetConfigRagAutoSync: Flow<Boolean> = context.dataStore.data.map { it[Keys.fleetConfigRagAutoSync] ?: true }
    suspend fun setFleetConfigRagAutoSync(enabled: Boolean) = context.dataStore.edit { it[Keys.fleetConfigRagAutoSync] = enabled }

    /** Hostnames where Mimi's key has been verified to work without a password. */
    val fleetKeyedNodes: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.fleetKeyedNodes].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }
    suspend fun setFleetNodeKeyed(hostname: String, keyed: Boolean) = context.dataStore.edit { prefs ->
        val current = prefs[Keys.fleetKeyedNodes].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
        if (keyed) current.add(hostname) else current.remove(hostname)
        prefs[Keys.fleetKeyedNodes] = current.sorted().joinToString(",")
    }

    /** Custom per-node SSH account overrides (hostname -> username). */
    val fleetNodeAccounts: Flow<Map<String, String>> = context.dataStore.data.map { prefs ->
        prefs[Keys.fleetNodeAccounts].orEmpty()
            .split(',')
            .mapNotNull { entry ->
                val idx = entry.indexOf('=')
                if (idx <= 0) null
                else entry.substring(0, idx).trim() to entry.substring(idx + 1).trim()
            }
            .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
            .toMap()
    }

    fun fleetAccountFor(node: FleetNode): Flow<String> = fleetNodeAccounts.map { map ->
        map[node.hostname]?.takeIf { it.isNotBlank() } ?: node.defaultUser
    }

    suspend fun setFleetNodeAccount(hostname: String, account: String) = context.dataStore.edit { prefs ->
        val current = prefs[Keys.fleetNodeAccounts].orEmpty()
            .split(',')
            .mapNotNull { entry ->
                val idx = entry.indexOf('=')
                if (idx <= 0) null
                else entry.substring(0, idx).trim() to entry.substring(idx + 1).trim()
            }
            .toMap()
            .toMutableMap()
        val clean = account.trim()
        if (clean.isBlank()) current.remove(hostname) else current[hostname] = clean
        prefs[Keys.fleetNodeAccounts] = current.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
    }

    /** Merges a map of hostname -> username overrides without clobbering existing local entries. */
    suspend fun mergeFleetNodeAccounts(incoming: Map<String, String>) = context.dataStore.edit { prefs ->
        val current = prefs[Keys.fleetNodeAccounts].orEmpty()
            .split(',')
            .mapNotNull { entry ->
                val idx = entry.indexOf('=')
                if (idx <= 0) null
                else entry.substring(0, idx).trim() to entry.substring(idx + 1).trim()
            }
            .toMap()
            .toMutableMap()
        incoming.forEach { (host, user) ->
            if (host.isNotBlank() && user.isNotBlank() && host !in current) {
                current[host.trim()] = user.trim()
            }
        }
        prefs[Keys.fleetNodeAccounts] = current.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
    }

    /** Merges a set of keyed hostnames into [fleetKeyedNodes]. */
    suspend fun mergeFleetKeyedNodes(incoming: Set<String>) = context.dataStore.edit { prefs ->
        val current = prefs[Keys.fleetKeyedNodes].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
        incoming.map { it.trim() }.filter { it.isNotEmpty() }.forEach { current.add(it) }
        prefs[Keys.fleetKeyedNodes] = current.sorted().joinToString(",")
    }
}
