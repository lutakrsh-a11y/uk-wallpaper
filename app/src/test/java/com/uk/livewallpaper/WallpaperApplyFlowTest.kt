package com.uk.livewallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Looper
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.uk.livewallpaper.config.PresetId
import com.uk.livewallpaper.config.ScreenProfileStore
import com.uk.livewallpaper.config.ScreenTarget
import com.uk.livewallpaper.config.SourceType
import com.uk.livewallpaper.oem.WallpaperApplyHelper
import com.uk.livewallpaper.render.DecoderArbiter
import com.uk.livewallpaper.ui.PreviewSurfaceView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.FileOutputStream
import kotlin.math.max

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WallpaperApplyFlowTest {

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
    fun mainActivityHomeLockTabsPresetSwitchingAndReleaseForPicker() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        try {
            val btnTabHome = activity.findViewById<MaterialButton>(R.id.btn_tab_home)
            val btnTabLock = activity.findViewById<MaterialButton>(R.id.btn_tab_lock)
            val btnPresetEmerald = activity.findViewById<MaterialButton>(R.id.btn_preset_emerald)
            val btnPresetSolar = activity.findViewById<MaterialButton>(R.id.btn_preset_solar)
            val switchLink = activity.findViewById<MaterialSwitch>(R.id.switch_link_screens)
            val statusText = activity.findViewById<TextView>(R.id.status_text)
            val previewSurface = activity.findViewById<PreviewSurfaceView>(R.id.preview_surface)
            val btnApplyPrimary = activity.findViewById<MaterialButton>(R.id.btn_apply_primary)

            assertTrue(btnTabHome.isChecked)
            assertFalse(switchLink.isChecked)

            // Switch HOME preset to Solar Prism
            btnPresetSolar.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            // Switch to LOCK tab and pick Emerald Pulse
            btnTabLock.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(btnTabLock.isChecked)
            assertTrue(statusText.text.toString().contains("Lock Screen"))

            btnPresetEmerald.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val store = ScreenProfileStore(context)
            assertEquals(PresetId.SOLAR_PRISM, store.getProfile(ScreenTarget.HOME).presetId)
            assertEquals(PresetId.EMERALD_PULSE, store.getProfile(ScreenTarget.LOCK).presetId)

            // Simulate active in-app preview decoder ownership, then verify releaseForPicker() frees it
            assertTrue(
                DecoderArbiter.acquire(
                    "in_app_preview",
                    DecoderArbiter.Priority.IN_APP_PREVIEW,
                    object : DecoderArbiter.Listener {
                        override fun onYieldDecoder() {}
                    }
                )
            )
            previewSurface.releaseForPicker()
            assertNull(DecoderArbiter.currentOwnerPriority())

            // Clicking Apply Live Wallpaper launches live wallpaper intent
            btnApplyPrimary.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val launched = shadowOf(activity).nextStartedActivity
            assertNotNull(launched)
            assertEquals(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER, launched.action)
            @Suppress("DEPRECATION")
            val comp = launched.getParcelableExtra<ComponentName>(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT)
            assertEquals(ComponentName(activity, UkWallpaperService::class.java), comp)
        } finally {
            DecoderArbiter.release("in_app_preview")
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun detectOemGuidanceCoversHyperOsOxygenOsColorOsAndGeneric() {
        val hyper = WallpaperApplyHelper.detectOemGuidance("Redmi", 36)
        assertEquals(WallpaperApplyHelper.OEM_HYPER_OS, hyper.oemCode)
        assertEquals("HyperOS", hyper.oemName)
        assertTrue(hyper.badgeText.contains("Android 16"))
        assertTrue(hyper.badgeText.contains("2560"))

        val oxygen = WallpaperApplyHelper.detectOemGuidance("OnePlus", 35)
        assertEquals(WallpaperApplyHelper.OEM_OXYGEN_OS, oxygen.oemCode)
        assertEquals("OxygenOS", oxygen.oemName)
        assertTrue(oxygen.badgeText.contains("Android 15"))

        val color = WallpaperApplyHelper.detectOemGuidance("OPPO", 34)
        assertEquals(WallpaperApplyHelper.OEM_COLOR_OS, color.oemCode)
        assertEquals("ColorOS", color.oemName)
        assertTrue(color.badgeText.contains("Android 14"))

        val generic = WallpaperApplyHelper.detectOemGuidance("Google", 35)
        assertEquals(WallpaperApplyHelper.OEM_GENERIC, generic.oemCode)
        assertEquals("Android", generic.oemName)
    }

    @Test
    fun buildLiveWallpaperIntentTargetsServiceAndFallsBackToChooser() {
        val intentHome = WallpaperApplyHelper.buildLiveWallpaperIntent(context, UkWallpaperService::class.java)
        assertEquals(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER, intentHome.action)
        @Suppress("DEPRECATION")
        val homeComp = intentHome.getParcelableExtra<ComponentName>(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT)
        assertEquals(ComponentName(context, UkWallpaperService::class.java), homeComp)

        // When only ACTION_LIVE_WALLPAPER_CHOOSER is registered in PackageManager, helper selects chooser
        val pm = shadowOf(context.packageManager)
        val chooserComp = ComponentName("com.android.wallpaper.livepicker", "com.android.wallpaper.livepicker.LiveWallpaperActivity")
        pm.addActivityIfNotPresent(chooserComp)
        pm.addIntentFilterForActivity(
            chooserComp,
            IntentFilter(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
            }
        )

        val fallbackIntent = WallpaperApplyHelper.buildLiveWallpaperIntent(context, UkLockWallpaperService::class.java)
        assertEquals(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER, fallbackIntent.action)
    }

    @Test
    fun applyStaticScreenLockSetsFlagLockAndCapsBitmapTo2560Px() {
        val store = ScreenProfileStore(context)
        val lockThumb = store.thumbFile(ScreenTarget.LOCK)
        val oversized = Bitmap.createBitmap(3200, 4000, Bitmap.Config.ARGB_8888)
        FileOutputStream(lockThumb).use { out ->
            oversized.compress(Bitmap.CompressFormat.PNG, 90, out)
        }
        oversized.recycle()

        store.saveProfile(
            store.getProfile(ScreenTarget.LOCK).copy(
                sourceType = SourceType.VIDEO,
                thumbFileName = ScreenProfileStore.LOCK_THUMB_FILE,
                dimPercent = 20,
                updatedAt = 5000L
            )
        )

        val result = WallpaperApplyHelper.applyStaticScreen(context, ScreenTarget.LOCK, store)
        assertTrue("Expected applyStaticScreen(LOCK) to succeed", result.isSuccess)

        val wm = WallpaperManager.getInstance(context)
        val shadowWm = shadowOf(wm)
        val lockBitmap = shadowWm.getBitmap(WallpaperManager.FLAG_LOCK)
        assertNotNull("Expected FLAG_LOCK bitmap to be set", lockBitmap)
        val longest = max(lockBitmap!!.width, lockBitmap.height)
        assertTrue("Expected capped bitmap <= 2560px, got ${lockBitmap.width}x${lockBitmap.height}", longest <= 2560)
        assertNull("Expected FLAG_SYSTEM bitmap to remain unset", shadowWm.getBitmap(WallpaperManager.FLAG_SYSTEM))
    }
}
