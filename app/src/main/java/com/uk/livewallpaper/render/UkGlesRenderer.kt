package com.uk.livewallpaper.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.uk.livewallpaper.config.PowerProfile
import com.uk.livewallpaper.config.PresetId
import com.uk.livewallpaper.config.ScaleMode
import com.uk.livewallpaper.config.ScreenProfile
import com.uk.livewallpaper.config.ScreenTarget
import com.uk.livewallpaper.config.SourceType
import com.uk.livewallpaper.media.MediaPlanResult
import com.uk.livewallpaper.media.MediaPreflight
import com.uk.livewallpaper.nativeengine.UkNativeEngine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class UkGlesRenderer(
    private val context: Context,
    private val ownerId: String,
    private val priority: DecoderArbiter.Priority
) : SurfaceTexture.OnFrameAvailableListener {

    private var handlerThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    private val started = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)
    private val pendingRedrawLatches = mutableListOf<CountDownLatch>()
    private val latchLock = Any()

    // Native Rust engine handle (destroyed only after render thread exits)
    @Volatile
    private var engineHandle: Long = 0L

    // State accessed exclusively on renderThread (after start)
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglAvailable: Boolean = false

    private var currentSurface: Surface? = null
    private var surfaceW: Int = 0
    private var surfaceH: Int = 0
    private var displayW: Int = 1080
    private var displayH: Int = 1920
    private var oemCode: Int = 0

    private var currentProfile: ScreenProfile = ScreenProfile(
        target = ScreenTarget.HOME,
        sourceType = SourceType.PRESET,
        presetId = PresetId.OBSIDIAN_AURORA,
        videoFileName = "uk_home.mp4",
        thumbFileName = "uk_home_thumb.png",
        scaleMode = ScaleMode.SMART_FILL,
        powerProfile = PowerProfile.BALANCED,
        dimPercent = 0,
        videoWidth = 0,
        videoHeight = 0,
        videoFps = 0f,
        optimized = false,
        updatedAt = 0L
    )
    private var currentPlan: MediaPlanResult? = null

    private var visible: Boolean = false
    private var isPreview: Boolean = false
    private var isKeyguardLocked: Boolean = false
    private var batterySaver: Boolean = false
    private var thermalLevel: Int = 0

    private var shouldDecode: Boolean = false
    private var shouldRender: Boolean = false
    private var targetFrameIntervalMs: Int = 33

    // GL objects
    private var program: Int = 0
    private var oesTexId: Int = 0
    private var warmTexId: Int = 0
    private var warmTexW: Int = 0
    private var warmTexH: Int = 0
    private var warmKey: String = ""
    private var quadBuffer: FloatBuffer? = null

    private var aPosLoc = -1
    private var aTexLoc = -1
    private var uOesMatrixLoc = -1
    private var uUvScaleLoc = -1
    private var uUvOffsetLoc = -1
    private var uUseOesLoc = -1
    private var uOesTexLoc = -1
    private var uWarmTexLoc = -1
    private var uTexelStepLoc = -1
    private var uSharpenLoc = -1
    private var uDimFactorLoc = -1
    private var uDitherAmpLoc = -1
    private var uFadeAlphaLoc = -1
    private var uVignetteLoc = -1
    private var uContrastLoc = -1

    private var surfaceTexture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null
    private var decoderSession: VideoDecoderSession? = null

    private val oesMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val frameAvailableFlag = AtomicBoolean(false)
    @Volatile
    private var hasDecodedVideoFrame: Boolean = false
    @Volatile
    private var lastDecodedPtsNs: Long = 0L
    private var firstVideoFrameWallNs: Long = 0L
    private var procStartWallNs: Long = System.nanoTime()
    private var procBuffer: ByteBuffer? = null

    private val lastTelemetry = AtomicLong(0L)
    @Volatile
    private var telemetrySnapshot: LongArray = longArrayOf(0L, 0L, 0L, 0L, 0L)

    private val frameTickRunnable = Runnable {
        if (destroyed.get()) return@Runnable
        renderTick(forceDraw = false)
    }

    fun start() {
        if (destroyed.get()) return
        if (!started.compareAndSet(false, true)) return

        val dm = context.resources.displayMetrics
        displayW = dm.widthPixels.coerceAtLeast(720)
        displayH = dm.heightPixels.coerceAtLeast(1280)
        engineHandle = UkNativeEngine.createEngine(oemCode, displayW, displayH)

        val thread = HandlerThread("UkGlesRenderer-$ownerId")
        thread.start()
        val handler = Handler(thread.looper)
        handlerThread = thread
        renderHandler = handler

        handler.post {
            initEglAndGl()
        }
    }

    fun setSurface(surface: Surface?, width: Int, height: Int) {
        if (destroyed.get()) return
        val handler = renderHandler ?: return
        if (surface == null || !surface.isValid || width <= 0 || height <= 0) {
            abortPendingRedrawLatches()
        }
        handler.post {
            if (destroyed.get()) return@post
            applySurfaceOnThread(surface, width, height)
        }
    }

    fun updateProfile(profile: ScreenProfile, displayW: Int, displayH: Int, oemCode: Int) {
        if (destroyed.get()) return
        val handler = renderHandler
        if (handler == null) {
            currentProfile = profile
            this.displayW = displayW.coerceAtLeast(64)
            this.displayH = displayH.coerceAtLeast(64)
            this.oemCode = oemCode
            return
        }
        handler.post {
            if (destroyed.get()) return@post
            this.displayW = displayW.coerceAtLeast(64)
            this.displayH = displayH.coerceAtLeast(64)
            this.oemCode = oemCode

            val sourceChanged = currentProfile.target != profile.target ||
                currentProfile.sourceType != profile.sourceType ||
                currentProfile.presetId != profile.presetId ||
                currentProfile.videoFileName != profile.videoFileName ||
                currentProfile.updatedAt != profile.updatedAt

            currentProfile = profile
            recomputePlanOnThread()

            if (sourceChanged) {
                hasDecodedVideoFrame = false
                firstVideoFrameWallNs = 0L
                frameAvailableFlag.set(false)
                warmKey = ""
            }

            if (eglSurface != EGL14.EGL_NO_SURFACE && surfaceW > 0 && surfaceH > 0) {
                ensureWarmTextureOnThread()
                renderTick(forceDraw = true)
                syncDecoderOnThread()
                scheduleNextTickIfNeeded()
            }
        }
    }

    fun setVisibility(
        visible: Boolean,
        isPreview: Boolean,
        isKeyguardLocked: Boolean,
        batterySaver: Boolean,
        thermalLevel: Int
    ) {
        if (destroyed.get()) return
        val handler = renderHandler ?: return
        handler.post {
            if (destroyed.get()) return@post
            this.visible = visible
            this.isPreview = isPreview
            this.isKeyguardLocked = isKeyguardLocked
            this.batterySaver = batterySaver
            this.thermalLevel = thermalLevel

            evaluateLifecycleOnThread()
            syncDecoderOnThread()

            if (shouldRender && eglSurface != EGL14.EGL_NO_SURFACE && surfaceW > 0 && surfaceH > 0) {
                ensureWarmTextureOnThread()
                renderTick(forceDraw = true)
                scheduleNextTickIfNeeded()
            } else {
                renderHandler?.removeCallbacks(frameTickRunnable)
            }
        }
    }

    fun requestRedrawSync(timeoutMs: Long = 200L) {
        if (destroyed.get()) return
        val handler = renderHandler ?: return
        val latch = CountDownLatch(1)
        synchronized(latchLock) {
            if (destroyed.get()) return
            pendingRedrawLatches.add(latch)
        }
        val posted = handler.post {
            try {
                if (!destroyed.get() && eglSurface != EGL14.EGL_NO_SURFACE && surfaceW > 0 && surfaceH > 0) {
                    ensureWarmTextureOnThread()
                    renderTick(forceDraw = true)
                }
            } finally {
                latch.countDown()
                synchronized(latchLock) {
                    pendingRedrawLatches.remove(latch)
                }
            }
        }
        if (!posted) {
            synchronized(latchLock) { pendingRedrawLatches.remove(latch) }
            return
        }
        try {
            latch.await(timeoutMs.coerceIn(10L, 200L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun releaseDecoderForPicker() {
        val handler = renderHandler
        if (handler == null || destroyed.get()) {
            DecoderArbiter.release(ownerId)
            return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                decoderSession?.stop()
                hasDecodedVideoFrame = false
                frameAvailableFlag.set(false)
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            runCatching { latch.await(150L, TimeUnit.MILLISECONDS) }
        }
        DecoderArbiter.release(ownerId)
    }

    fun getTelemetrySnapshot(): LongArray {
        val h = engineHandle
        if (h > 0L && !destroyed.get()) {
            val fresh = UkNativeEngine.getTelemetry(h)
            if (fresh.size >= 5) {
                telemetrySnapshot = fresh
                return fresh
            }
        }
        return telemetrySnapshot.copyOf()
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        abortPendingRedrawLatches()

        val handler = renderHandler
        val thread = handlerThread
        renderHandler = null
        handlerThread = null

        if (handler != null && thread != null) {
            val teardownLatch = CountDownLatch(1)
            val posted = handler.post {
                try {
                    handler.removeCallbacks(frameTickRunnable)
                    teardownOnThread()
                } finally {
                    teardownLatch.countDown()
                }
            }
            if (posted) {
                runCatching { teardownLatch.await(400L, TimeUnit.MILLISECONDS) }
            }
            thread.quitSafely()
            runCatching { thread.join(1000L) }
        } else {
            DecoderArbiter.release(ownerId)
        }

        val handle = engineHandle
        engineHandle = 0L
        if (handle > 0L) {
            UkNativeEngine.destroyEngine(handle)
        }
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        if (destroyed.get()) return
        frameAvailableFlag.set(true)
        renderHandler?.post {
            if (!destroyed.get() && shouldRender) {
                renderTick(forceDraw = false)
            }
        }
    }

    private fun abortPendingRedrawLatches() {
        synchronized(latchLock) {
            for (l in pendingRedrawLatches) {
                l.countDown()
            }
            pendingRedrawLatches.clear()
        }
    }

    private fun initEglAndGl() {
        try {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return

            var config = chooseEglConfig(display, EGL_OPENGL_ES3_BIT_KHR)
            var context = if (config != null) {
                createEglContext(display, config, 3)
            } else {
                EGL14.EGL_NO_CONTEXT
            }

            if (context == EGL14.EGL_NO_CONTEXT) {
                config = chooseEglConfig(display, EGL14.EGL_OPENGL_ES2_BIT)
                if (config != null) {
                    context = createEglContext(display, config, 2)
                }
            }

            if (config == null || context == EGL14.EGL_NO_CONTEXT) {
                EGL14.eglTerminate(display)
                return
            }

            // Create 1x1 pbuffer surface so GL resources can be initialized cleanly before window attaches
            val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            val pbuf = EGL14.eglCreatePbufferSurface(display, config, pbufAttribs, 0)
            if (pbuf == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, pbuf, pbuf, context)) {
                if (pbuf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuf)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                return
            }

            eglDisplay = display
            eglConfig = config
            eglContext = context
            eglSurface = pbuf
            eglAvailable = true

            initGlObjects()
        } catch (_: Throwable) {
            eglAvailable = false
        }
    }

    private fun chooseEglConfig(display: EGLDisplay, renderableBit: Int): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, renderableBit,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] <= 0) {
            return null
        }
        return configs[0]
    }

    private fun createEglContext(display: EGLDisplay, config: EGLConfig, clientVersion: Int): EGLContext {
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, clientVersion, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        return ctx ?: EGL14.EGL_NO_CONTEXT
    }

    private fun initGlObjects() {
        val quadData = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        quadBuffer = ByteBuffer.allocateDirect(quadData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(quadData)
                position(0)
            }

        val texIds = IntArray(2)
        GLES20.glGenTextures(2, texIds, 0)
        oesTexId = texIds[0]
        warmTexId = texIds[1]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, warmTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        program = buildProgram()
        aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uOesMatrixLoc = GLES20.glGetUniformLocation(program, "uOesMatrix")
        uUvScaleLoc = GLES20.glGetUniformLocation(program, "uUvScale")
        uUvOffsetLoc = GLES20.glGetUniformLocation(program, "uUvOffset")
        uUseOesLoc = GLES20.glGetUniformLocation(program, "uUseOes")
        uOesTexLoc = GLES20.glGetUniformLocation(program, "uOesTex")
        uWarmTexLoc = GLES20.glGetUniformLocation(program, "uWarmTex")
        uTexelStepLoc = GLES20.glGetUniformLocation(program, "uTexelStep")
        uSharpenLoc = GLES20.glGetUniformLocation(program, "uSharpen")
        uDimFactorLoc = GLES20.glGetUniformLocation(program, "uDimFactor")
        uDitherAmpLoc = GLES20.glGetUniformLocation(program, "uDitherAmp")
        uFadeAlphaLoc = GLES20.glGetUniformLocation(program, "uFadeAlpha")
        uVignetteLoc = GLES20.glGetUniformLocation(program, "uVignette")
        uContrastLoc = GLES20.glGetUniformLocation(program, "uContrast")

        val st = SurfaceTexture(oesTexId)
        st.setOnFrameAvailableListener(this)
        surfaceTexture = st
        decoderSurface = Surface(st)
    }

    private fun applySurfaceOnThread(surface: Surface?, width: Int, height: Int) {
        renderHandler?.removeCallbacks(frameTickRunnable)

        if (surface == null || !surface.isValid || width <= 0 || height <= 0) {
            decoderSession?.stop()
            decoderSession = null
            hasDecodedVideoFrame = false
            frameAvailableFlag.set(false)
            currentSurface = null
            surfaceW = 0
            surfaceH = 0
            attachPbufferSurface()
            return
        }

        val surfaceChanged = currentSurface !== surface
        currentSurface = surface
        surfaceW = width
        surfaceH = height

        if (eglAvailable && surfaceChanged) {
            hasDecodedVideoFrame = false
            firstVideoFrameWallNs = 0L
            frameAvailableFlag.set(false)
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            val cfg = eglConfig
            if (cfg != null) {
                val winAttribs = intArrayOf(EGL14.EGL_NONE)
                val winSurface = runCatching {
                    EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, winAttribs, 0)
                }.getOrDefault(EGL14.EGL_NO_SURFACE)
                if (winSurface != EGL14.EGL_NO_SURFACE &&
                    EGL14.eglMakeCurrent(eglDisplay, winSurface, winSurface, eglContext)
                ) {
                    eglSurface = winSurface
                } else {
                    if (winSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, winSurface)
                    attachPbufferSurface()
                    return
                }
            }
        }

        recomputePlanOnThread()
        evaluateLifecycleOnThread()

        // Immediate warm-start render BEFORE decoder spin-up so OxygenOS 15 never shows black!
        ensureWarmTextureOnThread()
        renderTick(forceDraw = true)

        syncDecoderOnThread()
        scheduleNextTickIfNeeded()
    }

    private fun attachPbufferSurface() {
        if (!eglAvailable) return
        val cfg = eglConfig ?: return
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            eglSurface = EGL14.EGL_NO_SURFACE
        }
        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val pbuf = EGL14.eglCreatePbufferSurface(eglDisplay, cfg, pbufAttribs, 0)
        if (pbuf != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbuf, pbuf, eglContext)
            eglSurface = pbuf
        }
    }

    private fun recomputePlanOnThread() {
        val targetFile = File(context.filesDir, currentProfile.videoFileName)
        currentPlan = MediaPreflight.planForFile(
            context = context,
            file = targetFile.takeIf { currentProfile.sourceType == SourceType.VIDEO && it.exists() },
            videoW = currentProfile.videoWidth,
            videoH = currentProfile.videoHeight,
            videoFps = currentProfile.videoFps,
            displayW = displayW,
            displayH = displayH,
            oemCode = oemCode,
            powerProfile = currentProfile.powerProfile,
            scaleMode = currentProfile.scaleMode
        )
    }

    private fun evaluateLifecycleOnThread() {
        val handle = engineHandle
        if (handle <= 0L) return
        val active = visible || isPreview
        val dir = UkNativeEngine.updateLifecycle(
            handle = handle,
            visible = active,
            isPreview = isPreview,
            isKeyguardLocked = isKeyguardLocked,
            batterySaver = batterySaver,
            thermalLevel = thermalLevel,
            powerCode = currentProfile.powerProfile.code,
            screenTargetCode = currentProfile.target.code,
            timestampNs = System.nanoTime()
        )
        if (dir.size >= 5) {
            shouldDecode = dir[1] != 0
            shouldRender = dir[2] != 0
            targetFrameIntervalMs = dir[3].coerceIn(16, 1000)
        } else {
            shouldDecode = active
            shouldRender = active
            targetFrameIntervalMs = 33
        }
    }

    private fun syncDecoderOnThread() {
        val active = (visible || isPreview) && shouldDecode &&
            currentProfile.sourceType == SourceType.VIDEO &&
            currentSurface != null && surfaceW > 0 && surfaceH > 0

        val videoFile = File(context.filesDir, currentProfile.videoFileName)
        if (!active || !videoFile.exists() || videoFile.length() == 0L) {
            decoderSession?.setPaused(true)
            return
        }

        val targetSurface = decoderSurface ?: return
        val fps = currentPlan?.targetFps ?: if (currentProfile.videoFps > 0f) currentProfile.videoFps else 30f

        var session = decoderSession
        if (session == null) {
            session = VideoDecoderSession(
                ownerId = ownerId,
                priority = priority,
                outputSurface = targetSurface,
                onDecodedPts = { ptsNs ->
                    lastDecodedPtsNs = ptsNs
                },
                onFallbackToWarmStart = {
                    hasDecodedVideoFrame = false
                    frameAvailableFlag.set(false)
                    renderHandler?.post {
                        if (!destroyed.get() && eglSurface != EGL14.EGL_NO_SURFACE && surfaceW > 0 && surfaceH > 0) {
                            ensureWarmTextureOnThread()
                            renderTick(forceDraw = true)
                        }
                    }
                }
            )
            decoderSession = session
        }
        session.startOrUpdate(videoFile, fps, startPaused = false)
    }

    private fun ensureWarmTextureOnThread() {
        if (!eglAvailable || warmTexId == 0) return
        val key = "${currentProfile.sourceType.name}:${currentProfile.presetId.code}:${currentProfile.thumbFileName}:${currentProfile.updatedAt}"
        if (key == warmKey && warmTexW > 0 && warmTexH > 0) return

        if (currentProfile.sourceType == SourceType.VIDEO) {
            val thumbFile = File(context.filesDir, currentProfile.thumbFileName)
            if (thumbFile.exists() && thumbFile.length() > 0L) {
                val bmp = runCatching { BitmapFactory.decodeFile(thumbFile.absolutePath) }.getOrNull()
                if (bmp != null) {
                    try {
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, warmTexId)
                        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                        warmTexW = bmp.width
                        warmTexH = bmp.height
                        warmKey = key
                        return
                    } finally {
                        bmp.recycle()
                    }
                }
            }
        }

        // Fallback or Preset initial texture via fast Rust procedural RGBA8888 generator
        uploadProceduralFrameOnThread(0f)
        warmKey = key
    }

    private fun uploadProceduralFrameOnThread(timeSec: Float) {
        if (!eglAvailable || warmTexId == 0) return
        val (pw, ph) = proceduralDimensions()
        val rgba = UkNativeEngine.generateProceduralFrame(currentProfile.presetId.code, pw, ph, timeSec)
        if (rgba.size != pw * ph * 4) return

        val buf = procBuffer?.takeIf { it.capacity() == rgba.size }
            ?: ByteBuffer.allocateDirect(rgba.size).order(ByteOrder.nativeOrder()).also { procBuffer = it }
        buf.clear()
        buf.put(rgba)
        buf.position(0)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, warmTexId)
        if (warmTexW == pw && warmTexH == ph) {
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, pw, ph, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        } else {
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, pw, ph, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            warmTexW = pw
            warmTexH = ph
        }
    }

    private fun proceduralDimensions(): Pair<Int, Int> {
        val sw = surfaceW.coerceAtLeast(240)
        val sh = surfaceH.coerceAtLeast(320)
        val maxEdge = when (currentProfile.powerProfile) {
            PowerProfile.QUALITY -> 360
            PowerProfile.BALANCED -> 288
            PowerProfile.ECO -> 224
        }
        return if (sh >= sw) {
            val w = ((sw.toFloat() / sh.toFloat()) * maxEdge).roundToInt().coerceIn(120, maxEdge)
            w to maxEdge
        } else {
            val h = ((sh.toFloat() / sw.toFloat()) * maxEdge).roundToInt().coerceIn(120, maxEdge)
            maxEdge to h
        }
    }

    private fun renderTick(forceDraw: Boolean) {
        if (!eglAvailable || eglSurface == EGL14.EGL_NO_SURFACE || currentSurface == null || surfaceW <= 0 || surfaceH <= 0) {
            return
        }
        if (!forceDraw && !shouldRender && !visible && !isPreview) {
            return
        }

        val nowNs = System.nanoTime()
        val timeSec = ((nowNs - procStartWallNs).coerceAtLeast(0L) / 1_000_000_000.0).toFloat()

        var decoderUpdated = false
        if (frameAvailableFlag.compareAndSet(true, false)) {
            val st = surfaceTexture
            if (st != null) {
                val updated = runCatching {
                    st.updateTexImage()
                    st.getTransformMatrix(oesMatrix)
                    true
                }.getOrDefault(false)
                if (updated) {
                    if (!hasDecodedVideoFrame) {
                        firstVideoFrameWallNs = nowNs
                    }
                    hasDecodedVideoFrame = true
                    decoderUpdated = true
                }
            }
        }

        val isPresetAnimating = currentProfile.sourceType == SourceType.PRESET && (visible || isPreview)
        val useOes = currentProfile.sourceType == SourceType.VIDEO && hasDecodedVideoFrame

        if (currentProfile.sourceType == SourceType.PRESET || !useOes) {
            if (isPresetAnimating) {
                uploadProceduralFrameOnThread(timeSec)
            } else {
                ensureWarmTextureOnThread()
            }
        }

        val fadeAlpha = if (useOes) {
            if (firstVideoFrameWallNs == 0L) 1f
            else ((nowNs - firstVideoFrameWallNs) / 220_000_000f).coerceIn(0f, 1f)
        } else {
            1f
        }
        val shaderAnimating = isPresetAnimating || (useOes && fadeAlpha < 1f)

        val handle = engineHandle
        if (!forceDraw && handle > 0L) {
            val ptsNs = if (decoderUpdated) lastDecodedPtsNs else nowNs
            val submit = UkNativeEngine.shouldSubmitFrame(
                handle = handle,
                framePtsNs = ptsNs,
                vsyncNs = nowNs,
                shaderAnimating = shaderAnimating,
                decoderUpdated = decoderUpdated
            )
            if (!submit) {
                refreshTelemetryPeriod(nowNs)
                scheduleNextTickIfNeeded()
                return
            }
        }

        drawFrame(useOes, fadeAlpha, timeSec)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        refreshTelemetryPeriod(nowNs)

        if (isPresetAnimating || (useOes && fadeAlpha < 1f)) {
            scheduleNextTickIfNeeded()
        }
    }

    private fun drawFrame(useOes: Boolean, fadeAlpha: Float, timeSec: Float) {
        val plan = currentPlan
        val decodeW = if (useOes) (plan?.decodeW ?: surfaceW) else max(1, warmTexW)
        val decodeH = if (useOes) (plan?.decodeH ?: surfaceH) else max(1, warmTexH)

        val shaderParams = UkNativeEngine.computeShaderParams(
            renderW = surfaceW,
            renderH = surfaceH,
            decodeW = decodeW,
            decodeH = decodeH,
            dimPercent = currentProfile.dimPercent,
            powerCode = currentProfile.powerProfile.code,
            fadeAlpha = fadeAlpha,
            timeSec = timeSec
        )

        val sharpen = shaderParams.getOrElse(0) { 0.06f }
        val dimFactor = shaderParams.getOrElse(1) { 1f }
        val ditherAmp = shaderParams.getOrElse(2) { 1.4f / 255f }
        val fade = shaderParams.getOrElse(3) { fadeAlpha }
        val vignette = shaderParams.getOrElse(4) { 0.06f }
        val contrast = shaderParams.getOrElse(5) { 1.02f }

        val applyPlanUv = currentProfile.sourceType == SourceType.VIDEO &&
            (useOes || File(context.filesDir, currentProfile.thumbFileName).exists())
        val uvScaleX = if (applyPlanUv && plan != null) plan.uvScaleX else 1f
        val uvScaleY = if (applyPlanUv && plan != null) plan.uvScaleY else 1f
        val uvOffsetX = if (applyPlanUv && plan != null) plan.uvOffsetX else 0f
        val uvOffsetY = if (applyPlanUv && plan != null) plan.uvOffsetY else 0f

        GLES20.glViewport(0, 0, surfaceW, surfaceH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(uOesTexLoc, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, warmTexId)
        GLES20.glUniform1i(uWarmTexLoc, 1)

        GLES20.glUniformMatrix4fv(uOesMatrixLoc, 1, false, oesMatrix, 0)
        GLES20.glUniform2f(uUvScaleLoc, uvScaleX, uvScaleY)
        GLES20.glUniform2f(uUvOffsetLoc, uvOffsetX, uvOffsetY)
        GLES20.glUniform1i(uUseOesLoc, if (useOes) 1 else 0)
        GLES20.glUniform2f(uTexelStepLoc, 1f / max(1, surfaceW), 1f / max(1, surfaceH))
        GLES20.glUniform1f(uSharpenLoc, sharpen)
        GLES20.glUniform1f(uDimFactorLoc, dimFactor)
        GLES20.glUniform1f(uDitherAmpLoc, ditherAmp)
        GLES20.glUniform1f(uFadeAlphaLoc, fade)
        GLES20.glUniform1f(uVignetteLoc, vignette)
        GLES20.glUniform1f(uContrastLoc, contrast)

        val buf = quadBuffer ?: return
        buf.position(0)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, buf)
        GLES20.glEnableVertexAttribArray(aPosLoc)

        buf.position(2)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, buf)
        GLES20.glEnableVertexAttribArray(aTexLoc)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aTexLoc)
    }

    private fun refreshTelemetryPeriod(nowNs: Long) {
        val prev = lastTelemetry.get()
        if (nowNs - prev >= 250_000_000L && engineHandle > 0L) {
            lastTelemetry.set(nowNs)
            val snap = UkNativeEngine.getTelemetry(engineHandle)
            if (snap.size >= 5) {
                telemetrySnapshot = snap
            }
        }
    }

    private fun scheduleNextTickIfNeeded() {
        val handler = renderHandler ?: return
        if (destroyed.get() || !shouldRender || !(visible || isPreview)) return
        if (currentProfile.sourceType == SourceType.PRESET || (hasDecodedVideoFrame && firstVideoFrameWallNs > 0L && (System.nanoTime() - firstVideoFrameWallNs) < 250_000_000L)) {
            handler.removeCallbacks(frameTickRunnable)
            handler.postDelayed(frameTickRunnable, targetFrameIntervalMs.toLong().coerceIn(16L, 100L))
        }
    }

    private fun teardownOnThread() {
        runCatching { decoderSession?.stop() }
        decoderSession = null

        runCatching { decoderSurface?.release() }
        decoderSurface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null

        if (eglAvailable) {
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            val textures = intArrayOf(oesTexId, warmTexId).filter { it != 0 }.toIntArray()
            if (textures.isNotEmpty()) {
                GLES20.glDeleteTextures(textures.size, textures, 0)
            }
            oesTexId = 0
            warmTexId = 0

            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglConfig = null
        eglAvailable = false
    }

    private fun buildProgram(): Int {
        val vsSrc = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uOesMatrix;
            uniform vec2 uUvScale;
            uniform vec2 uUvOffset;
            varying vec2 vOrientedUv;
            varying vec2 vOesUv;
            varying vec2 vWarmUv;
            varying vec2 vScreenUv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vScreenUv = aTexCoord;
                vec2 mapped = aTexCoord * uUvScale + uUvOffset;
                vOrientedUv = mapped;
                vOesUv = (uOesMatrix * vec4(mapped, 0.0, 1.0)).xy;
                vWarmUv = vec2(mapped.x, 1.0 - mapped.y);
            }
        """.trimIndent()

        val fsSrc = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vOrientedUv;
            varying vec2 vOesUv;
            varying vec2 vWarmUv;
            varying vec2 vScreenUv;

            uniform samplerExternalOES uOesTex;
            uniform sampler2D uWarmTex;
            uniform int uUseOes;
            uniform vec2 uTexelStep;
            uniform float uSharpen;
            uniform float uDimFactor;
            uniform float uDitherAmp;
            uniform float uFadeAlpha;
            uniform float uVignette;
            uniform float uContrast;

            float hash12(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }

            void main() {
                if (vOrientedUv.x < 0.0 || vOrientedUv.x > 1.0 || vOrientedUv.y < 0.0 || vOrientedUv.y > 1.0) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }

                vec3 warmCol = texture2D(uWarmTex, clamp(vWarmUv, 0.0, 1.0)).rgb;
                vec3 col = warmCol;

                if (uUseOes == 1) {
                    vec3 c = texture2D(uOesTex, vOesUv).rgb;
                    if (uSharpen > 0.01) {
                        vec3 n = texture2D(uOesTex, vOesUv + vec2(0.0, uTexelStep.y)).rgb;
                        vec3 s = texture2D(uOesTex, vOesUv - vec2(0.0, uTexelStep.y)).rgb;
                        vec3 e = texture2D(uOesTex, vOesUv + vec2(uTexelStep.x, 0.0)).rgb;
                        vec3 w = texture2D(uOesTex, vOesUv - vec2(uTexelStep.x, 0.0)).rgb;
                        vec3 avg = 0.25 * (n + s + e + w);
                        c = clamp(c + (c - avg) * uSharpen, 0.0, 1.0);
                    }
                    col = mix(warmCol, c, uFadeAlpha);
                }

                col = clamp((col - 0.5) * uContrast + 0.5, 0.0, 1.0);

                vec2 centered = vScreenUv - 0.5;
                float vig = 1.0 - dot(centered, centered) * uVignette * 2.2;
                col *= clamp(vig, 0.78, 1.0);
                col *= uDimFactor;

                float dither = (hash12(gl_FragCoord.xy) - 0.5) * uDitherAmp;
                col = clamp(col + dither, 0.0, 1.0);

                gl_FragColor = vec4(col, 1.0);
            }
        """.trimIndent()

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
    }
}
