package com.chirasu.mimiai.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetDeployCommandTest {

    @Test fun passwordIsExtractedAndNeverInRedactedText() {
        val p = FleetDeployCommand.parse("/deploy-keys Hunter2!")!!
        assertEquals("Hunter2!", p.password)
        assertFalse(p.redacted.contains("Hunter2"))
        assertTrue(p.redacted.startsWith("/deploy-keys"))
    }

    @Test fun naturalLanguageAndForceFlag() {
        val p = FleetDeployCommand.parse("deploy ssh keys force S3cret")!!
        assertEquals("S3cret", p.password)
        assertTrue(p.force)
        assertFalse(p.redacted.contains("S3cret"))
        // Flag after the password still works.
        assertEquals("S3cret", FleetDeployCommand.parse("deploy keys S3cret --force")!!.password)
    }

    @Test fun noPasswordMeansUseSavedOne() {
        assertEquals("", FleetDeployCommand.parse("/deploy-keys")!!.password)
        assertEquals("", FleetDeployCommand.parse("deploy keys to all")!!.password)
    }

    @Test fun ordinaryMessagesAreNotCommands() {
        assertNull(FleetDeployCommand.parse("how is Astrae doing?"))
        assertNull(FleetDeployCommand.parse("should I deploy the website?"))
    }

    @Test fun vaultIsOneShot() {
        FleetDeployCommand.stash(42L, "pw")
        assertEquals("pw", FleetDeployCommand.take(42L))
        assertNull(FleetDeployCommand.take(42L))
    }
}
