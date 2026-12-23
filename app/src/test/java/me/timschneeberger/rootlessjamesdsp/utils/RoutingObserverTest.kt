package me.timschneeberger.rootlessjamesdsp.utils

import android.content.ContextWrapper
import android.media.AudioDeviceInfo
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.Companion.chooseOutput
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.Companion.legacyProfileId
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
        assertNull(group("Phone", isDefault = false))
        assertEquals(DeviceGroup.BLUETOOTH, group("Pixel Buds", isDefault = false, isBluetooth = true))
        assertNull(group("Car audio"))
    }

    @Test
    fun hdmiFallsBackToTheNameWhenTheStringIsMissing() {
        val noHdmi = englishAppHungarianPhone - "default_audio_route_name_external_device"
        assertEquals(DeviceGroup.HDMI, group("HDMI TV", names = noHdmi))
        assertNull(group("HDMI TV", isDefault = false, names = noHdmi))
        assertNull(group("Kitchen", names = noHdmi))
    }

    @Test
    fun missingStringsNeverMatch() {
        assertNull(group("Phone", names = emptyMap()))
        assertEquals(false, RoutingObserver.nameMatches(null, listOf("Phone")))
    }

    @Test
    fun styledTextComparesAsPlainText() {
        val styled = object : CharSequence by "Phone" {
            override fun toString() = "Phone"
        }
        assertEquals(true, RoutingObserver.nameMatches("Phone", listOf(styled)))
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
    fun `route names and output choice work together`() {
        // A route Android has no name for goes to the media target, not the earpiece
        assertEquals(usb, chooseOutput(group("Car audio"), listOf(speaker, earpiece, usb)) { usb })
        // The speaker route in the system language still finds the speaker
        assertEquals(speaker, chooseOutput(group("Telefon"), listOf(speaker, earpiece, buds)) { buds })
        // A hearing aid counts as Bluetooth
        val hearingAid = Sink(AudioDeviceInfo.TYPE_HEARING_AID, "11:22", "Hearing aid")
        assertEquals(hearingAid, chooseOutput(group("Hearing aid", isDefault = false, isBluetooth = true),
            listOf(speaker, earpiece, hearingAid)) { null })
    }

    private fun newId(routeGroup: DeviceGroup?, sinks: List<Sink>, media: Sink?) =
        chooseOutput(routeGroup, sinks) { media }?.let { device(it.productName, it.address, it.group).id }
            ?: device("", "", DeviceGroup.OTHER).id

    @Test
    fun `ids are worked out the same way they always were`() {
        assertEquals("speaker", RoutingObserver.profileId(DeviceGroup.SPEAKER, "", "Tablet"))
        assertEquals("other", RoutingObserver.profileId(DeviceGroup.OTHER, "", "Phone"))
        assertEquals("bluetooth_aa_bb", RoutingObserver.profileId(DeviceGroup.BLUETOOTH, "AA:BB", "Buds"))
        assertEquals("usb_usb_dac_2", RoutingObserver.profileId(DeviceGroup.USB, "card=1", "USB DAC/2"))
        assertEquals(device("Buds", "AA:BB", DeviceGroup.BLUETOOTH).id,
            RoutingObserver.profileId(DeviceGroup.BLUETOOTH, "AA:BB", "Buds"))
    }

    @Test
    fun `Android Auto used to be filed under Unknown`() {
        val sinks = listOf(speaker, earpiece, telephony, car)
        // A route of no known kind found the earpiece first
        assertEquals("other", legacyProfileId(null, 34, sinks) { car })
        assertEquals("bluetooth_cc_dd", newId(null, sinks, car))
        // Without an earpiece the media target was asked, as now
        assertEquals("bluetooth_cc_dd", legacyProfileId(null, 34, listOf(speaker, car)) { car })
        assertEquals("usb_usb_dac", legacyProfileId(null, 34, listOf(speaker, usb)) { usb })
        // Nothing at all: Unknown, then and now
        assertEquals("other", legacyProfileId(null, 34, listOf(speaker)) { null })
    }

    @Test
    fun `hearing aids used to be filed under Unknown`() {
        val hearingAid = Sink(AudioDeviceInfo.TYPE_HEARING_AID, "11:22", "Hearing aid")
        val broadcast = Sink(AudioDeviceInfo.TYPE_BLE_BROADCAST, "33:44", "Broadcast")
        val sinks = listOf(speaker, earpiece, hearingAid)
        // A Bluetooth route found no Bluetooth sink and fell to the media target, an "Unknown" one
        assertEquals("other", legacyProfileId(DeviceGroup.BLUETOOTH, 34, sinks) { hearingAid })
        assertEquals("other", legacyProfileId(DeviceGroup.BLUETOOTH, 34, sinks) { null })
        assertEquals("bluetooth_11_22", newId(DeviceGroup.BLUETOOTH, sinks, hearingAid))
        assertEquals("other", legacyProfileId(DeviceGroup.BLUETOOTH, 34, listOf(speaker, broadcast)) { broadcast })
        // With A2DP buds connected too, the buds were taken
        assertEquals("bluetooth_aa_bb", legacyProfileId(DeviceGroup.BLUETOOTH, 34, listOf(hearingAid, buds)) { hearingAid })
    }

    @Test
    fun `outputs that kept their id are found under it`() {
        assertEquals("speaker", legacyProfileId(DeviceGroup.SPEAKER, 34, listOf(speaker, earpiece, buds)) { buds })
        assertEquals("bluetooth_aa_bb", legacyProfileId(DeviceGroup.BLUETOOTH, 34, listOf(speaker, buds)) { buds })
        assertEquals("usb_usb_dac", legacyProfileId(DeviceGroup.USB, 34, listOf(speaker, usb)) { usb })
        // Two of a kind: older versions took the first one listed
        assertEquals("bluetooth_aa_bb", legacyProfileId(DeviceGroup.BLUETOOTH, 34, listOf(buds, car)) { car })
    }

    @Test
    fun `an app language of its own does not make a built-in output look new`() {
        // Older versions had no language of their own, so their route names
        // always matched; one picked now must not send wired headphones or a
        // DAC to "Unknown" and have them start from its settings
        val wired = Sink(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, "", "")
        val sinks = listOf(speaker, earpiece, wired)
        assertEquals("analog", legacyProfileId(group("Headphones"), 34, sinks) { wired })
        assertEquals("analog", newId(group("Headphones"), sinks, wired))
        assertEquals("usb_usb_dac", legacyProfileId(group("USB"), 34, listOf(speaker, earpiece, usb)) { usb })
    }

    @Test
    fun `a USB DAC below Android 10 used to be filed under Unknown`() {
        val sinks = listOf(speaker, earpiece, usb)
        // A USB route was a route of no known kind there, which found the earpiece
        assertEquals("other", legacyProfileId(DeviceGroup.USB, 28, sinks) { null })
        assertEquals("other", legacyProfileId(DeviceGroup.USB, 26, listOf(speaker, usb)) { null })
        assertEquals("usb_usb_dac", newId(DeviceGroup.USB, sinks, null))
        // From Android 10 on it was a USB route, as now
        assertEquals("usb_usb_dac", legacyProfileId(DeviceGroup.USB, 29, sinks) { null })
        // The other kinds were told apart the same way on every version
        assertEquals("analog", legacyProfileId(DeviceGroup.ANALOG, 28,
            listOf(speaker, earpiece, Sink(AudioDeviceInfo.TYPE_WIRED_HEADSET, "", ""))) { null })
    }

    @Test
    fun `the media target was only asked from Android 13 on`() {
        var asked = 0
        assertEquals("other", legacyProfileId(null, 32, listOf(speaker, car)) { asked++; car })
        assertEquals(0, asked)
        assertEquals("bluetooth_cc_dd", legacyProfileId(null, 33, listOf(speaker, car)) { car })
    }

    @Test
    fun `the media target is only asked when needed`() {
        var asked = 0
        assertEquals("speaker", legacyProfileId(DeviceGroup.SPEAKER, 34, listOf(speaker)) { asked++; null })
        assertEquals(0, asked)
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
