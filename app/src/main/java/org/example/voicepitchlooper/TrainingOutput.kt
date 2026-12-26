package org.example.voicepitchlooper

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Listen only while the editor is open. A device-list change can precede routing. */
@Suppress("DEPRECATION")
internal class TrainingOutput(context: Context, private val changed: () -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val router = context.getSystemService(MediaRouter::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val refresh = Runnable { changed() }
    private var watching = false
    private fun schedule() {
        if (!watching) return
        main.removeCallbacks(refresh)
        main.postDelayed(refresh, 350)
        main.postDelayed(refresh, 1200)
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = schedule()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = schedule()
    }
    private val routes = object : MediaRouter.SimpleCallback() {
        override fun onRouteSelected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) = schedule()
        override fun onRouteChanged(router: MediaRouter, info: MediaRouter.RouteInfo) = schedule()
    }
    fun start() {
        watching = true
        audio?.registerAudioDeviceCallback(devices, main)
        router?.addCallback(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, routes)
    }
    fun stop() {
        watching = false
        main.removeCallbacks(refresh)
        audio?.unregisterAudioDeviceCallback(devices)
        router?.removeCallback(routes)
    }
    private fun key(d: AudioDeviceInfo): String {
        val address = d.address.orEmpty().trim()
        return when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "jack"
            else -> {
                val id = if (address.isBlank() || address == "02:00:00:00:00:00" ||
                    address == "00:00:00:00:00:00" || d.type in usb) d.productName.toString() else address
                "${d.type}:$id"
            }
        }
    }
    private val usb = setOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY)
    private val wireless = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID)
    fun current(): String {
        val manager = audio ?: return "speaker"
        if (Build.VERSION.SDK_INT >= 33) {
            val active = runCatching { manager.getAudioDevicesForAttributes(attrs) }.getOrNull()
            if (!active.isNullOrEmpty()) return active.map(::key).distinct().sorted().joinToString("|")
        }
        // Android 12 exposes connected devices and the selected media route.
        val route = router?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = outputs.filter { it.type in wireless }
        val external = outputs.firstOrNull { it.type in usb || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_HDMI }
        if (route?.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH || manager.isBluetoothA2dpOn) {
            val name = route?.name?.toString().orEmpty()
            return (bt.firstOrNull { it.productName.toString() == name } ?: bt.singleOrNull())
                ?.let(::key) ?: "bt:$name"
        }
        if (external != null) return key(external)
        if (route?.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER) return "speaker"
        return bt.singleOrNull()?.let(::key) ?: "speaker"
    }
}
