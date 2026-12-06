package me.timschneeberger.rootlessjamesdsp.smoothvolume

import me.timschneeberger.rootlessjamesdsp.smoothvolume.SmoothVolumeController.Blocked
import me.timschneeberger.rootlessjamesdsp.utils.MediaVolume
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmoothVolumeNoticeTest {
    @Test
    fun anUnchangedRefreshIsSilent() {
        for (b in Blocked.values())
            assertFalse("still $b", SmoothVolumeController.refreshNeedsNotify(false, b, b))
    }

    @Test
    fun aNewReasonOrAForcedRefreshIsHeard() {
        assertTrue(SmoothVolumeController.refreshNeedsNotify(false, Blocked.OFF, Blocked.NOT_PROCESSING))
        assertTrue(SmoothVolumeController.refreshNeedsNotify(false, Blocked.MODE, Blocked.OFF))
        assertTrue(SmoothVolumeController.refreshNeedsNotify(true, Blocked.NONE, Blocked.NONE))
    }

    @Test
    fun theTrackerOnlyAsksThePlatformWhenTheHeardLevelCanHaveMoved() {
        // Not following smooth volume and not holding: a notice from the card or the tile.
        assertFalse(MediaVolume.needsReport(followingSmooth = false, heardDb = null))
        // Holding: the level is smooth volume's.
        assertTrue(MediaVolume.needsReport(followingSmooth = false, heardDb = -12.0))
        // It was following and has just let go: the platform volume counts again.
        assertTrue(MediaVolume.needsReport(followingSmooth = true, heardDb = null))
    }
}
