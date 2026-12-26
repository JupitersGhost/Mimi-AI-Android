package com.chirasu.mimiai.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInsTest {

    @Test
    fun testOnboardRouteConfigured() {
        val route = BuiltIns.routes.find { it.id == BuiltIns.ROUTE_ONBOARD }
        assertNotNull("ROUTE_ONBOARD should be present in BuiltIns.routes", route)
        assertTrue("ROUTE_ONBOARD should be enabled", route!!.isEnabled)
        assertEquals("ONBOARD", route.backendType)
        assertEquals("gemini-nano", route.model)
    }

    @Test
    fun testCharacterAoiConfigured() {
        val aoi = BuiltIns.characters.find { it.id == BuiltIns.CHARACTER_AOI }
        assertNotNull("CHARACTER_AOI should be present in BuiltIns.characters", aoi)
        assertEquals("Midori Aoi", aoi!!.name)
        assertEquals(BuiltIns.ROUTE_ONBOARD, aoi.preferredRouteId)
        assertEquals("res:aoi_avatar", aoi.avatarRef)
        assertTrue(aoi.corePrompt.contains("O1-010"))
        assertTrue(aoi.corePrompt.contains("Midori Aoi"))
        assertTrue(aoi.corePrompt.contains("EchoVeil"))
    }

    @Test
    fun testAoiModesConfigured() {
        val daylight = BuiltIns.modes.find { it.id == BuiltIns.MODE_AOI_DAYLIGHT }
        assertNotNull("MODE_AOI_DAYLIGHT should be present", daylight)
        assertEquals(BuiltIns.CHARACTER_AOI, daylight!!.characterId)
        assertEquals("Daylight", daylight.name)
        assertEquals("res:aoi_avatar", daylight.avatarRef)

        val veil = BuiltIns.modes.find { it.id == BuiltIns.MODE_AOI_VEIL }
        assertNotNull("MODE_AOI_VEIL should be present", veil)
        assertEquals(BuiltIns.CHARACTER_AOI, veil!!.characterId)
        assertEquals("null:shadow", veil.name)
        assertEquals("res:aoi_veil", veil.avatarRef)
    }

    @Test
    fun testDefaultPrompts() {
        assertNotNull(BuiltIns.defaultCorePrompt(BuiltIns.CHARACTER_AOI))
        assertNotNull(BuiltIns.defaultOverlay(BuiltIns.MODE_AOI_DAYLIGHT))
        assertNotNull(BuiltIns.defaultOverlay(BuiltIns.MODE_AOI_VEIL))
    }
}
