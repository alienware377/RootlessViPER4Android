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
        return chooseOutput(routeGroup(), sinks) { findMediaSink(sinks) }
            ?.let { Device(it.productName, it.address, it.group) }
            ?: Device("", "", DeviceGroup.OTHER)
    }

    private fun MediaRouter.RouteInfo.routeGroup(): DeviceGroup? = when {
        isDeviceSpeaker -> DeviceGroup.SPEAKER
        isBluetooth -> DeviceGroup.BLUETOOTH
        isUsb -> DeviceGroup.USB
        isHeadphone -> DeviceGroup.ANALOG
        isHdmi -> DeviceGroup.HDMI
        else -> null
    }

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

    private val MediaRouter.RouteInfo.isHdmi: Boolean
        @SuppressLint("DiscouragedApi")
        /*
            Breaking changes in Android 14:
            - 'HDMI' was replaced with 'External Device'
            - resource 'default_audio_route_name_hdmi' was renamed to 'default_audio_route_name_external_device'
            https://cs.android.com/android/_/android/platform/frameworks/base/+/376bae463a9e46437047efbd082c7ac56e1ced3f
         */
        get() = try {
            Resources.getSystem().getText(
                Resources.getSystem().getIdentifier(
                    sdkAbove(34 /* FIXME Build.VERSION_CODES.UPSIDE_DOWN_CAKE */) {
                        "default_audio_route_name_external_device"
                    }.below {
                        "default_audio_route_name_hdmi"
                    },
                    "string", "android"
                )
            ).let { hdmiName ->
                router.defaultRoute == this && hdmiName == name
            }
        }
        catch (ex: Resources.NotFoundException) {
            Timber.e("HDMI route name string not found")
            Timber.i(ex)
            // Fallback to unsafe check
            router.defaultRoute == this && name.contains("HDMI")
        }


    private val MediaRouter.RouteInfo.isUsb: Boolean
        @SuppressLint("DiscouragedApi")
        get() = sdkAbove(Build.VERSION_CODES.Q) {
            Resources.getSystem().getText(
                Resources.getSystem().getIdentifier(
                    "default_audio_route_name_usb", "string", "android"
                )
            )
        }.below {
            ""
        }.let { usbName ->
            router.defaultRoute == this && usbName == name
        }

    private val MediaRouter.RouteInfo.isHeadphone: Boolean
        @SuppressLint("DiscouragedApi")
        get() = Resources.getSystem().getText(
            Resources.getSystem().getIdentifier(
                "default_audio_route_name_headphones", "string", "android"
            )
        ).let { hpName ->
            router.defaultRoute == this && hpName == name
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

    interface RoutingChangedCallback {
        fun onRoutingDeviceChanged(device: Device?)
    }

    inner class Device(
        private val productName: String,
        private val address: String,
        val group: DeviceGroup,
    ) {
        init {
            // Log unexpected events
            if(!group.usesSingleProfile() && !hasProductName()) {
                Timber.e(IllegalStateException("Device has no valid product name: $this"))
            }
        }

        val id: String
            get() = if(group.usesSingleProfile())
                group.name.lowercase()
            else
                "${group.name.lowercase()}_${(if(group == DeviceGroup.BLUETOOTH) address else productName).lowercase().sanitize()}"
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
        private fun String.sanitize() = this.replace("[ \\;/:*?\"<>|&']".toRegex(),"_")
    }

    /** A connected output, as far as choosing between them needs */
    data class Sink(val type: Int, val address: String, val productName: String) {
        val group: DeviceGroup get() = DeviceGroup.from(type)
        fun isSame(other: Sink) = type == other.type && address == other.address
    }

    companion object {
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