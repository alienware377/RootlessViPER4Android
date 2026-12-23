package me.timschneeberger.rootlessjamesdsp.utils

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.getSystemService
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.DeviceGroup.Companion.usesSingleProfile
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import kotlin.properties.Delegates


class RoutingObserver(val context: Context) : MediaRouter.Callback(), KoinComponent,
    SharedPreferences.OnSharedPreferenceChangeListener {

    private val callbacks = mutableListOf<RoutingChangedCallback>()
    private val router by lazy { MediaRouter.getInstance(context) }
    private val prefs: Preferences.App by inject()

    var currentDevice by Delegates.observable<Device?>(null) { _, old, new ->
        if (old != new)
            callbacks.forEach { it.onRoutingDeviceChanged(new) }
    }

    /*
        The route says what kind of output was picked, and the device of that kind
        is looked up. Some outputs fit none of the kinds a route can name: Android
        Auto, for one, plays to a car the route list knows nothing about, and the
        card then showed "Unknown error". There the device Android sends media to
        is asked for directly, and failing that the output still gets a profile
        of its own, under "Unknown". See [chooseOutput] for the rules.
     */
    private fun MediaRouter.RouteInfo.findOutputDevice(): Device {
        val sinks = connectedSinks()
        val media by lazy { findMediaSink(sinks) }
        val group = routeGroup(::builtInRouteNames)
        val legacyId = legacyProfileId(group, Build.VERSION.SDK_INT, sinks) { media }
        return chooseOutput(group, sinks) { media }
            ?.let { Device(it.productName, it.address, it.group, legacyId) }
            ?: Device("", "", DeviceGroup.OTHER, legacyId)
    }

    private fun MediaRouter.RouteInfo.routeGroup(names: (String) -> List<CharSequence>): DeviceGroup? =
        routeGroup(name, router.defaultRoute == this, isBluetooth, Build.VERSION.SDK_INT, names)

    private fun connectedSinks(): List<Sink> =
        context.getSystemService<AudioManager>()!!
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter(AudioDeviceInfo::isSink)
            .map { Sink(it.type, it.address, it.productName.toString()) }

    /** The device Android plays media on, named after the matching sink */
    private fun findMediaSink(sinks: List<Sink>): Sink? = sdkAbove(Build.VERSION_CODES.TIRAMISU) {
        val audioManager = context.getSystemService<AudioManager>()!!
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        runCatching { audioManager.getAudioDevicesForAttributes(attributes) }
            .onFailure { Timber.w(it, "Media output device not available") }
            .getOrNull()?.firstOrNull()?.let { target ->
                val name = sinks.find { it.type == target.type && it.address == target.address }?.productName
                Sink(target.type, target.address, name ?: "")
            }
    }.valueOrNull()

    /*
        Android names its built-in routes ("Phone", "Headphones" and so on) with its
        own strings, but it reads them through this app's resources. Since Android 13
        the app can have a language of its own, and then the route name and the
        system's text for it no longer agree. Both are accepted.
     */
    @SuppressLint("DiscouragedApi")
    private fun builtInRouteNames(key: String): List<CharSequence> {
        val system = Resources.getSystem()
        val id = system.getIdentifier(key, "string", "android")
        if (id == 0)
            return emptyList()
        return listOfNotNull(
            runCatching { context.resources.getText(id) }.getOrNull(),
            runCatching { system.getText(id) }.getOrNull()
        )
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when(key) {
            context.getString(R.string.key_device_profiles_enable) -> {
                if(prefs.get<Boolean>(R.string.key_device_profiles_enable))
                    retrigger()
            }
        }
    }

    override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) {
        currentDevice = route.findOutputDevice()
    }

    override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
        currentDevice = router.selectedRoute.findOutputDevice()
    }

    override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
        router.unselect(MediaRouter.UNSELECT_REASON_DISCONNECTED)
    }

    fun retrigger() {
        callbacks.forEach { callback -> currentDevice?.let(callback::onRoutingDeviceChanged) }
    }

    fun registerOnRoutingChangeListener(callback: RoutingChangedCallback) {
        if (callbacks.isEmpty()) {
            prefs.registerOnSharedPreferenceChangeListener(this)
            router.addCallback(
                MediaRouteSelector.Builder()
                    .addControlCategory(MediaControlIntent.CATEGORY_LIVE_AUDIO)
                    .build(),
                this,
                0
            )
        }
        callbacks.add(callback)
        currentDevice?.let(callback::onRoutingDeviceChanged)
    }

    fun unregisterOnRoutingChangeListener(callback: RoutingChangedCallback) {
        callbacks.remove(callback)

        if (callbacks.isEmpty()) {
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            router.removeCallback(this)
        }
    }

    companion object {
        private const val NAME_SPEAKER = "default_audio_route_name"
        private const val NAME_HEADPHONES = "default_audio_route_name_headphones"
        private const val NAME_USB = "default_audio_route_name_usb"
        /*
            Breaking changes in Android 14:
            - 'HDMI' was replaced with 'External Device'
            - resource 'default_audio_route_name_hdmi' was renamed to 'default_audio_route_name_external_device'
            https://cs.android.com/android/_/android/platform/frameworks/base/+/376bae463a9e46437047efbd082c7ac56e1ced3f
         */
        private const val NAME_HDMI = "default_audio_route_name_hdmi"
        private const val NAME_EXTERNAL_DEVICE = "default_audio_route_name_external_device"

        /**
         * The kind of output a route stands for. The built-in routes are only told
         * apart by their names, so [builtInNames] hands out every text a framework
         * route string can have here (the app's language and the system's).
         * Null when the route names none of the kinds.
         */
        internal fun routeGroup(
            name: CharSequence?,
            isDefault: Boolean,
            isBluetooth: Boolean,
            sdk: Int,
            builtInNames: (String) -> List<CharSequence>,
        ): DeviceGroup? {
            fun named(key: String) = isDefault && nameMatches(name, builtInNames(key))

            return when {
                named(NAME_SPEAKER) -> DeviceGroup.SPEAKER
                isBluetooth -> DeviceGroup.BLUETOOTH
                named(NAME_USB) -> DeviceGroup.USB
                named(NAME_HEADPHONES) -> DeviceGroup.ANALOG
                isHdmi(name, isDefault, sdk, builtInNames) -> DeviceGroup.HDMI
                else -> null
            }
        }

        private fun isHdmi(
            name: CharSequence?,
            isDefault: Boolean,
            sdk: Int,
            builtInNames: (String) -> List<CharSequence>,
        ): Boolean {
            val names = builtInNames(if (sdk >= 34) NAME_EXTERNAL_DEVICE else NAME_HDMI)
            if (names.isEmpty()) {
                Timber.e("HDMI route name string not found")
                // Fallback to unsafe check
                return isDefault && name?.contains("HDMI") == true
            }
            return isDefault && nameMatches(name, names)
        }

        // Plain text compare: a styled CharSequence never equals a String
        internal fun nameMatches(name: CharSequence?, candidates: List<CharSequence>) =
            name != null && candidates.any { it.toString() == name.toString() }

        /**
         * Which connected output a route means.
         *
         * [routeGroup] is the kind of output the route names, or null when it
         * names none. [mediaTarget] is where Android sends media (Android 13
         * and up, otherwise null); it is only asked when needed.
         *
         * - One sink of the route's kind: that one.
         * - Several (dual audio, LE Audio next to A2DP, a car and buds): the
         *   media target, as long as it is of the same kind. While an output
         *   connects or disconnects the media target can still be the old one,
         *   and following it then would switch profile twice for nothing.
         * - None: the media target, whatever it is.
         * - A route of no known kind: the media target first. Phones always
         *   list an earpiece or a telephony output, which used to match here
         *   and hid the real output behind the "Unknown" profile.
         */
        fun chooseOutput(routeGroup: DeviceGroup?, sinks: List<Sink>, mediaTarget: () -> Sink?): Sink? {
            if (routeGroup == null)
                return mediaTarget() ?: sinks.firstOrNull { it.group == DeviceGroup.OTHER }

            val matches = sinks.filter { it.group == routeGroup }
            if (matches.size == 1)
                return matches[0]

            val media = mediaTarget()
            if (matches.isEmpty())
                return media

            return media
                ?.takeIf { it.group == routeGroup }
                ?.let { m -> matches.find(m::isSame) ?: m }
                ?: matches[0]
        }

        /** The profile id an output of this kind is saved under */
        fun profileId(group: DeviceGroup, address: String, productName: String): String =
            if (group.usesSingleProfile())
                group.name.lowercase()
            else
                "${group.name.lowercase()}_${(if (group == DeviceGroup.BLUETOOTH) address else productName).lowercase().sanitize()}"

        private fun String.sanitize() = this.replace("[ \\;/:*?\"<>|&']".toRegex(), "_")

        /** How older versions grouped an output: hearing aids and LE broadcast were "Unknown" */
        internal fun legacyGroup(type: Int): DeviceGroup = when (type) {
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> DeviceGroup.OTHER
            else -> DeviceGroup.from(type)
        }

        /**
         * The profile id older versions gave the same output, so settings saved
         * there can follow it (see [ProfileCarryOver]). They took the first
         * connected sink of the route's kind, a route of no known kind matched
         * the first "Unknown" sink (the earpiece, on phones), and only then the
         * media target.
         *
         * [routeGroup] is the kind the route is now. Older versions only knew
         * the system's text for the built-in routes, but they had no language
         * of their own either, so route names always came in that text and the
         * kind came out the same. Two rules differed with the Android version
         * ([sdk]): a USB route was only told apart from Android 10 on, and
         * below that it was a route of no known kind; the media target was
         * only asked from Android 13 on.
         */
        fun legacyProfileId(routeGroup: DeviceGroup?, sdk: Int, sinks: List<Sink>, mediaTarget: () -> Sink?): String {
            val wanted = routeGroup
                ?.takeUnless { it == DeviceGroup.USB && sdk < Build.VERSION_CODES.Q }
                ?: DeviceGroup.OTHER
            sinks.find { legacyGroup(it.type) == wanted }
                ?.let { return profileId(wanted, it.address, it.productName) }
            if (sdk >= Build.VERSION_CODES.TIRAMISU)
                mediaTarget()?.let { return profileId(legacyGroup(it.type), it.address, it.productName) }
            return profileId(DeviceGroup.OTHER, "", "")
        }
    }

    interface RoutingChangedCallback {
        fun onRoutingDeviceChanged(device: Device?)
    }

    inner class Device(
        private val productName: String,
        private val address: String,
        val group: DeviceGroup,
        /** The id older versions saved this output under, when known */
        val legacyId: String? = null,
    ) {
        init {
            // Log unexpected events
            if(!group.usesSingleProfile() && !hasProductName()) {
                Timber.e(IllegalStateException("Device has no valid product name: $this"))
            }
        }

        val id: String
            get() = profileId(group, address, productName)
        val name: String
            // If single profile, only use generic name
            get() = if(group.usesSingleProfile())
                context.getString(group.nameRes)
            // If Bluetooth device without address, resort to single profile
            else if((group == DeviceGroup.BLUETOOTH && address.isBlank()))
                "${context.getString(group.nameRes)} (${context.getString(R.string.group_unknown)})"
            else {
                "${if(hasProductName()) productName else address} (${context.getString(group.nameRes)})".let {
                    // Cleanup USB driver name prefix
                    if(group == DeviceGroup.USB)
                        it.replace("USB-Audio - ", "")
                    else
                        it
                }
            }


        // Same output, same device: the route callbacks build a new instance for every event,
        // and currentDevice only tells listeners when the output really changed.
        override fun equals(other: Any?): Boolean =
            this === other || (other is Device && group == other.group &&
                address == other.address && productName == other.productName)

        override fun hashCode(): Int = 31 * (31 * group.hashCode() + address.hashCode()) + productName.hashCode()

        override fun toString() = "Device(id=$id, group=$group, name='$name', productName='$productName', address='$address')"
        private fun hasProductName(): Boolean {
            // Special case: you can connect two phones of the same model name via bluetooth
            return (productName != Build.MODEL || group == DeviceGroup.BLUETOOTH) && productName.isNotEmpty()
        }
    }

    /** A connected output, as far as choosing between them needs */
    data class Sink(val type: Int, val address: String, val productName: String) {
        val group: DeviceGroup get() = DeviceGroup.from(type)
        fun isSame(other: Sink) = type == other.type && address == other.address
    }


    enum class DeviceGroup(@StringRes val nameRes: Int) {
        /* WARNING: Names of existing enum members are used as stable ids and must not be changed */
        ANALOG(R.string.group_wired_headphones),
        BLUETOOTH(R.string.group_bluetooth),
        HDMI(R.string.group_hdmi),
        SPEAKER(R.string.group_speaker),
        USB(R.string.group_usb),
        OTHER(R.string.group_unknown);

        companion object {
            fun DeviceGroup.usesSingleProfile() = this == ANALOG || this == SPEAKER || this == OTHER

            fun from(type: Int) = when (type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> SPEAKER
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> ANALOG
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                // Bluetooth too, though Android lists them apart: before, they
                // all shared the "Unknown" profile
                AudioDeviceInfo.TYPE_HEARING_AID,
                AudioDeviceInfo.TYPE_BLE_BROADCAST -> BLUETOOTH
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_USB_HEADSET -> USB
                AudioDeviceInfo.TYPE_HDMI_ARC,
                AudioDeviceInfo.TYPE_HDMI_EARC,
                AudioDeviceInfo.TYPE_HDMI -> HDMI
                else -> OTHER
            }
        }
    }
}