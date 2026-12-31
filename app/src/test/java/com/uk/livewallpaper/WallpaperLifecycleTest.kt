package com.uk.livewallpaper

import android.app.KeyguardManager
import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.os.Build
import android.service.wallpaper.WallpaperService
import android.view.Surface
import android.view.SurfaceHolder
import androidx.test.core.app.ApplicationProvider
import com.uk.livewallpaper.config.PowerProfile
import com.uk.livewallpaper.config.PresetId
import com.uk.livewallpaper.config.ScreenProfileStore
import com.uk.livewallpaper.config.ScreenTarget
import com.uk.livewallpaper.config.SourceType
import com.uk.livewallpaper.nativeengine.UkNativeEngine
import com.uk.livewallpaper.render.DecoderArbiter
import com.uk.livewallpaper.render.UkGlesRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Field

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WallpaperLifecycleTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(ScreenProfileStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun ukWallpaperServiceSwitchesBetweenHomeAndLockViaKeyguardManager() {
        val store = ScreenProfileStore(context)
        store.saveProfile(
            store.getProfile(ScreenTarget.HOME).copy(
                sourceType = SourceType.PRESET,
                presetId = PresetId.OBSIDIAN_AURORA,
                powerProfile = PowerProfile.QUALITY,
                updatedAt = 100L
            )
        )
        store.saveProfile(
            store.getProfile(ScreenTarget.LOCK).copy(
                sourceType = SourceType.PRESET,
                presetId = PresetId.EMERALD_PULSE,
                powerProfile = PowerProfile.ECO,
                updatedAt = 200L
            )
        )
        store.setLinked(false)

        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(km).setIsKeyguardLocked(false)

        val controller = Robolectric.buildService(UkWallpaperService::class.java).create()
        val service = controller.get()
        val engine = service.onCreateEngine() as UkWallpaperService.UkEngine
        val holder = RecordingSurfaceHolder(width = 1080, height = 2400)

        val combinedFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
        } else {
            0
        }
        attachEngineState(engine, holder, isPreview = false, wallpaperFlags = combinedFlags)

        try {
            engine.onCreate(holder)
            engine.onSurfaceCreated(holder)
            engine.onSurfaceChanged(holder, PixelFormat.RGBA_8888, 1080, 2400)
            engine.onVisibilityChanged(true)

            assertTrue("Expected setFixedSize for HOME profile", holder.fixedSizes.isNotEmpty())
            val homeSize = holder.fixedSizes.last()

            // Simulate locking the device and screen turning on -> should switch to LOCK (Eco) profile
            shadowOf(km).setIsKeyguardLocked(true)
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON).setPackage(context.packageName))
            engine.onVisibilityChanged(true)

            val lockSize = holder.fixedSizes.last()
            assertTrue(
                "Expected LOCK Eco size (${lockSize.first}x${lockSize.second}) < HOME Quality size (${homeSize.first}x${homeSize.second})",
                lockSize.first * lockSize.second < homeSize.first * homeSize.second
            )

            // Unlock -> returns to HOME Quality profile
            shadowOf(km).setIsKeyguardLocked(false)
            engine.onVisibilityChanged(true)
            val unlockedSize = holder.fixedSizes.last()
            assertEquals(homeSize, unlockedSize)
        } finally {
            engine.onSurfaceDestroyed(holder)
            engine.onDestroy()
            holder.release()
            controller.destroy()
        }
    }

    @Test
    fun ukLockWallpaperServiceDefaultsToLockProfile() {
        val store = ScreenProfileStore(context)
        store.saveProfile(
            store.getProfile(ScreenTarget.HOME).copy(
                powerProfile = PowerProfile.QUALITY,
                updatedAt = 100L
            )
        )
        store.saveProfile(
            store.getProfile(ScreenTarget.LOCK).copy(
                powerProfile = PowerProfile.ECO,
                updatedAt = 200L
            )
        )

        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(km).setIsKeyguardLocked(false)

        val controller = Robolectric.buildService(UkLockWallpaperService::class.java).create()
        val service = controller.get()
        val engine = service.onCreateEngine() as UkWallpaperService.UkEngine
        val holder = RecordingSurfaceHolder(width = 1080, height = 2400)

        val lockFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            WallpaperManager.FLAG_LOCK
        } else {
            0
        }
        attachEngineState(engine, holder, isPreview = false, wallpaperFlags = lockFlag)

        try {
            engine.onCreate(holder)
            engine.onSurfaceCreated(holder)
            engine.onVisibilityChanged(true)

            assertTrue(holder.fixedSizes.isNotEmpty())
            val lockSize = holder.fixedSizes.last()
            // Eco profile on 1080x2400 scales surface down well below full 1080x2400
            assertTrue(lockSize.first < 1080)
            assertTrue(lockSize.second < 2400)
        } finally {
            engine.onSurfaceDestroyed(holder)
            engine.onDestroy()
            holder.release()
            controller.destroy()
        }
    }

    @Test
    fun nonVisibleThrottlesDecodeAndRenderToZeroAndRedrawIsBounded() {
        // Verify native/engine lifecycle directive immediately stops decode & render when hidden
        val handle = UkNativeEngine.createEngine(2, 1080, 2400)
        try {
            val activeDir = UkNativeEngine.updateLifecycle(
                handle = handle,
                visible = true,
                isPreview = false,
                isKeyguardLocked = false,
                batterySaver = false,
                thermalLevel = 0,
                powerCode = PowerProfile.BALANCED.code,
                screenTargetCode = ScreenTarget.HOME.code,
                timestampNs = 1_000_000_000L
            )
            assertEquals(1, activeDir[1]) // shouldDecode
            assertEquals(1, activeDir[2]) // shouldRender

            val hiddenDir = UkNativeEngine.updateLifecycle(
                handle = handle,
                visible = false,
                isPreview = false,
                isKeyguardLocked = false,
                batterySaver = false,
                thermalLevel = 0,
                powerCode = PowerProfile.BALANCED.code,
                screenTargetCode = ScreenTarget.HOME.code,
                timestampNs = 2_000_000_000L
            )
            assertEquals(5, hiddenDir[0]) // SleepingNonVisible
            assertEquals(0, hiddenDir[1]) // shouldDecode == false
            assertEquals(0, hiddenDir[2]) // shouldRender == false
            assertFalse(UkNativeEngine.shouldSubmitFrame(handle, 100L, 2_016_000_000L, true, true))
        } finally {
            UkNativeEngine.destroyEngine(handle)
        }

        // Verify service engine onVisibilityChanged(false) and onSurfaceRedrawNeeded complete without hanging
        val controller = Robolectric.buildService(UkWallpaperService::class.java).create()
        val service = controller.get()
        val engine = service.onCreateEngine() as UkWallpaperService.UkEngine
        val holder = RecordingSurfaceHolder(width = 1080, height = 2400)
        attachEngineState(engine, holder, isPreview = true, wallpaperFlags = 0)

        try {
            engine.onCreate(holder)
            engine.onSurfaceCreated(holder)
            engine.onVisibilityChanged(true)

            val startNs = System.nanoTime()
            engine.onSurfaceRedrawNeeded(holder)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("onSurfaceRedrawNeeded took too long: ${elapsedMs}ms", elapsedMs < 1500L)

            engine.onVisibilityChanged(false)

            // Also verify UkGlesRenderer bounded requestRedrawSync + setVisibility(false)
            val renderer = UkGlesRenderer(context, "test_lifecycle_renderer", DecoderArbiter.Priority.IN_APP_PREVIEW)
            renderer.start()
            renderer.setSurface(holder.surface, 1080, 2400)
            renderer.setVisibility(false, isPreview = false, isKeyguardLocked = false, batterySaver = false, thermalLevel = 0)
            val rStartNs = System.nanoTime()
            renderer.requestRedrawSync(200L)
            val rElapsedMs = (System.nanoTime() - rStartNs) / 1_000_000L
            assertTrue("renderer.requestRedrawSync took too long: ${rElapsedMs}ms", rElapsedMs < 1500L)
            renderer.destroy()
        } finally {
            engine.onSurfaceDestroyed(holder)
            engine.onDestroy()
            holder.release()
            controller.destroy()
        }
    }

    @Test
    fun decoderArbiterPreemptsStrictlyByPriority() {
        val activeYields = mutableListOf<String>()
        val inAppYields = mutableListOf<String>()
        val sysYields = mutableListOf<String>()

        val activeListener = object : DecoderArbiter.Listener {
            override fun onYieldDecoder() {
                activeYields.add("yielded")
            }
        }
        val inAppListener = object : DecoderArbiter.Listener {
            override fun onYieldDecoder() {
                inAppYields.add("yielded")
            }
        }
        val sysListener = object : DecoderArbiter.Listener {
            override fun onYieldDecoder() {
                sysYields.add("yielded")
            }
        }

        try {
            assertTrue(
                DecoderArbiter.acquire("active_wall", DecoderArbiter.Priority.ACTIVE_WALLPAPER, activeListener)
            )
            assertEquals(DecoderArbiter.Priority.ACTIVE_WALLPAPER, DecoderArbiter.currentOwnerPriority())

            // IN_APP_PREVIEW preempts ACTIVE_WALLPAPER
            assertTrue(
                DecoderArbiter.acquire("in_app", DecoderArbiter.Priority.IN_APP_PREVIEW, inAppListener)
            )
            assertEquals(1, activeYields.size)
            assertEquals(DecoderArbiter.Priority.IN_APP_PREVIEW, DecoderArbiter.currentOwnerPriority())

            // SYSTEM_PREVIEW preempts IN_APP_PREVIEW
            assertTrue(
                DecoderArbiter.acquire("sys_preview", DecoderArbiter.Priority.SYSTEM_PREVIEW, sysListener)
            )
            assertEquals(1, inAppYields.size)
            assertEquals(DecoderArbiter.Priority.SYSTEM_PREVIEW, DecoderArbiter.currentOwnerPriority())

            // Lower priority cannot preempt SYSTEM_PREVIEW
            assertFalse(
                DecoderArbiter.acquire("active_wall", DecoderArbiter.Priority.ACTIVE_WALLPAPER, activeListener)
            )
            assertFalse(
                DecoderArbiter.acquire("in_app", DecoderArbiter.Priority.IN_APP_PREVIEW, inAppListener)
            )
            assertTrue(sysYields.isEmpty())

            // After SYSTEM_PREVIEW releases, ACTIVE_WALLPAPER can acquire again
            DecoderArbiter.release("sys_preview")
            assertTrue(
                DecoderArbiter.acquire("active_wall", DecoderArbiter.Priority.ACTIVE_WALLPAPER, activeListener)
            )
            assertEquals(DecoderArbiter.Priority.ACTIVE_WALLPAPER, DecoderArbiter.currentOwnerPriority())
        } finally {
            DecoderArbiter.release("active_wall")
            DecoderArbiter.release("in_app")
            DecoderArbiter.release("sys_preview")
        }
    }

    private fun attachEngineState(
        engine: WallpaperService.Engine,
        holder: SurfaceHolder,
        isPreview: Boolean,
        wallpaperFlags: Int
    ) {
        val engineClass = WallpaperService.Engine::class.java
        runCatching {
            val holderField = engineClass.getDeclaredField("mSurfaceHolder")
            holderField.isAccessible = true
            holderField.set(engine, holder)
        }

        val wrapperField = engineClass.getDeclaredField("mIWallpaperEngine")
        wrapperField.isAccessible = true
        if (wrapperField.get(engine) == null) {
            val wrapperClass = Class.forName("android.service.wallpaper.WallpaperService\$IWallpaperEngineWrapper")
            val wrapper = allocateUnsafe(wrapperClass)
            setFieldIfExists(wrapperClass, wrapper, "mIsPreview", isPreview)
            setFieldIfExists(wrapperClass, wrapper, "mWallpaperFlags", wallpaperFlags)
            setFieldIfExists(wrapperClass, wrapper, "mEngine", engine)
            wrapperField.set(engine, wrapper)
        }
    }

    private fun allocateUnsafe(clazz: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe: Field = unsafeClass.getDeclaredField("theUnsafe")
        theUnsafe.isAccessible = true
        val unsafe = theUnsafe.get(null)
        val allocateMethod = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateMethod.invoke(unsafe, clazz)!!
    }

    private fun setFieldIfExists(clazz: Class<*>, target: Any, name: String, value: Any?) {
        runCatching {
            val f = clazz.getDeclaredField(name)
            f.isAccessible = true
            f.set(target, value)
        }
    }

    private class RecordingSurfaceHolder(
        private var width: Int,
        private var height: Int
    ) : SurfaceHolder {
        private val surfaceTexture = SurfaceTexture(1)
        private val backingSurface = Surface(surfaceTexture)
        val fixedSizes = mutableListOf<Pair<Int, Int>>()

        override fun addCallback(callback: SurfaceHolder.Callback) {}
        override fun removeCallback(callback: SurfaceHolder.Callback) {}
        override fun isCreating(): Boolean = false
        override fun setType(type: Int) {}
        override fun setFixedSize(width: Int, height: Int) {
            this.width = width
            this.height = height
            fixedSizes.add(width to height)
        }
        override fun setSizeFromLayout() {}
        override fun setFormat(format: Int) {}
        override fun setKeepScreenOn(screenOn: Boolean) {}
        override fun lockCanvas(): Canvas? = null
        override fun lockCanvas(dirty: Rect?): Canvas? = null
        override fun unlockCanvasAndPost(canvas: Canvas?) {}
        override fun getSurfaceFrame(): Rect = Rect(0, 0, width, height)
        override fun getSurface(): Surface = backingSurface

        fun release() {
            runCatching { backingSurface.release() }
            runCatching { surfaceTexture.release() }
        }
    }
}
