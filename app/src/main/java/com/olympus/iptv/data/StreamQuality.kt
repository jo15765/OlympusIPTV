package com.olympus.iptv.data

object StreamQuality {
    private val hd = Regex("""\bhd\b""")
    private val sixty = Regex("""\b60\s*fps\b""")

    fun badge(name: String): String? {
        val hay = name.lowercase()
        val picture = when {
            "4k" in hay || "uhd" in hay -> "4K"
            "fhd" in hay || "1080" in hay -> "FHD"
            hd.containsMatchIn(hay) -> "HD"
            else -> null
        }
        val rate = if (sixty.containsMatchIn(hay)) "60fps" else null
        return listOfNotNull(picture, rate).joinToString(" ").ifBlank { null }
    }
}
