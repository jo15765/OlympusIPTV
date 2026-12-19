package com.olympus.iptv.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager

object DeviceForm {

    /**
     * The three Android flows. Set-top boxes and Android TV share the `tv` APK.
     * Mobile is the `mobile` APK for a phone, tablet, or foldable.
     */
    enum class AndroidPath { SET_TOP, ANDROID_TV, MOBILE }

    const val LOW_HEAP_BYTES = 256L * 1024L * 1024L
    /** Heaps at or above this keep the current television playback and guide path. */
    const val FULL_HEAP_BYTES = 448L * 1024L * 1024L

    @Volatile private var cachedTelevision: Boolean? = null
    @Volatile private var cachedTouchPrimary: Boolean? = null
    @Volatile private var cachedLowRam: Boolean? = null
    @Volatile private var cachedLightDevice: Boolean? = null
    @Volatile private var cachedGoogleTvStreamer: Boolean? = null
    @Volatile private var cachedPowerSave = false
    @Volatile private var powerSaveCheckedAt = 0L

    fun isTelevision(context: Context): Boolean {
        if (com.olympus.iptv.BuildConfig.IS_TV_BUILD) return true
        if (com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD) return false
        cachedTelevision?.let { return it }
        val app = context.applicationContext
        val pm = app.packageManager
        val fireTv = pm.hasSystemFeature("amazon.hardware.fire_tv") ||
            (Build.MANUFACTURER.equals("Amazon", ignoreCase = true) &&
                Build.MODEL.startsWith("AFT", ignoreCase = true))
        @Suppress("DEPRECATION")
        val tv = fireTv ||
            pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION) ||
            !pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) ||
            (app.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)
                ?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        cachedTelevision = tv
        return tv
    }

    fun isTouchPrimary(context: Context): Boolean {
        if (com.olympus.iptv.BuildConfig.IS_TV_BUILD) return false
        if (com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD) return true
        cachedTouchPrimary?.let { return it }
        val touch = !isTelevision(context) &&
            context.applicationContext.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        cachedTouchPrimary = touch
        return touch
    }

    fun windowWidthDp(context: Context): Int {
        val res = context.resources
        val dm = res.displayMetrics
        val density = dm.density
        val cfgWidth = res.configuration.screenWidthDp
        return if (context is Activity && Build.VERSION.SDK_INT >= 30 && density > 0f) {
            val px = context.windowManager.currentWindowMetrics.bounds.width()
            if (px > 0) (px / density).toInt()
            else if (dm.widthPixels > 0) (dm.widthPixels / density).toInt()
            else cfgWidth
        } else if (dm.widthPixels > 0 && density > 0f) {
            (dm.widthPixels / density).toInt()
        } else {
            cfgWidth
        }
    }

    fun isTablet(context: Context): Boolean {
        if (isTelevision(context)) return false
        return com.olympus.iptv.data.TabletProfile.isTablet(
            com.olympus.iptv.data.TabletProfile.smallestWidthDp(context)
        )
    }

    fun isCompact(context: Context): Boolean {
        if (isTelevision(context)) return false
        if (isTablet(context)) return isPortrait(context)
        return windowWidthDp(context) < 900
    }

    fun isPortrait(context: Context): Boolean =
        context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    fun powerSave(context: Context): Boolean {
        if (isTelevision(context)) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - powerSaveCheckedAt < 5_000L) return cachedPowerSave
        val power = context.applicationContext.getSystemService(PowerManager::class.java) ?: return false
        val on = power.isPowerSaveMode
        cachedPowerSave = on
        powerSaveCheckedAt = now
        return on
    }

    fun contentColumns(context: Context): Int {
        val width = windowWidthDp(context)
        if (isTelevision(context)) return posterColumns(width - 230)
        return contentColumnsFor(width)
    }

    /** Portrait posters. A TV row is fixed at five so the title under each cover can be read. */
    fun posterColumns(availableDp: Int): Int {
        val width = availableDp.coerceAtLeast(240)
        return when {
            width >= 640 -> 8
            width >= 480 -> 6
            width >= 360 -> 4
            else -> 2
        }
    }

    fun contentColumnsFor(widthDp: Int): Int = when {
        widthDp >= 1000 -> 6
        widthDp >= 720 -> 4
        widthDp >= 520 -> 3
        else -> 2
    }

    fun categoryColumns(context: Context): Int {
        if (isTelevision(context)) return categoryColumnsFor(1000)
        return categoryColumnsFor(windowWidthDp(context))
    }

    fun categoryColumnsFor(widthDp: Int): Int = when {
        widthDp >= 1000 -> 4
        widthDp >= 700 -> 4
        widthDp >= 480 -> 3
        else -> 2
    }

    fun isLowRam(context: Context): Boolean {
        cachedLowRam?.let { return it }
        val manager = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        @Suppress("DEPRECATION")
        val low = manager?.isLowRamDevice == true
        val smallTotalRam = if (manager != null) {
            val info = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            info.totalMem in 1L..2_200_000_000L
        } else {
            false
        }
        val mobileBudget = com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD &&
            com.olympus.iptv.data.MobileProfile.light(com.olympus.iptv.data.MobileProfile.current(context))
        val result = mobileBudget || smallTotalRam || isLowRam(low, Runtime.getRuntime().maxMemory())
        cachedLowRam = result
        return result
    }

    fun isLowRam(lowRamDevice: Boolean, maxMemoryBytes: Long): Boolean =
        lowRamDevice || maxMemoryBytes <= LOW_HEAP_BYTES

    /**
     * Smaller app heaps take the lighter playback and guide path.
     * A television whose heap is at least [FULL_HEAP_BYTES] keeps the current path.
     */
    fun keepsFullPath(lowRamDevice: Boolean, maxMemoryBytes: Long): Boolean =
        !isLowRam(lowRamDevice, maxMemoryBytes) && maxMemoryBytes >= FULL_HEAP_BYTES

    fun lightDevice(context: Context): Boolean {
        cachedLightDevice?.let { return it }
        val low = isLowRam(context)
        val heap = Runtime.getRuntime().maxMemory()
        val mobileBudget = com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD &&
            com.olympus.iptv.data.MobileProfile.light(com.olympus.iptv.data.MobileProfile.current(context))
        val light = mobileBudget || !keepsFullPath(low, heap)
        cachedLightDevice = light
        return light
    }

    fun isGoogleTvStreamer(context: Context): Boolean {
        cachedGoogleTvStreamer?.let { return it }
        val result = isTelevision(context) &&
            Build.MANUFACTURER.equals("Google", ignoreCase = true) &&
            (Build.MODEL.orEmpty().contains("Streamer", ignoreCase = true) ||
                Build.DEVICE.orEmpty().equals("kirkwood", ignoreCase = true) ||
                Build.VERSION.SDK_INT >= 34)
        cachedGoogleTvStreamer = result
        return result
    }

    fun isHighEndTv(context: Context): Boolean = isTelevision(context) && !isLowRam(context)

    fun pathFor(mobileBuild: Boolean, television: Boolean, setTopBox: Boolean): AndroidPath = when {
        mobileBuild || !television -> AndroidPath.MOBILE
        setTopBox -> AndroidPath.SET_TOP
        else -> AndroidPath.ANDROID_TV
    }

    fun isSetTopBox(
        fireTv: Boolean,
        manufacturer: String,
        model: String,
        device: String,
        product: String
    ): Boolean {
        if (fireTv) return true
        val maker = manufacturer.lowercase()
        val name = "$model $device $product".lowercase()
        if (maker.contains("nvidia") || name.contains("shield") || device.equals("mdarcy", ignoreCase = true)) return true
        if (maker.contains("onn") || name.contains("onn") || name.contains("streaming device")) return true
        if (maker == "google" && (name.contains("streamer") || device.equals("kirkwood", ignoreCase = true))) return true
        if (maker.contains("amazon") && (name.contains("aft") || name.contains("fire"))) return true
        return false
    }

    fun androidPath(context: Context): AndroidPath {
        val app = context.applicationContext
        val mobile = com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD || isTouchPrimary(app)
        val fireTv = app.packageManager.hasSystemFeature("amazon.hardware.fire_tv")
        val setTop = isSetTopBox(
            fireTv,
            Build.MANUFACTURER.orEmpty(),
            Build.MODEL.orEmpty(),
            Build.DEVICE.orEmpty(),
            Build.PRODUCT.orEmpty()
        )
        return pathFor(mobile, isTelevision(app), setTop)
    }
}
