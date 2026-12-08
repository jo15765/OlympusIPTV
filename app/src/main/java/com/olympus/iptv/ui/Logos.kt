package com.olympus.iptv.ui

import android.content.Context
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import coil3.size.Precision

fun ImageRequest.Builder.channelLogo(sizePx: Int): ImageRequest.Builder =
    size(sizePx)
        .precision(Precision.INEXACT)
        .crossfade(false)
        .allowHardware(true)

fun prefetchLogos(context: Context, urls: List<String>, sizePx: Int) {
    if (urls.isEmpty() || sizePx <= 0) return
    val loader = SingletonImageLoader.get(context)
    val memory = loader.memoryCache
    val seen = HashSet<String>(urls.size)
    for (url in urls) {
        if (url.isBlank() || !seen.add(url)) continue
        val request = ImageRequest.Builder(context)
            .data(url)
            .channelLogo(sizePx)
            .build()
        val memoryKey = request.memoryCacheKey
        if (memoryKey != null && memory?.get(MemoryCache.Key(memoryKey)) != null) continue

        loader.enqueue(request)
    }
}
