package com.olympus.iptv.data

object PlayerEngine {
    const val VLC = "vlc"
    const val BUILTIN = "builtin"

    val OPTIONS = listOf(VLC, BUILTIN)

    fun normalize(raw: String?): String {
        val value = raw?.trim().orEmpty()
        return if (value in OPTIONS) value else VLC
    }

    fun isVlc(raw: String?): Boolean = normalize(raw) == VLC
}
