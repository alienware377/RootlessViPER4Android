package me.timschneeberger.rootlessjamesdsp.smoothvolume

import android.accessibilityservice.AccessibilityServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class VolumeKeyFilterTest {
    @Test
    fun keyFilterFlagChangesOnlyItsOwnBit() {
        val other = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        val on = VolumeKeyService.keyFilterFlags(other, true)
        assertEquals(other or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS, on)
        assertEquals(other, VolumeKeyService.keyFilterFlags(on, false))
        // Already in the wanted state: unchanged.
        assertEquals(on, VolumeKeyService.keyFilterFlags(on, true))
        assertEquals(0, VolumeKeyService.keyFilterFlags(0, false))
    }
}
