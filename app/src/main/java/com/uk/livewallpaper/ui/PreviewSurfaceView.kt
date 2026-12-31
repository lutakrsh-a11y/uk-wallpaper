package com.uk.livewallpaper.ui

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.uk.livewallpaper.config.ScreenProfile
import com.uk.livewallpaper.oem.WallpaperApplyHelper
import com.uk.livewallpaper.render.DecoderArbiter
import com.uk.livewallpaper.render.UkGlesRenderer

class PreviewSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    private val appContext: Context = context.applicationContext ?: context
    private val renderer = UkGlesRenderer(
        context = appContext,
        ownerId = "in_app_preview",
        priority = DecoderArbiter.Priority.IN_APP_PREVIEW
    )

    @Volatile
    private var currentProfile: ScreenProfile? = null

    @Volatile
    private var rendererStarted: Boolean = false

    @Volatile
    private var resumed: Boolean = false

    @Volatile
    private var releasedForPicker: Boolean = false

    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0

    init {
        holder.addCallback(this)
    }

    fun bindProfile(profile: ScreenProfile) {
        currentProfile = profile
        val (displayW, displayH) = resolveDisplaySize()
        val oemCode = WallpaperApplyHelper.detectOemGuidance().oemCode
        renderer.updateProfile(profile, displayW, displayH, oemCode)
        if (resumed && !releasedForPicker) {
            pushVisibility(visible = true)
        }
    }

    fun onResume() {
        resumed = true
        releasedForPicker = false
        ensureRendererStarted()
        currentProfile?.let { bindProfile(it) }
        pushVisibility(visible = true)
    }

    fun onPause() {
        resumed = false
        pushVisibility(visible = false)
        renderer.releaseDecoderForPicker()
    }

    fun releaseForPicker() {
        releasedForPicker = true
        pushVisibility(visible = false)
        renderer.releaseDecoderForPicker()
    }

    fun telemetrySnapshot(): LongArray = renderer.getTelemetrySnapshot()

    override fun surfaceCreated(holder: SurfaceHolder) {
        ensureRendererStarted()
        val frame = holder.surfaceFrame
        if (frame != null && frame.width() > 0 && frame.height() > 0) {
            surfaceWidth = frame.width()
            surfaceHeight = frame.height()
            renderer.setSurface(holder.surface, surfaceWidth, surfaceHeight)
            currentProfile?.let { bindProfile(it) }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        ensureRendererStarted()
        renderer.setSurface(holder.surface, width, height)
        currentProfile?.let { bindProfile(it) }
        if (resumed && !releasedForPicker) {
            pushVisibility(visible = true)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceWidth = 0
        surfaceHeight = 0
        pushVisibility(visible = false)
        renderer.setSurface(null, 0, 0)
        renderer.releaseDecoderForPicker()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        if (rendererStarted) {
            rendererStarted = false
            renderer.destroy()
        }
    }

    private fun ensureRendererStarted() {
        if (!rendererStarted) {
            renderer.start()
            rendererStarted = true
        }
    }

    private fun pushVisibility(visible: Boolean) {
        if (!rendererStarted) return
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batterySaver = try {
            pm?.isPowerSaveMode == true
        } catch (_: Exception) {
            false
        }
        val thermalLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                (pm?.currentThermalStatus ?: 0).coerceIn(0, 4)
            } catch (_: Exception) {
                0
            }
        } else {
            0
        }
        renderer.setVisibility(
            visible = visible,
            isPreview = true,
            isKeyguardLocked = false,
            batterySaver = batterySaver,
            thermalLevel = thermalLevel
        )
    }

    private fun resolveDisplaySize(): Pair<Int, Int> {
        val metrics = resources?.displayMetrics
        val w = metrics?.widthPixels ?: 0
        val h = metrics?.heightPixels ?: 0
        return if (w > 0 && h > 0) w to h else 1080 to 2400
    }
}
