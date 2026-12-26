package com.chirasu.mimiai.network

import com.chirasu.mimiai.MimiAiApp
import com.chirasu.mimiai.data.RouteDao
import com.chirasu.mimiai.data.RouteEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class RouteMonitor(
    private val routeDao: RouteDao,
    private val router: InferenceRouter,
) {
    enum class Status { CHECKING, ONLINE, OFFLINE, DISABLED }

    private val _statuses = MutableStateFlow<Map<String, Status>>(emptyMap())
    val statuses: StateFlow<Map<String, Status>> = _statuses

    // Full health details (served model, thinking capability) alongside the coarse status enum.
    private val _details = MutableStateFlow<Map<String, HealthResult>>(emptyMap())
    val details: StateFlow<Map<String, HealthResult>> = _details

    /** Auto-detected capability only; callers should prefer [effectiveThinking]. */
    fun supportsThinking(routeId: String?): Boolean? =
        routeId?.let { _details.value[it]?.supportsThinking }

    /**
     * A route's explicit override always wins over detection. Template sniffing can't tell a
     * Qwen3 hybrid from an Instruct build shipping the same template, so the user gets the
     * final say per device.
     */
    fun effectiveThinking(route: RouteEntity): Boolean? = when (route.thinkingSupport) {
        "on" -> true
        "off" -> false
        else -> _details.value[route.id]?.supportsThinking
    }
    private var job: Job? = null
    private val checkMutex = Mutex()
    private val consecutiveFailures = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val lastTrafficSuccessAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastCheckedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Records live proof that [routeId] just succeeded during an actual chat/vision request.
     * Immediately flips the status dot to [Status.ONLINE] so a route you are actively talking to
     * never stays stuck on a stale red/offline indicator.
     */
    fun markOnline(routeId: String, servedModel: String? = null, latencyMs: Long = 0L) {
        val now = System.currentTimeMillis()
        lastTrafficSuccessAt[routeId] = now
        lastCheckedAt[routeId] = now
        consecutiveFailures.remove(routeId)
        _statuses.value = _statuses.value + (routeId to Status.ONLINE)
        val prev = _details.value[routeId]
        val models = when {
            !servedModel.isNullOrBlank() -> (listOf(servedModel) + prev?.models.orEmpty()).distinct()
            else -> prev?.models.orEmpty()
        }
        _details.value = _details.value + (
            routeId to HealthResult(
                reachable = true,
                latencyMs = if (latencyMs > 0L) latencyMs else (prev?.latencyMs ?: 0L),
                detail = if (!servedModel.isNullOrBlank()) "Active • serving $servedModel" else (prev?.detail?.takeIf { prev.reachable } ?: "Reachable"),
                models = models,
                supportsThinking = prev?.supportsThinking,
                contextTokens = prev?.contextTokens,
                supportsVision = prev?.supportsVision,
            )
            )
    }

    /** True if [routeId] hasn't been checked within [maxAgeMs]. */
    fun isStale(routeId: String, maxAgeMs: Long = 15_000L): Boolean {
        val at = lastCheckedAt[routeId] ?: return true
        return (System.currentTimeMillis() - at) >= maxAgeMs
    }

    // Owned by the monitor, not by whichever screen happened to call start() first. A
    // composition- or ViewModel-scoped job would die when that screen went away and leave
    // every other screen's status dots frozen.
    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Suppress("UNUSED_PARAMETER")
    fun start(scope: CoroutineScope? = null, intervalMs: Long = 20_000L) {
        if (job?.isActive == true) return
        job = monitorScope.launch {
            while (isActive) {
                // Polling every 20s forever — including fully backgrounded — was pointless radio
                // and battery drain, and it's what filled the llama.cpp logs with /health spam.
                if (MimiAiApp.isForeground) {
                    checkAll()
                    delay(intervalMs)
                } else {
                    // Backgrounded: statuses simply go stale until the app is opened again.
                    delay(BACKGROUND_IDLE_MS)
                }
            }
        }
    }

    suspend fun checkAll(force: Boolean = false) {
        // Coalesce overlapping sweeps (e.g. cold startup + foreground lifecycle + VPN callback)
        // so we never fire duplicate parallel health checks against the same nodes.
        if (!checkMutex.tryLock()) {
            checkMutex.withLock { /* await the in-flight sweep and return fresh statuses */ }
            return
        }
        try {
            coroutineScope {
                val routes = routeDao.getAll()
                val disabled = routes.filter { !it.isEnabled }
                val enabled = routes.filter { it.isEnabled }

                var working = _statuses.value.toMutableMap()
                disabled.forEach {
                    working[it.id] = Status.DISABLED
                    consecutiveFailures.remove(it.id)
                }
                enabled.forEach {
                    val prev = working[it.id]
                    if (prev == null || prev == Status.DISABLED) {
                        working[it.id] = Status.CHECKING
                    }
                }
                _statuses.value = working.toMap()

                val (metaRoutes, concreteRoutes) = enabled.partition {
                    it.backendType == "AUTO" || it.backendType == "SMART_AUTO"
                }
                val concreteResults = concreteRoutes.map { route ->
                    async {
                        val health = router.health(route)
                        if (health.reachable && TailnetGuard.isTailnetHost(route.host)) {
                            TailnetGuard.recordReachable("${route.host}:${route.port}")
                        }
                        route.id to health
                    }
                }.awaitAll()

                val now = System.currentTimeMillis()
                working = _statuses.value.toMutableMap()
                val updatedDetails = _details.value.toMutableMap()
                concreteResults.forEach { (id, health) ->
                    lastCheckedAt[id] = now
                    if (health.reachable) {
                        consecutiveFailures.remove(id)
                        working[id] = Status.ONLINE
                        updatedDetails[id] = health
                    } else {
                        val fails = (consecutiveFailures[id] ?: 0) + 1
                        consecutiveFailures[id] = fails
                        val wasOnline = working[id] == Status.ONLINE
                        val recentTraffic = (now - (lastTrafficSuccessAt[id] ?: 0L)) < TRAFFIC_GRACE_MS
                        // During background sweeps, tolerate 1 transient probe miss if the route
                        // was already ONLINE or actively serving chat traffic (e.g. GPU busy
                        // generating tokens or DERP wakeup). Manual force refreshes report immediately.
                        if (!force && (recentTraffic || (wasOnline && fails < 2))) {
                            working[id] = Status.ONLINE
                        } else {
                            working[id] = Status.OFFLINE
                            updatedDetails[id] = health
                        }
                    }
                }
                _statuses.value = working.toMap()
                _details.value = updatedDetails.toMap()

                // Evaluate meta routes (Smart Auto, MoE) AFTER concrete statuses are published
                // so they immediately reflect live online node counts and best context windows.
                if (metaRoutes.isNotEmpty()) {
                    val metaResults = metaRoutes.map { route ->
                        async { route.id to router.health(route) }
                    }.awaitAll()
                    val workingMeta = _statuses.value.toMutableMap()
                    val detailsMeta = _details.value.toMutableMap()
                    metaResults.forEach { (id, health) ->
                        lastCheckedAt[id] = now
                        workingMeta[id] = if (health.reachable) Status.ONLINE else Status.OFFLINE
                        detailsMeta[id] = health
                    }
                    _statuses.value = workingMeta.toMap()
                    _details.value = detailsMeta.toMap()
                }
            }
        } finally {
            checkMutex.unlock()
        }
    }

    private companion object {
        const val BACKGROUND_IDLE_MS = 60_000L
        const val TRAFFIC_GRACE_MS = 60_000L
    }

    suspend fun checkOne(routeId: String): HealthResult {
        val route = routeDao.getById(routeId) ?: return HealthResult(false, detail = "Route not found")
        _statuses.value = _statuses.value + (routeId to Status.CHECKING)
        val result = router.health(route)
        lastCheckedAt[routeId] = System.currentTimeMillis()
        if (result.reachable) {
            consecutiveFailures.remove(routeId)
            if (TailnetGuard.isTailnetHost(route.host)) {
                TailnetGuard.recordReachable("${route.host}:${route.port}")
            }
        } else {
            consecutiveFailures[routeId] = 2
        }
        _statuses.value = _statuses.value + (routeId to if (result.reachable) Status.ONLINE else Status.OFFLINE)
        _details.value = _details.value + (routeId to result)
        return result
    }
}
