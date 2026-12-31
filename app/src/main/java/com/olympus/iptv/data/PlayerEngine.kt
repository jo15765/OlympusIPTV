package com.olympus.iptv.data

object PlayerEngine {
    const val VLC = "vlc"
    const val BUILTIN = "builtin"
    const val STREAMLINK = "streamlink"
    const val FFMPEG = "ffmpeg"

    val OPTIONS = listOf(VLC, BUILTIN, STREAMLINK, FFMPEG)

    fun normalize(raw: String?): String {
        val value = raw?.trim().orEmpty()
        return if (value in OPTIONS) value else BUILTIN
    }

    fun isVlc(raw: String?): Boolean = normalize(raw) == VLC

    fun isStreamlink(raw: String?): Boolean = normalize(raw) == STREAMLINK

    fun isFfmpeg(raw: String?): Boolean = normalize(raw) == FFMPEG
}
