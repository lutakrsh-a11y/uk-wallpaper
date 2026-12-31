package com.uk.livewallpaper.oem

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.service.wallpaper.WallpaperService
import com.uk.livewallpaper.config.ScreenProfile
import com.uk.livewallpaper.config.ScreenProfileStore
import com.uk.livewallpaper.config.ScreenTarget
import com.uk.livewallpaper.config.SourceType
import com.uk.livewallpaper.nativeengine.UkNativeEngine
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ApplyMode {
    LIVE_HOME_OR_BOTH,
    LIVE_LOCK_SERVICE,
    STATIC_LOCK_FRAME,
    STATIC_HOME_FRAME
}

data class OemGuidance(
    val oemCode: Int,
    val oemName: String,
    val badgeText: String,
    val lockHint: String
)

object WallpaperApplyHelper {

    const val OEM_GENERIC = 0
    const val OEM_HYPER_OS = 1
    const val OEM_OXYGEN_OS = 2
    const val OEM_COLOR_OS = 3

    const val MAX_STATIC_EDGE_PX = 2560
    private const val DEFAULT_GEN_WIDTH = 720
    private const val DEFAULT_GEN_HEIGHT = 1280
    private const val PROCEDURAL_MAX_EDGE_PX = 1280

    fun detectOemGuidance(
        manufacturer: String = Build.MANUFACTURER,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): OemGuidance {
        val mfr = manufacturer.trim().lowercase(Locale.ROOT)
        val androidVer = formatAndroidVersion(sdkInt)
        return when {
            mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco") -> OemGuidance(
                oemCode = OEM_HYPER_OS,
                oemName = "HyperOS",
                badgeText = "HyperOS • Android $androidVer • Auto-Cap ≤ 2560px",
                lockHint = "HyperOS enforces strict codec and static image bounds. Use Apply Live Wallpaper for Home/Both or Set Static Lock Frame for direct lock screen application."
            )
            mfr.contains("oneplus") -> OemGuidance(
                oemCode = OEM_OXYGEN_OS,
                oemName = "OxygenOS",
                badgeText = "OxygenOS • Android $androidVer • Warm-Start Guard",
                lockHint = "OxygenOS releases in-app preview decoders before opening the system live wallpaper picker to avoid black preview frames."
            )
            mfr.contains("oppo") || mfr.contains("realme") -> OemGuidance(
                oemCode = OEM_COLOR_OS,
                oemName = "ColorOS",
                badgeText = "ColorOS • Android $androidVer • Codec Arbiter",
                lockHint = "ColorOS shares limited hardware decoder slots. If the live lock picker is restricted by your ROM, use Set Static Lock Frame."
            )
            else -> OemGuidance(
                oemCode = OEM_GENERIC,
                oemName = "Android",
                badgeText = "Android $androidVer • Dual Engine Ready",
                lockHint = "Use Apply Live Wallpaper for Home or Both, Set Live Lock Screen for a dedicated lock service, or Set Static Lock Frame."
            )
        }
    }

    fun buildLiveWallpaperIntent(
        context: Context,
        serviceClass: Class<out WallpaperService>
    ): Intent {
        val changeIntent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
            putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                ComponentName(context, serviceClass)
            )
        }
        val chooserIntent = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
        val pm = context.packageManager
        val changeSupported = resolveActivityCompat(pm, changeIntent)
        if (changeSupported) {
            return changeIntent
        }
        val chooserSupported = resolveActivityCompat(pm, chooserIntent)
        if (chooserSupported) {
            return chooserIntent
        }
        return changeIntent
    }

    fun applyStaticScreen(
        context: Context,
        target: ScreenTarget,
        store: ScreenProfileStore
    ): Result<Unit> = runCatching {
        val effectiveTarget = if (store.isLinked()) ScreenTarget.HOME else target
        val profile = store.getProfile(effectiveTarget)
        val thumbFile = store.thumbFile(effectiveTarget)

        val rawBitmap = if (profile.sourceType == SourceType.VIDEO && thumbFile.exists() && thumbFile.length() > 0L) {
            decodeBoundedBitmap(thumbFile, MAX_STATIC_EDGE_PX)
                ?: createProceduralBitmap(context, profile)
        } else {
            createProceduralBitmap(context, profile)
        }

        val finalBitmap = ensureCappedAndDimmed(rawBitmap, profile.dimPercent, MAX_STATIC_EDGE_PX)
        try {
            val flag = if (target == ScreenTarget.LOCK) {
                WallpaperManager.FLAG_LOCK
            } else {
                WallpaperManager.FLAG_SYSTEM
            }
            val wm = WallpaperManager.getInstance(context)
            wm.setBitmap(finalBitmap, null, true, flag)
        } finally {
            if (!finalBitmap.isRecycled) {
                finalBitmap.recycle()
            }
            if (rawBitmap !== finalBitmap && !rawBitmap.isRecycled) {
                rawBitmap.recycle()
            }
        }
    }

    internal fun capDimensions(width: Int, height: Int, maxEdge: Int = MAX_STATIC_EDGE_PX): Pair<Int, Int> {
        val w = max(1, width)
        val h = max(1, height)
        val longest = max(w, h)
        if (longest <= maxEdge) {
            return w to h
        }
        val scale = maxEdge.toFloat() / longest.toFloat()
        val cappedW = max(2, (w * scale).roundToInt() and 1.inv())
        val cappedH = max(2, (h * scale).roundToInt() and 1.inv())
        return min(cappedW, maxEdge) to min(cappedH, maxEdge)
    }

    private fun decodeBoundedBitmap(file: File, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var sampleSize = 1
        var longest = max(srcW, srcH)
        while (longest / sampleSize > maxEdge * 2) {
            sampleSize *= 2
        }

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun createProceduralBitmap(context: Context, profile: ScreenProfile): Bitmap {
        val metrics = context.resources?.displayMetrics
        val dw = metrics?.widthPixels ?: 0
        val dh = metrics?.heightPixels ?: 0
        val (baseW, baseH) = if (dw > 0 && dh > 0) {
            val longest = max(dw, dh)
            val targetLongest = min(longest, PROCEDURAL_MAX_EDGE_PX).coerceAtLeast(DEFAULT_GEN_HEIGHT.coerceAtMost(max(dw, dh)))
            val scale = targetLongest.toFloat() / longest.toFloat()
            val w = max(64, ((dw * scale).roundToInt()) and 1.inv())
            val h = max(64, ((dh * scale).roundToInt()) and 1.inv())
            w to h
        } else {
            DEFAULT_GEN_WIDTH to DEFAULT_GEN_HEIGHT
        }
        val (genW, genH) = capDimensions(baseW, baseH, MAX_STATIC_EDGE_PX)
        val rgba = UkNativeEngine.generateProceduralFrame(profile.presetId.code, genW, genH, 0.5f)
        val totalPixels = genW * genH
        val pixels = IntArray(totalPixels)

        if (rgba.size >= totalPixels * 4) {
            var byteIdx = 0
            for (i in 0 until totalPixels) {
                val r = rgba[byteIdx++].toInt() and 0xFF
                val g = rgba[byteIdx++].toInt() and 0xFF
                val b = rgba[byteIdx++].toInt() and 0xFF
                val a = rgba[byteIdx++].toInt() and 0xFF
                pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        } else {
            val fallbackColor = when (profile.presetId.code) {
                1 -> Color.rgb(8, 36, 32)
                2 -> Color.rgb(34, 22, 10)
                else -> Color.rgb(10, 18, 38)
            }
            pixels.fill(fallbackColor)
        }
        return Bitmap.createBitmap(pixels, genW, genH, Bitmap.Config.ARGB_8888)
    }

    private fun ensureCappedAndDimmed(source: Bitmap, dimPercent: Int, maxEdge: Int): Bitmap {
        val (targetW, targetH) = capDimensions(source.width, source.height, maxEdge)
        val clampedDim = dimPercent.coerceIn(0, 60)

        if (targetW == source.width && targetH == source.height && clampedDim == 0) {
            return source
        }

        val scaled = if (targetW != source.width || targetH != source.height) {
            Bitmap.createScaledBitmap(source, targetW, targetH, true)
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }

        if (clampedDim > 0) {
            val canvasTarget = if (scaled.isMutable) {
                scaled
            } else {
                scaled.copy(Bitmap.Config.ARGB_8888, true).also {
                    if (scaled !== source && !scaled.isRecycled) {
                        scaled.recycle()
                    }
                }
            }
            val canvas = Canvas(canvasTarget)
            val alpha = ((clampedDim / 100f) * 255f).roundToInt().coerceIn(0, 255)
            val dimPaint = Paint().apply {
                color = Color.argb(alpha, 0, 0, 0)
            }
            canvas.drawRect(0f, 0f, canvasTarget.width.toFloat(), canvasTarget.height.toFloat(), dimPaint)
            return canvasTarget
        }

        return scaled
    }

    @Suppress("DEPRECATION")
    private fun resolveActivityCompat(pm: PackageManager, intent: Intent): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())) != null
            } else {
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun formatAndroidVersion(sdkInt: Int): String = when (sdkInt) {
        26 -> "8.0"
        27 -> "8.1"
        28 -> "9"
        29 -> "10"
        30 -> "11"
        31, 32 -> "12"
        33 -> "13"
        34 -> "14"
        35 -> "15"
        36 -> "16"
        else -> "API $sdkInt"
    }
}
