package me.phie.tawc.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import me.phie.tawc.R

/**
 * Android audio devices the bridge can route to, and the keys
 * [me.phie.tawc.Settings] stores for the user's pick.
 * [AudioDeviceInfo.getId] changes on every reconnect, so a pick is saved
 * as type + product name + address and matched against what is
 * connected now; an empty key means Android's default route.
 */
internal object AudioDevices {
    data class Device(val key: String, val label: String, val info: AudioDeviceInfo)

    fun outputs(context: Context): List<Device> =
        list(context, AudioManager.GET_DEVICES_OUTPUTS, OUTPUT_TYPES)

    fun inputs(context: Context): List<Device> =
        list(context, AudioManager.GET_DEVICES_INPUTS, INPUT_TYPES)

    /**
     * The connected device saved as [key], or null for Android's default.
     * Falls back to type + product name, since USB addresses
     * (`card=N;device=M`) change between plug-ins.
     */
    fun resolve(devices: List<Device>, key: String): AudioDeviceInfo? {
        if (key.isEmpty()) return null
        devices.firstOrNull { it.key == key }?.let { return it.info }
        val loose = key.substringBeforeLast('|') + "|"
        return devices.firstOrNull { it.key.startsWith(loose) }?.info
    }

    fun keyOf(d: AudioDeviceInfo): String = "${d.type}|${d.productName}|${d.address}"

    private fun list(context: Context, flag: Int, types: Set<Int>): List<Device> {
        val am = context.getSystemService(AudioManager::class.java) ?: return emptyList()
        val devices = am.getDevices(flag).filter { it.type in types }
        val builtins = devices.count { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        return devices
            .map { Device(keyOf(it), labelOf(context, it, builtins > 1), it) }
            .distinctBy { it.key }
    }

    private fun labelOf(context: Context, d: AudioDeviceInfo, manyBuiltinMics: Boolean): String {
        val product = d.productName?.toString()?.trim().orEmpty()
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> return context.getString(R.string.audio_device_phone_speaker)
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> {
                val name = context.getString(R.string.audio_device_phone_mic)
                return if (manyBuiltinMics && d.address.isNotEmpty()) "$name (${d.address})" else name
            }
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> return context.getString(R.string.audio_device_wired_headset)
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> return context.getString(R.string.audio_device_wired_headphones)
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> context.getString(R.string.audio_device_usb)
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> context.getString(R.string.audio_device_bluetooth)
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HDMI_ARC -> context.getString(R.string.audio_device_hdmi)
            AudioDeviceInfo.TYPE_HEARING_AID -> context.getString(R.string.audio_device_hearing_aid)
            AudioDeviceInfo.TYPE_DOCK -> context.getString(R.string.audio_device_dock)
            else -> context.getString(R.string.audio_device_line)
        }
        return if (product.isEmpty()) kind else "$kind: $product"
    }

    /** Outputs that play media without call mode. Earpiece and SCO only
     *  work in a call, telephony/bus/submix aren't user devices. */
    private val OUTPUT_TYPES = setOf(
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_DOCK,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_AUX_LINE,
    )

    /** Inputs a plain (non-call) recording can use. Bluetooth headset
     *  mics are left out: they only work in call mode, which also drops
     *  the headphones to low-quality call audio. */
    private val INPUT_TYPES = setOf(
        AudioDeviceInfo.TYPE_BUILTIN_MIC,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_DOCK,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
    )
}
