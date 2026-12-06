package me.timschneeberger.rootlessjamesdsp.utils

import android.content.ContextWrapper
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.DeviceGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class RoutingObserverTest {
    private val observer = RoutingObserver(ContextWrapper(null))

    private fun device(name: String, address: String, group: DeviceGroup) =
        observer.Device(name, address, group)

    /** Puts a listener on the observer without the media router and the prefs it normally needs. */
    private fun listen(into: MutableList<RoutingObserver.Device?>) {
        val field = RoutingObserver::class.java.getDeclaredField("callbacks")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(observer) as MutableList<RoutingObserver.RoutingChangedCallback>
        list.add(object : RoutingObserver.RoutingChangedCallback {
            override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
                into.add(device)
            }
        })
    }

    @Test
    fun sameOutputIsEqual() {
        val a = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        val b = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun differentOutputsAreNot() {
        val a = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        assertNotEquals(a, device("Pixel Buds", "CC:DD", DeviceGroup.BLUETOOTH))
        assertNotEquals(a, device("Other Buds", "AA:BB", DeviceGroup.BLUETOOTH))
        assertNotEquals(a, device("Pixel Buds", "AA:BB", DeviceGroup.USB))
        assertNotEquals(a, null)
    }

    @Test
    fun listenersHearOnlyRealChanges() {
        val heard = ArrayList<RoutingObserver.Device?>()
        listen(heard)

        observer.currentDevice = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        // The route callbacks build a fresh instance for every event.
        observer.currentDevice = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        observer.currentDevice = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        assertEquals(1, heard.size)

        observer.currentDevice = device("", "", DeviceGroup.SPEAKER)
        assertEquals(2, heard.size)

        observer.currentDevice = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        assertEquals(3, heard.size)
    }
}
