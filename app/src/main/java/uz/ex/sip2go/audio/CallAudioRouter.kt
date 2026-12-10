package uz.ex.sip2go.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

enum class CallAudioRoute {
    EARPIECE,
    SPEAKER,
    WIRED_HEADSET,
    BLUETOOTH,
}

class CallAudioRouter(
    context: Context,
    private val onRouteChanged: (CallAudioRoute) -> Unit,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var routePreference = RoutePreference.AUTO

    /** The external device the user picked (headset or Bluetooth), if any. */
    private var preferredExternal: CallAudioRoute? = null
    private var deviceCallback: AudioDeviceCallback? = null

    fun start(initialRoute: CallAudioRoute? = null) {
        registerDeviceCallback()
        if (initialRoute != null) {
            applyRoute(initialRoute)
        } else {
            routePreference = RoutePreference.AUTO
            applyPreferredRoute()
            notifyRoute()
        }
    }

    fun stop() {
        releaseKeepRoute()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = false
            }
        }
        routePreference = RoutePreference.AUTO
        preferredExternal = null
    }

    /** Unregister callbacks without resetting the active communication route. */
    fun releaseKeepRoute() {
        unregisterDeviceCallback()
    }

    /** Toggle between earpiece and speaker; external devices go to speaker first. */
    fun cycleOutputRoute(): CallAudioRoute {
        val next = when (readActualRoute()) {
            CallAudioRoute.SPEAKER -> CallAudioRoute.EARPIECE
            CallAudioRoute.EARPIECE -> CallAudioRoute.SPEAKER
            CallAudioRoute.WIRED_HEADSET,
            CallAudioRoute.BLUETOOTH,
            -> CallAudioRoute.SPEAKER
        }
        applyRoute(next)
        return readActualRoute()
    }

    fun applySpeakerRoute() {
        applyRoute(CallAudioRoute.SPEAKER)
    }

    fun applyRoute(route: CallAudioRoute) {
        when (route) {
            CallAudioRoute.SPEAKER -> {
                routePreference = RoutePreference.PHONE_SPEAKER
                applyPhoneSpeaker()
            }
            CallAudioRoute.EARPIECE -> {
                routePreference = RoutePreference.PHONE_EARPIECE
                applyPhoneEarpiece()
            }
            CallAudioRoute.WIRED_HEADSET,
            CallAudioRoute.BLUETOOTH,
            -> {
                // Remember which external device the user picked: with both a
                // wired headset and Bluetooth connected, AUTO alone cannot tell.
                routePreference = RoutePreference.AUTO
                preferredExternal = route
                applyAutoRoute()
            }
        }
        notifyRoute()
    }

    /**
     * Outputs the user can pick right now, in display order. The phone's own
     * earpiece and speaker are always offered; headsets only while connected.
     */
    fun availableRoutes(): List<CallAudioRoute> {
        val routes = mutableListOf<CallAudioRoute>()
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.map { it.type }
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        }.toSet()
        if (AudioDeviceInfo.TYPE_BUILTIN_EARPIECE in types || types.isEmpty()) {
            routes += CallAudioRoute.EARPIECE
        }
        routes += CallAudioRoute.SPEAKER
        if (types.any { it in WIRED_TYPES }) routes += CallAudioRoute.WIRED_HEADSET
        if (types.any { it in BLUETOOTH_TYPES }) routes += CallAudioRoute.BLUETOOTH
        return routes
    }

    fun isSpeakerForced(): Boolean = routePreference == RoutePreference.PHONE_SPEAKER

    fun currentRoute(): CallAudioRoute = readActualRoute()

    fun hasExternalAudioDevice(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return findExternalDevice() != null
        }
        @Suppress("DEPRECATION")
        return audioManager.isBluetoothScoOn ||
            audioManager.isBluetoothA2dpOn ||
            audioManager.isWiredHeadsetOn
    }

    private fun applyPreferredRoute() {
        when (routePreference) {
            RoutePreference.PHONE_SPEAKER -> applyPhoneSpeaker()
            RoutePreference.PHONE_EARPIECE -> applyPhoneEarpiece()
            RoutePreference.AUTO -> applyAutoRoute()
        }
    }

    private fun applyAutoRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
            routeToPreferredDevice()
            return
        }
        applyLegacyAutoRoute()
    }

    @Suppress("DEPRECATION")
    private fun applyLegacyAutoRoute() {
        audioManager.isSpeakerphoneOn = false
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        val hasWired = outputs.any { it in WIRED_TYPES }
        val hasBluetooth = outputs.any { it in BLUETOOTH_TYPES }
        // Bluetooth SCO only when a Bluetooth device is there and the user did
        // not pick the wired headset; a wired headset needs no SCO at all.
        val useBluetooth = hasBluetooth &&
            !(hasWired && preferredExternal == CallAudioRoute.WIRED_HEADSET)
        if (useBluetooth) {
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
        } else {
            audioManager.stopBluetoothSco()
            audioManager.isBluetoothScoOn = false
        }
    }

    // Android 12+: setCommunicationDevice only. Mixing it with the deprecated
    // isSpeakerphoneOn / startBluetoothSco makes some devices flip the route
    // back; the legacy calls stay as a fallback for older versions or when
    // no matching device is offered.
    private fun applyPhoneSpeaker() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            val ok = speaker != null &&
                runCatching { audioManager.setCommunicationDevice(speaker) }.getOrDefault(false)
            if (ok) return
        }
        disableLegacyBluetoothSco()
        setSpeakerphoneLegacy(true)
    }

    private fun applyPhoneEarpiece() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            disableLegacyBluetoothSco()
            setSpeakerphoneLegacy(false)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val earpiece = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            if (earpiece != null) {
                runCatching { audioManager.setCommunicationDevice(earpiece) }
            } else {
                runCatching { audioManager.clearCommunicationDevice() }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun disableLegacyBluetoothSco() {
        audioManager.stopBluetoothSco()
        audioManager.isBluetoothScoOn = false
    }

    @Suppress("DEPRECATION")
    private fun setSpeakerphoneLegacy(enabled: Boolean) {
        audioManager.isSpeakerphoneOn = enabled
    }

    private fun routeToPreferredDevice() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return
        }
        findExternalDevice()?.let { device ->
            runCatching { audioManager.setCommunicationDevice(device) }
                .onFailure { Log.w(TAG, "setCommunicationDevice failed", it) }
            return
        }
        audioManager.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        }?.let { device ->
            runCatching { audioManager.setCommunicationDevice(device) }
        }
    }

    private fun findExternalDevice(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audioManager.availableCommunicationDevices
            val picked = when (preferredExternal) {
                CallAudioRoute.WIRED_HEADSET -> devices.firstOrNull { it.type in WIRED_TYPES }
                CallAudioRoute.BLUETOOTH -> devices.firstOrNull { it.type in BLUETOOTH_TYPES }
                else -> null
            }
            if (picked != null) return picked
            return devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        }
        @Suppress("DEPRECATION")
        return when {
            audioManager.isBluetoothScoOn || audioManager.isBluetoothA2dpOn -> null
            audioManager.isWiredHeadsetOn -> null
            else -> null
        }
    }

    private fun readActualRoute(): CallAudioRoute {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return when (audioManager.communicationDevice?.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> CallAudioRoute.SPEAKER
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                -> CallAudioRoute.WIRED_HEADSET
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                -> CallAudioRoute.BLUETOOTH
                else -> CallAudioRoute.EARPIECE
            }
        }
        @Suppress("DEPRECATION")
        return when {
            audioManager.isBluetoothScoOn || audioManager.isBluetoothA2dpOn -> CallAudioRoute.BLUETOOTH
            audioManager.isWiredHeadsetOn -> CallAudioRoute.WIRED_HEADSET
            audioManager.isSpeakerphoneOn -> CallAudioRoute.SPEAKER
            else -> CallAudioRoute.EARPIECE
        }
    }

    private fun registerDeviceCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return
        }
        if (deviceCallback != null) {
            return
        }
        deviceCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                onDevicesChanged()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                onDevicesChanged()
            }
        }.also { callback ->
            audioManager.registerAudioDeviceCallback(callback, mainHandler)
        }
    }

    private fun unregisterDeviceCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return
        }
        deviceCallback?.let { callback ->
            runCatching { audioManager.unregisterAudioDeviceCallback(callback) }
        }
        deviceCallback = null
    }

    private fun onDevicesChanged() {
        if (routePreference == RoutePreference.AUTO) {
            applyAutoRoute()
        } else {
            applyPreferredRoute()
        }
        notifyRoute()
    }

    private fun notifyRoute() {
        onRouteChanged(readActualRoute())
    }

    private enum class RoutePreference {
        AUTO,
        PHONE_SPEAKER,
        PHONE_EARPIECE,
    }

    companion object {
        private const val TAG = "CallAudioRouter"

        private val WIRED_TYPES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )

        private val BLUETOOTH_TYPES = buildSet {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }
    }
}
