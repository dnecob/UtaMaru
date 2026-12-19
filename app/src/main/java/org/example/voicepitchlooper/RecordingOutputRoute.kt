package org.example.voicepitchlooper

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Media output classification. Editor recording clicks must never fall back to a speaker. */
internal object RecordingOutputRoute {
    fun attributes(): AudioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    fun wireless(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_HEARING_AID, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> true
        else -> false
    }
    fun external(type: Int): Boolean = wireless(type) || when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC,
        AudioDeviceInfo.TYPE_DOCK -> true
        else -> false
    }
    /** Before playback, prefer the platform's expected media route; on older
     * Android versions a connected wireless output is only a potential route. */
    fun hasWirelessMediaOutput(context: Context): Boolean = try {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val routed = if (Build.VERSION.SDK_INT >= 33) {
            try { manager.getAudioDevicesForAttributes(attributes()) }
            catch (_: Exception) { emptyList<AudioDeviceInfo>() }
        } else emptyList()
        if (routed.isNotEmpty()) routed.any { wireless(it.type) }
        else manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { wireless(it.type) }
    } catch (_: Exception) { false }

    fun select(context: Context): AudioDeviceInfo? = try {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val routed = if (Build.VERSION.SDK_INT >= 33) manager.getAudioDevicesForAttributes(attributes()) else emptyList()
        if (routed.isNotEmpty()) {
            // If Android intends to use the speaker, do not force an unrelated device.
            if (routed.all { external(it.type) }) routed.firstOrNull { wireless(it.type) } ?: routed.firstOrNull() else null
        } else {
            val connected = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { external(it.type) }
            connected.firstOrNull { !wireless(it.type) } ?: connected.firstOrNull()
        }
    } catch (_: Exception) { null }
}

/** Fail closed: an unavailable or changed route is muted, including speaker fallback. */
internal class RecordingRouteGate(private val track: AudioTrack, private val device: AudioDeviceInfo) {
    @Volatile private var closed = false
    private val listener = AudioRouting.OnRoutingChangedListener { refresh() }
    fun attach() {
        track.setVolume(0f)
        check(track.setPreferredDevice(device)) { "External output unavailable" }
        track.addOnRoutingChangedListener(listener, Handler(Looper.getMainLooper()))
    }
    @Synchronized fun refresh(): Boolean {
        if (closed) return false
        return try {
            val active = if (Build.VERSION.SDK_INT >= 36) track.routedDevices else listOfNotNull(track.routedDevice)
            val safe = active.isNotEmpty() && active.all { RecordingOutputRoute.external(it.type) &&
                (!RecordingOutputRoute.wireless(it.type) || RecordingOutputRoute.wireless(device.type)) } &&
                active.any { it.id == device.id }
            track.setVolume(if (safe) 0.7f else 0f)
            safe
        } catch (_: Exception) { false }
    }
    @Synchronized fun close() {
        closed = true
        try { track.setVolume(0f); track.removeOnRoutingChangedListener(listener) } catch (_: Exception) {}
    }
}
