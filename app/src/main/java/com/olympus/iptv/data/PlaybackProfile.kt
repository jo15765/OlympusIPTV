package com.olympus.iptv.data

import android.os.Build

/**
 * Device playback profiles. Live TV starts on the built-in player unless the
 * Player card has a later choice. An Onn 4K Pro uses Streamlink for full-screen
 * live playback until the Player card is changed. More profiles can be added here later.
 */
object PlaybackProfile {
    const val SHIELD = "shield"
    const val ONN = "onn"
    const val ONN_STREAMLINK = "onn-streamlink"

    fun current(): String? = id(
        Build.MANUFACTURER.orEmpty(),
        Build.MODEL.orEmpty(),
        Build.DEVICE.orEmpty(),
        Build.PRODUCT.orEmpty()
    )

    fun id(manufacturer: String, model: String, device: String, product: String): String? {
        val maker = manufacturer.lowercase()
        val name = "$model $device $product".lowercase()
        if (maker.contains("nvidia") || name.contains("shield") || device.equals("mdarcy", ignoreCase = true)) {
            return SHIELD
        }
        val onn = maker.contains("onn") || name.contains("onn")
        val onnSpecs = device.equals("sna", ignoreCase = true) ||
            product.equals("jarvis", ignoreCase = true) ||
            name.contains("4k pro")
        if (onn && onnSpecs) return ONN
        return null
    }

    fun defaultEngine(profile: String?): String = when (profile) {
        ONN -> PlayerEngine.STREAMLINK
        else -> PlayerEngine.BUILTIN
    }
}
