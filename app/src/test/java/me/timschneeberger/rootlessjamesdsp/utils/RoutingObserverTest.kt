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

    // App in English on a phone set to Hungarian: the route name is built from the
    // app's resources, the system text is Hungarian.
    private val englishAppHungarianPhone = mapOf(
        "default_audio_route_name" to listOf<CharSequence>("Phone", "Telefon"),
        "default_audio_route_name_headphones" to listOf<CharSequence>("Headphones", "Fejhallgató"),
        "default_audio_route_name_usb" to listOf<CharSequence>("USB", "USB"),
        "default_audio_route_name_hdmi" to listOf<CharSequence>("HDMI", "HDMI"),
        "default_audio_route_name_external_device" to listOf<CharSequence>("External device", "Külső eszköz"),
    )

    private fun group(
        name: String,
        isDefault: Boolean = true,
        isBluetooth: Boolean = false,
        sdk: Int = 34,
        names: Map<String, List<CharSequence>> = englishAppHungarianPhone,
    ) = RoutingObserver.routeGroup(name, isDefault, isBluetooth, sdk) { names[it].orEmpty() }

    @Test
    fun builtInRoutesMatchInTheAppLanguage() {
        assertEquals(DeviceGroup.SPEAKER, group("Phone"))
        assertEquals(DeviceGroup.ANALOG, group("Headphones"))
        assertEquals(DeviceGroup.USB, group("USB"))
        assertEquals(DeviceGroup.HDMI, group("External device"))
        assertEquals(DeviceGroup.HDMI, group("HDMI", sdk = 33))
    }

    @Test
    fun builtInRoutesStillMatchInTheSystemLanguage() {
        // A route named before the app language changed keeps the old text for a while
        assertEquals(DeviceGroup.SPEAKER, group("Telefon"))
        assertEquals(DeviceGroup.ANALOG, group("Fejhallgató"))
        assertEquals(DeviceGroup.HDMI, group("Külső eszköz"))
    }

    @Test
    fun onlyTheDefaultRouteIsNamedByText() {
        assertEquals(DeviceGroup.OTHER, group("Phone", isDefault = false))
        assertEquals(DeviceGroup.BLUETOOTH, group("Pixel Buds", isDefault = false, isBluetooth = true))
        assertEquals(DeviceGroup.OTHER, group("Car audio"))
    }

    @Test
    fun hdmiFallsBackToTheNameWhenTheStringIsMissing() {
        val noHdmi = englishAppHungarianPhone - "default_audio_route_name_external_device"
        assertEquals(DeviceGroup.HDMI, group("HDMI TV", names = noHdmi))
        assertEquals(DeviceGroup.OTHER, group("HDMI TV", isDefault = false, names = noHdmi))
        assertEquals(DeviceGroup.OTHER, group("Kitchen", names = noHdmi))
    }

    @Test
    fun missingStringsNeverMatch() {
        assertEquals(DeviceGroup.OTHER, group("Phone", names = emptyMap()))
        assertEquals(false, RoutingObserver.nameMatches(null, listOf("Phone")))
    }

    @Test
    fun styledTextComparesAsPlainText() {
        val styled = object : CharSequence by "Phone" {
            override fun toString() = "Phone"
        }
        assertEquals(true, RoutingObserver.nameMatches("Phone", listOf(styled)))
    }
}
