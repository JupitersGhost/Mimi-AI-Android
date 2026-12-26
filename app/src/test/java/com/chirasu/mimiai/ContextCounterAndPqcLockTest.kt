package com.chirasu.mimiai

import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.RouteEntity
import com.chirasu.mimiai.network.HealthResult
import com.chirasu.mimiai.network.RouteMonitor
import com.chirasu.mimiai.network.TokenBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCounterAndPqcLockTest {

    private fun route(
        id: String,
        name: String,
        backend: String,
        contextWindow: Int? = null,
    ) = RouteEntity(
        id = id,
        displayName = name,
        host = "100.64.99.26",
        port = 8080,
        backendType = backend,
        model = "qwen3.6-32b",
        contextWindow = contextWindow,
    )

    @Test
    fun formatCompactProducesCleanMobileLabels() {
        assertEquals("512", TokenBudget.formatCompact(512))
        assertEquals("4K", TokenBudget.formatCompact(4096))
        assertEquals("8K", TokenBudget.formatCompact(8192))
        assertEquals("32K", TokenBudget.formatCompact(32768))
        assertEquals("128K", TokenBudget.formatCompact(131072))
        assertEquals("1.5K", TokenBudget.formatCompact(1500))
        assertEquals("4K", TokenBudget.formatCompact(4000))
    }

    @Test
    fun resolveDeviceWindowRespectsDifferentWindowsPerDeviceAndFailover() {
        val w5500 = route(BuiltIns.ROUTE_W5500_RX470, "W5500 + RX 470 (16GB)", "LLAMA_CPP")
        val local = route(BuiltIns.ROUTE_LOCAL_GGUF, "Local GGUF", "LOCAL_GGUF")
        val onboard = route(BuiltIns.ROUTE_ONBOARD, "Gemini Nano", "ONBOARD")
        val all = listOf(w5500, local, onboard)

        val statuses = mapOf(
            w5500.id to RouteMonitor.Status.ONLINE,
            local.id to RouteMonitor.Status.ONLINE,
            onboard.id to RouteMonitor.Status.ONLINE,
        )
        val details = mapOf(
            w5500.id to HealthResult(true, 18L, contextTokens = 32768),
            local.id to HealthResult(true, 2L, contextTokens = 8192),
            onboard.id to HealthResult(true, 1L, contextTokens = 2048),
        )

        val wRes = TokenBudget.resolveDeviceWindow(
            preferredRoute = w5500,
            routes = all,
            statuses = statuses,
            details = details,
            autoFailover = true,
            draftPrompt = "hello",
            effortRequested = false,
            hasPinnedDocs = false,
            hasLocalGgufModel = true,
            localGgufWindowProvider = { 8192 },
            onboardDefaultWindow = 2048,
        )
        assertEquals(32768, wRes.windowTokens)
        assertTrue(wRes.windowKnown)
        assertFalse(wRes.isFailover)

        // When remote GPU goes offline and autoFailover is enabled, window drops to Local GGUF's 8K
        val failoverStatuses = statuses + (w5500.id to RouteMonitor.Status.OFFLINE)
        val fbRes = TokenBudget.resolveDeviceWindow(
            preferredRoute = w5500,
            routes = all,
            statuses = failoverStatuses,
            details = details,
            autoFailover = true,
            draftPrompt = "hello",
            effortRequested = false,
            hasPinnedDocs = false,
            hasLocalGgufModel = true,
            localGgufWindowProvider = { 8192 },
            onboardDefaultWindow = 2048,
        )
        assertEquals(8192, fbRes.windowTokens)
        assertEquals(local.id, fbRes.concreteRoute?.id)
        assertTrue(fbRes.isFailover)

        // Onboard NPU reports its actual 2K window on S25 Ultra instead of assuming 4096
        val npuRes = TokenBudget.resolveDeviceWindow(
            preferredRoute = onboard,
            routes = all,
            statuses = statuses,
            details = emptyMap(),
            autoFailover = true,
            draftPrompt = "hi",
            effortRequested = false,
            hasPinnedDocs = false,
            hasLocalGgufModel = true,
            localGgufWindowProvider = { 8192 },
            onboardDefaultWindow = 2048,
        )
        assertEquals(2048, npuRes.windowTokens)
        assertTrue(npuRes.windowKnown)
    }

    @Test
    fun computeMeterSnapshotAnchorsExactUsageAndAddsLiveDelta() {
        val w5500 = route(BuiltIns.ROUTE_W5500_RX470, "W5500 + RX 470 (16GB)", "LLAMA_CPP", contextWindow = 32768)
        val resolved = TokenBudget.ResolvedDeviceWindow(
            concreteRoute = w5500,
            windowTokens = 32768,
            windowKnown = true,
            sourceLabel = "Manual override",
            deviceLabel = w5500.displayName,
        )

        val snap = TokenBudget.computeMeterSnapshot(
            resolved = resolved,
            identityTokens = 900,
            memoriesTokens = 200,
            memoriesCount = 4,
            vaultDocsTokens = 320,
            pinnedDocsCount = 1,
            summaryTokens = 0,
            chatTurnTokenCosts = listOf(1L to 40, 2L to 120, 3L to 60),
            draftTokens = 35,
            configuredOutput = 1024,
            effort = false,
            lastExactAssistantId = 2L,
            lastExactRouteId = w5500.id,
            lastExactPromptTokens = 1800,
            lastExactCompletionTokens = 140,
        )

        // 1800 (exact prompt) + 140 (exact completion) + 60 (msg 3 delta) + 35 (draft) = 2035
        assertTrue(snap.isExactUsage)
        assertEquals(2035, snap.totalUsedTokens)
        assertEquals(32768, snap.windowTokens)
        assertEquals(6, snap.percentUsed)
        assertFalse(snap.pressureHigh)
    }
}
