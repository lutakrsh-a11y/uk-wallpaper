package com.uk.livewallpaper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.uk.livewallpaper.config.PowerProfile
import com.uk.livewallpaper.config.ScaleMode
import com.uk.livewallpaper.media.MediaPreflight
import com.uk.livewallpaper.nativeengine.UkNativeEngine
import com.uk.livewallpaper.oem.WallpaperApplyHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OemCompatibilityPlannerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (System.getenv("CI") == "true" || System.getProperty("uk.expect.native") == "true") {
            assertTrue("Expected host libuk_engine.so to be loaded", UkNativeEngine.isNativeLoaded)
        }
    }

    @Test
    fun redmiPadProHyperOs3PortraitAndSwappedCapabilities() {
        // Without swap support, 1600x2560 portrait video exceeds 3840x2160 height bound -> needsTranscode = true, mod-16 safe
        val withoutSwap = UkNativeEngine.planMediaProfile(
            videoW = 1600,
            videoH = 2560,
            rotationDeg = 0,
            videoFps = 30f,
            videoBitrate = 12_000_000,
            decMaxW = 3840,
            decMaxH = 2160,
            decMaxFps = 60f,
            decSupportsSwapped = false,
            decWAlign = 2,
            decHAlign = 2,
            encMaxW = 1920,
            encMaxH = 1080,
            encMaxFps = 30f,
            encWAlign = 16,
            encHAlign = 16,
            isHdrOrUnsupported = false,
            displayW = 1600,
            displayH = 2560,
            oemCode = WallpaperApplyHelper.OEM_HYPER_OS,
            powerCode = PowerProfile.BALANCED.code,
            scaleCode = ScaleMode.SMART_FILL.code
        )
        assertEquals(1f, withoutSwap[0], 0.01f)
        val decWNoSwap = withoutSwap[1].toInt()
        val decHNoSwap = withoutSwap[2].toInt()
        assertEquals(0, decWNoSwap % 16)
        assertEquals(0, decHNoSwap % 16)
        assertTrue(decWNoSwap <= 1920)
        assertTrue(decHNoSwap <= 1080)

        // With swap support enabled, coded 1600x2560 fits 2160x3840 directly under Quality
        val withSwap = UkNativeEngine.planMediaProfile(
            videoW = 1600,
            videoH = 2560,
            rotationDeg = 0,
            videoFps = 30f,
            videoBitrate = 12_000_000,
            decMaxW = 3840,
            decMaxH = 2160,
            decMaxFps = 60f,
            decSupportsSwapped = true,
            decWAlign = 2,
            decHAlign = 2,
            encMaxW = 1920,
            encMaxH = 1080,
            encMaxFps = 30f,
            encWAlign = 16,
            encHAlign = 16,
            isHdrOrUnsupported = false,
            displayW = 1600,
            displayH = 2560,
            oemCode = WallpaperApplyHelper.OEM_HYPER_OS,
            powerCode = PowerProfile.QUALITY.code,
            scaleCode = ScaleMode.SMART_FILL.code
        )
        assertEquals(0f, withSwap[0], 0.01f)
        assertEquals(1600, withSwap[1].toInt())
        assertEquals(2560, withSwap[2].toInt())
        assertEquals(1600, withSwap[3].toInt())
        assertEquals(2560, withSwap[4].toInt())
    }

    @Test
    fun redmiPadPro4k60OversizedVideoClampingAndTranscode() {
        // 4K60 against a 1080p30/4K30 decoder cap OR >4K (4096x2160) forces transcode + mod-16 clamp
        val clamped = UkNativeEngine.planMediaProfile(
            videoW = 3840,
            videoH = 2160,
            rotationDeg = 0,
            videoFps = 60f,
            videoBitrate = 45_000_000,
            decMaxW = 1920,
            decMaxH = 1080,
            decMaxFps = 30f,
            decSupportsSwapped = true,
            decWAlign = 2,
            decHAlign = 2,
            encMaxW = 1920,
            encMaxH = 1080,
            encMaxFps = 30f,
            encWAlign = 16,
            encHAlign = 16,
            isHdrOrUnsupported = false,
            displayW = 1600,
            displayH = 2560,
            oemCode = WallpaperApplyHelper.OEM_HYPER_OS,
            powerCode = PowerProfile.BALANCED.code,
            scaleCode = ScaleMode.SMART_FILL.code
        )
        assertEquals(1f, clamped[0], 0.01f)
        assertTrue(clamped[1].toInt() <= 1920)
        assertTrue(clamped[2].toInt() <= 1080)
        assertEquals(0, clamped[1].toInt() % 16)
        assertEquals(0, clamped[2].toInt() % 16)
        assertTrue(clamped[5] <= 30f)

        val preflightPlan = MediaPreflight.planForFile(
            context = context,
            file = null,
            videoW = 4096,
            videoH = 2304,
            videoFps = 60f,
            displayW = 1600,
            displayH = 2560,
            oemCode = WallpaperApplyHelper.OEM_HYPER_OS,
            powerProfile = PowerProfile.BALANCED,
            scaleMode = ScaleMode.SMART_FILL
        )
        assertTrue(preflightPlan.needsTranscode)
        assertTrue(preflightPlan.decodeW * preflightPlan.decodeH <= 3840 * 2160)
        assertTrue(preflightPlan.renderSurfaceW <= 1600)
        assertTrue(preflightPlan.renderSurfaceH <= 2560)
        assertTrue(preflightPlan.targetFps <= 30f)
    }

    @Test
    fun onePlusNordCe3LiteOxygenOs15PlanningAndRotation() {
        val plan = MediaPreflight.planForFile(
            context = context,
            file = null,
            videoW = 1080,
            videoH = 1920,
            videoFps = 30f,
            displayW = 1080,
            displayH = 2400,
            oemCode = WallpaperApplyHelper.OEM_OXYGEN_OS,
            powerProfile = PowerProfile.BALANCED,
            scaleMode = ScaleMode.SMART_FILL
        )
        assertTrue(plan.renderSurfaceW in 64..1080)
        assertTrue(plan.renderSurfaceH in 64..2400)
        assertEquals(0, plan.renderSurfaceW % 2)
        assertEquals(0, plan.renderSurfaceH % 2)
        assertEquals(30f, plan.targetFps, 0.1f)
        assertTrue(plan.gpuSavingsPct > 0)

        // Coded landscape 1920x1080 rotated 90 deg -> oriented 1080x1920 on 1080x2400
        val rotated = UkNativeEngine.planMediaProfile(
            videoW = 1920,
            videoH = 1080,
            rotationDeg = 90,
            videoFps = 30f,
            videoBitrate = 8_000_000,
            decMaxW = 1920,
            decMaxH = 1080,
            decMaxFps = 60f,
            decSupportsSwapped = false,
            decWAlign = 2,
            decHAlign = 2,
            encMaxW = 1920,
            encMaxH = 1080,
            encMaxFps = 30f,
            encWAlign = 16,
            encHAlign = 16,
            isHdrOrUnsupported = false,
            displayW = 1080,
            displayH = 2400,
            oemCode = WallpaperApplyHelper.OEM_OXYGEN_OS,
            powerCode = PowerProfile.BALANCED.code,
            scaleCode = ScaleMode.CENTER_CROP.code
        )
        assertEquals(0f, rotated[0], 0.01f)
        assertEquals(1f, rotated[8], 0.001f)
        assertTrue(rotated[7] < 1f)
    }

    @Test
    fun oppoA57ColorOs14CapsAndPacing() {
        val plan = MediaPreflight.planForFile(
            context = context,
            file = null,
            videoW = 1080,
            videoH = 1920,
            videoFps = 60f,
            displayW = 720,
            displayH = 1612,
            oemCode = WallpaperApplyHelper.OEM_COLOR_OS,
            powerProfile = PowerProfile.BALANCED,
            scaleMode = ScaleMode.SMART_FILL
        )
        assertTrue(plan.renderSurfaceW <= 720)
        assertTrue(plan.renderSurfaceH <= 1612)
        assertTrue(plan.targetFps <= 30f)

        val engine = UkNativeEngine.createEngine(WallpaperApplyHelper.OEM_COLOR_OS, 720, 1612)
        try {
            val directive = UkNativeEngine.updateLifecycle(
                handle = engine,
                visible = true,
                isPreview = false,
                isKeyguardLocked = false,
                batterySaver = false,
                thermalLevel = 0,
                powerCode = PowerProfile.QUALITY.code,
                screenTargetCode = 0,
                timestampNs = 1_000_000_000L
            )
            // ColorOS non-preview caps at <= 30fps (~33ms interval) when native engine is active
            assertEquals(1, directive[1])
            assertEquals(1, directive[2])
            assertTrue(directive[3] >= 16)
            if (UkNativeEngine.isNativeLoaded) {
                assertTrue(directive[3] >= 33)
            }
        } finally {
            UkNativeEngine.destroyEngine(engine)
        }
    }

    @Test
    fun powerProfileScalesFpsSurfaceAndSavingsMonotonically() {
        fun planFor(power: PowerProfile) = UkNativeEngine.planMediaProfile(
            videoW = 1080,
            videoH = 1920,
            rotationDeg = 0,
            videoFps = 60f,
            videoBitrate = 10_000_000,
            decMaxW = 3840,
            decMaxH = 2160,
            decMaxFps = 60f,
            decSupportsSwapped = true,
            decWAlign = 2,
            decHAlign = 2,
            encMaxW = 1920,
            encMaxH = 1080,
            encMaxFps = 30f,
            encWAlign = 16,
            encHAlign = 16,
            isHdrOrUnsupported = false,
            displayW = 1080,
            displayH = 2400,
            oemCode = WallpaperApplyHelper.OEM_OXYGEN_OS,
            powerCode = power.code,
            scaleCode = ScaleMode.CENTER_CROP.code
        )

        val quality = planFor(PowerProfile.QUALITY)
        val balanced = planFor(PowerProfile.BALANCED)
        val eco = planFor(PowerProfile.ECO)

        assertEquals(60f, quality[5], 0.1f)
        assertEquals(30f, balanced[5], 0.1f)
        assertEquals(24f, eco[5], 0.1f)

        val qPixels = quality[3].toLong() * quality[4].toLong()
        val bPixels = balanced[3].toLong() * balanced[4].toLong()
        val ePixels = eco[3].toLong() * eco[4].toLong()

        assertTrue(qPixels > bPixels)
        assertTrue(bPixels > ePixels)
        assertTrue(eco[11] > balanced[11])
        assertTrue(balanced[11] >= quality[11])
    }

    @Test
    fun scaleModeUvBoundsForSmartFillCenterCropAndFitLetterbox() {
        fun planScale(mode: ScaleMode) = UkNativeEngine.planMediaProfile(
            videoW = 1920,
            videoH = 1080,
            rotationDeg = 0,
            videoFps = 30f,
            videoBitrate = 8_000_000,
            decMaxW = 3840,
            decMaxH = 2160,
            decMaxFps = 60f,
            decSupportsSwapped = true,
            decWAlign = 2,
            decHAlign = 2,
            encMaxW = 1920,
            encMaxH = 1080,
            encMaxFps = 30f,
            encWAlign = 16,
            encHAlign = 16,
            isHdrOrUnsupported = false,
            displayW = 1080,
            displayH = 2400,
            oemCode = WallpaperApplyHelper.OEM_OXYGEN_OS,
            powerCode = PowerProfile.BALANCED.code,
            scaleCode = mode.code
        )

        val smart = planScale(ScaleMode.SMART_FILL)
        val crop = planScale(ScaleMode.CENTER_CROP)
        val fit = planScale(ScaleMode.FIT_LETTERBOX)

        // CenterCrop: 16:9 on 9:20 crops X (<0.5), keeps Y == 1.0
        assertEquals(1.0f, crop[8], 0.001f)
        assertTrue(crop[7] in 0.2f..0.4f)
        assertEquals((1f - crop[7]) * 0.5f, crop[9], 0.001f)
        assertEquals(0f, crop[10], 0.001f)

        // FitLetterbox: keeps X == 1.0, scales Y > 1.0 for letterbox bounds
        assertEquals(1.0f, fit[7], 0.001f)
        assertTrue(fit[8] > 2.0f)
        assertEquals(0f, fit[9], 0.001f)
        assertEquals((1f - fit[8]) * 0.5f, fit[10], 0.001f)

        // SmartFill relaxes extreme mismatch without breaking aspect ratio
        if (UkNativeEngine.isNativeLoaded) {
            assertTrue(smart[7] > crop[7])
            assertTrue(smart[7] <= fit[7])
            assertTrue(abs((smart[7] / smart[8]) - (crop[7] / crop[8])) < 0.02f)
        }
        assertFalse(smart[7].isNaN() || smart[8].isNaN())
    }
}
