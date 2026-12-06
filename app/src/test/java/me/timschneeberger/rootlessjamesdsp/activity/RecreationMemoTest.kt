package me.timschneeberger.rootlessjamesdsp.activity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecreationMemoTest {
    @Before
    fun reset() {
        RecreationMemo.destroyed(false)
    }

    @Test
    fun aRotationRestoreSendsNothing() {
        RecreationMemo.destroyed(changingConfigurations = true)
        assertTrue(RecreationMemo.takeIsConfigChange(restored = true))
    }

    @Test
    fun aRestoreAfterTheSystemTookTheScreenAwaySendsTheSync() {
        RecreationMemo.destroyed(changingConfigurations = false)
        assertFalse(RecreationMemo.takeIsConfigChange(restored = true))
    }

    @Test
    fun aRestoreInANewProcessSendsTheSync() {
        assertFalse(RecreationMemo.takeIsConfigChange(restored = true))
    }

    @Test
    fun aPlainLaunchSendsTheSync() {
        RecreationMemo.destroyed(changingConfigurations = true)
        assertFalse(RecreationMemo.takeIsConfigChange(restored = false))
    }

    @Test
    fun theNoteIsUsedOnce() {
        RecreationMemo.destroyed(changingConfigurations = true)
        assertTrue(RecreationMemo.takeIsConfigChange(restored = true))
        assertFalse(RecreationMemo.takeIsConfigChange(restored = true))
    }
}
