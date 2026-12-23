package me.timschneeberger.rootlessjamesdsp.utils

import android.content.ContextWrapper
import android.media.AudioDeviceInfo
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.Companion.chooseOutput
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.DeviceGroup
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.Sink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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

    private val speaker = Sink(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "", "Tablet")
    private val earpiece = Sink(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, "", "Phone")
    private val telephony = Sink(AudioDeviceInfo.TYPE_TELEPHONY, "", "")
    private val buds = Sink(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "AA:BB", "Buds")
    private val car = Sink(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "CC:DD", "Car")
    private val budsLe = Sink(AudioDeviceInfo.TYPE_BLE_HEADSET, "EE:FF", "Buds LE")
    private val usb = Sink(AudioDeviceInfo.TYPE_USB_HEADSET, "card=1", "USB DAC")

    @Test
    fun `one output of the route's kind is the one`() {
        var asked = false
        val pick = chooseOutput(DeviceGroup.BLUETOOTH, listOf(speaker, earpiece, buds)) { asked = true; car }
        assertEquals(buds, pick)
        // No need to ask Android where media goes
        assertFalse(asked)
    }

    @Test
    fun `with two Bluetooth outputs the one playing media wins`() {
        val sinks = listOf(speaker, buds, car)
        // The media target comes without a name; the connected sink gives it one
        assertEquals(car, chooseOutput(DeviceGroup.BLUETOOTH, sinks) { car.copy(productName = "") })
        assertEquals(buds, chooseOutput(DeviceGroup.BLUETOOTH, sinks) { buds })
        // LE Audio and A2DP side by side
        assertEquals(budsLe, chooseOutput(DeviceGroup.BLUETOOTH, listOf(buds, budsLe)) { budsLe })
    }

    @Test
    fun `a media target of another kind is ignored while outputs change`() {
        // Bluetooth is coming up but media still goes to the speaker
        assertEquals(buds, chooseOutput(DeviceGroup.BLUETOOTH, listOf(speaker, buds, car)) { speaker })
        assertEquals(buds, chooseOutput(DeviceGroup.BLUETOOTH, listOf(speaker, buds, car)) { null })
    }

    @Test
    fun `no output of the route's kind falls back to the media target`() {
        assertEquals(usb, chooseOutput(DeviceGroup.HDMI, listOf(speaker, usb)) { usb })
        assertNull(chooseOutput(DeviceGroup.HDMI, listOf(speaker)) { null })
    }

    @Test
    fun `an unknown route asks for the media target before the earpiece`() {
        // Phones always list an earpiece and telephony; Android Auto plays elsewhere
        assertEquals(usb, chooseOutput(null, listOf(speaker, earpiece, telephony, usb)) { usb })
        // Before Android 13 there is no media target to ask
        assertEquals(earpiece, chooseOutput(null, listOf(speaker, earpiece, telephony)) { null })
        assertNull(chooseOutput(null, listOf(speaker, buds)) { null })
    }

    @Test
    fun `outputs are grouped by kind`() {
        assertEquals(DeviceGroup.SPEAKER, DeviceGroup.from(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals(DeviceGroup.ANALOG, DeviceGroup.from(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals(DeviceGroup.ANALOG, DeviceGroup.from(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(DeviceGroup.BLUETOOTH, DeviceGroup.from(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals(DeviceGroup.BLUETOOTH, DeviceGroup.from(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertEquals(DeviceGroup.BLUETOOTH, DeviceGroup.from(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertEquals(DeviceGroup.BLUETOOTH, DeviceGroup.from(AudioDeviceInfo.TYPE_HEARING_AID))
        assertEquals(DeviceGroup.BLUETOOTH, DeviceGroup.from(AudioDeviceInfo.TYPE_BLE_BROADCAST))
        assertEquals(DeviceGroup.USB, DeviceGroup.from(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals(DeviceGroup.USB, DeviceGroup.from(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertEquals(DeviceGroup.HDMI, DeviceGroup.from(AudioDeviceInfo.TYPE_HDMI))
        assertEquals(DeviceGroup.OTHER, DeviceGroup.from(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        assertEquals(DeviceGroup.OTHER, DeviceGroup.from(AudioDeviceInfo.TYPE_TELEPHONY))
        assertEquals(DeviceGroup.OTHER, DeviceGroup.from(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
    }
}
