package com.uk.livewallpaper

import android.app.KeyguardManager
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import com.uk.livewallpaper.config.ScreenProfile
import com.uk.livewallpaper.config.ScreenProfileStore
import com.uk.livewallpaper.config.ScreenTarget
import com.uk.livewallpaper.config.SourceType
import com.uk.livewallpaper.media.MediaPreflight
import com.uk.livewallpaper.render.DecoderArbiter
import com.uk.livewallpaper.render.UkGlesRenderer
import java.util.concurrent.atomic.AtomicInteger

open class UkWallpaperService : WallpaperService() {

    protected open val defaultTarget: ScreenTarget = ScreenTarget.HOME

    private lateinit var store: ScreenProfileStore

    override fun onCreate() {
        super.onCreate()
        store = ScreenProfileStore(this)
    }

    override fun onCreateEngine(): Engine = UkEngine()

    inner class UkEngine : Engine() {

        private val engineId = "${this@UkWallpaperService.javaClass.simpleName}-${ENGINE_SEQ.incrementAndGet()}"
        private var renderer: UkGlesRenderer? = null

        private var engineVisible: Boolean = false
        private var lastSurfaceW: Int = 0
        private var lastSurfaceH: Int = 0
        private var lastFixedW: Int = -1
        private var lastFixedH: Int = -1
        private var lastLoadedTarget: ScreenTarget? = null
        private var lastLoadedStamp: Long = -1L
        private var lastLoadedProfileSig: Int = 0
        private var receiverRegistered: Boolean = false

        private val screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                when (action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        val r = renderer ?: return
                        r.setVisibility(
                            visible = false,
                            isPreview = isPreview,
                            isKeyguardLocked = true,
                            batterySaver = isPowerSaveActive(),
                            thermalLevel = currentThermalLevel()
                        )
                    }
                    Intent.ACTION_SCREEN_ON,
                    Intent.ACTION_USER_PRESENT -> {
                        syncProfileAndVisibility(engineVisible)
                    }
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            if (!::store.isInitialized) {
                store = ScreenProfileStore(this@UkWallpaperService)
            }
            val priority = if (isPreview) {
                DecoderArbiter.Priority.SYSTEM_PREVIEW
            } else {
                DecoderArbiter.Priority.ACTIVE_WALLPAPER
            }
            val r = UkGlesRenderer(this@UkWallpaperService, engineId, priority)
            r.start()
            renderer = r

            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    this@UkWallpaperService,
                    screenReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                receiverRegistered = true
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            val frame = holder.surfaceFrame
            val dm = resources.displayMetrics
            val w = if (frame != null && frame.width() > 0) frame.width() else dm.widthPixels.coerceAtLeast(720)
            val h = if (frame != null && frame.height() > 0) frame.height() else dm.heightPixels.coerceAtLeast(1280)
            lastSurfaceW = w
            lastSurfaceH = h

            val profile = syncProfileOnly(force = true)
            applyFixedSizeGuarded(holder, profile, w, h)
            renderer?.setSurface(holder.surface, w, h)
            syncVisibilityOnly(engineVisible || isPreview)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            if (width <= 0 || height <= 0) return
            lastSurfaceW = width
            lastSurfaceH = height
            val profile = syncProfileOnly(force = false)
            applyFixedSizeGuarded(holder, profile, width, height)
            renderer?.setSurface(holder.surface, width, height)
        }

        override fun onSurfaceRedrawNeeded(holder: SurfaceHolder) {
            super.onSurfaceRedrawNeeded(holder)
            val r = renderer ?: return
            syncProfileOnly(force = false)
            if (lastSurfaceW > 0 && lastSurfaceH > 0) {
                r.setSurface(holder.surface, lastSurfaceW, lastSurfaceH)
            }
            r.requestRedrawSync(200L)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            engineVisible = visible
            syncProfileAndVisibility(visible)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            renderer?.setSurface(null, 0, 0)
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            if (receiverRegistered) {
                receiverRegistered = false
                runCatching { unregisterReceiver(screenReceiver) }
            }
            renderer?.destroy()
            renderer = null
            super.onDestroy()
        }

        private fun syncProfileAndVisibility(visible: Boolean) {
            if (visible || isPreview) {
                val profile = syncProfileOnly(force = false)
                surfaceHolder?.let { holder ->
                    if (lastSurfaceW > 0 && lastSurfaceH > 0) {
                        applyFixedSizeGuarded(holder, profile, lastSurfaceW, lastSurfaceH)
                    }
                }
            }
            syncVisibilityOnly(visible)
        }

        private fun syncProfileOnly(force: Boolean): ScreenProfile {
            val resolvedTarget = resolveActiveTarget()
            val profile = store.getEffectiveProfile(resolvedTarget)
            val sig = profileSignature(profile)
            if (force ||
                lastLoadedTarget != resolvedTarget ||
                lastLoadedStamp != profile.updatedAt ||
                lastLoadedProfileSig != sig
            ) {
                lastLoadedTarget = resolvedTarget
                lastLoadedStamp = profile.updatedAt
                lastLoadedProfileSig = sig
                val (dw, dh) = currentDisplaySize()
                renderer?.updateProfile(profile, dw, dh, detectOemCode())
            }
            return profile
        }

        private fun syncVisibilityOnly(visible: Boolean) {
            val locked = isKeyguardCurrentlyLocked()
            renderer?.setVisibility(
                visible = visible,
                isPreview = isPreview,
                isKeyguardLocked = locked,
                batterySaver = isPowerSaveActive(),
                thermalLevel = currentThermalLevel()
            )
        }

        private fun applyFixedSizeGuarded(
            holder: SurfaceHolder,
            profile: ScreenProfile,
            currentW: Int,
            currentH: Int
        ) {
            val (dispW, dispH) = currentDisplaySize()
            val baseW = if (dispW > 0) dispW else currentW
            val baseH = if (dispH > 0) dispH else currentH
            val plan = MediaPreflight.planForFile(
                context = this@UkWallpaperService,
                file = store.videoFile(profile.target).takeIf {
                    profile.sourceType == SourceType.VIDEO && it.exists()
                },
                videoW = profile.videoWidth,
                videoH = profile.videoHeight,
                videoFps = profile.videoFps,
                displayW = baseW,
                displayH = baseH,
                oemCode = detectOemCode(),
                powerProfile = profile.powerProfile,
                scaleMode = profile.scaleMode
            )
            val targetW = plan.renderSurfaceW.coerceAtLeast(64)
            val targetH = plan.renderSurfaceH.coerceAtLeast(64)
            if (targetW != lastFixedW || targetH != lastFixedH) {
                lastFixedW = targetW
                lastFixedH = targetH
                runCatching { holder.setFixedSize(targetW, targetH) }
            }
        }

        private fun resolveActiveTarget(): ScreenTarget {
            val locked = isKeyguardCurrentlyLocked()
            val linked = store.isLinked()
            val baseTarget = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val flags = runCatching { wallpaperFlags }.getOrDefault(0)
                val hasSystem = (flags and WallpaperManager.FLAG_SYSTEM) != 0
                val hasLock = (flags and WallpaperManager.FLAG_LOCK) != 0
                when {
                    hasLock && !hasSystem -> ScreenTarget.LOCK
                    hasSystem && !hasLock -> ScreenTarget.HOME
                    hasSystem && hasLock -> if (locked) ScreenTarget.LOCK else ScreenTarget.HOME
                    defaultTarget == ScreenTarget.HOME -> if (locked) ScreenTarget.LOCK else ScreenTarget.HOME
                    else -> defaultTarget
                }
            } else {
                if (defaultTarget == ScreenTarget.HOME) {
                    if (locked) ScreenTarget.LOCK else ScreenTarget.HOME
                } else {
                    ScreenTarget.LOCK
                }
            }
            return if (baseTarget == ScreenTarget.LOCK && linked) ScreenTarget.HOME else baseTarget
        }

        private fun isKeyguardCurrentlyLocked(): Boolean {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            return km?.isKeyguardLocked == true
        }

        private fun isPowerSaveActive(): Boolean {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            return pm?.isPowerSaveMode == true
        }

        private fun currentThermalLevel(): Int {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return 0
                return when (pm.currentThermalStatus) {
                    PowerManager.THERMAL_STATUS_NONE,
                    PowerManager.THERMAL_STATUS_LIGHT -> 0
                    PowerManager.THERMAL_STATUS_MODERATE -> 2
                    PowerManager.THERMAL_STATUS_SEVERE,
                    PowerManager.THERMAL_STATUS_CRITICAL,
                    PowerManager.THERMAL_STATUS_EMERGENCY,
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> 3
                    else -> 0
                }
            }
            return 0
        }

        private fun currentDisplaySize(): Pair<Int, Int> {
            val dm = resources.displayMetrics
            return dm.widthPixels.coerceAtLeast(64) to dm.heightPixels.coerceAtLeast(64)
        }

        private fun profileSignature(p: ScreenProfile): Int {
            var h = p.target.code
            h = 31 * h + p.sourceType.ordinal
            h = 31 * h + p.presetId.code
            h = 31 * h + p.scaleMode.code
            h = 31 * h + p.powerProfile.code
            h = 31 * h + p.dimPercent
            h = 31 * h + p.videoFileName.hashCode()
            h = 31 * h + p.videoWidth
            h = 31 * h + p.videoHeight
            return h
        }

        private fun detectOemCode(): Int {
            val m = Build.MANUFACTURER.lowercase()
            val b = Build.BRAND.lowercase()
            return when {
                m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ||
                    b.contains("xiaomi") || b.contains("redmi") || b.contains("poco") -> 1
                m.contains("oneplus") || b.contains("oneplus") -> 2
                m.contains("oppo") || m.contains("realme") ||
                    b.contains("oppo") || b.contains("realme") -> 3
                else -> 0
            }
        }
    }

    companion object {
        private val ENGINE_SEQ = AtomicInteger(0)
    }
}
