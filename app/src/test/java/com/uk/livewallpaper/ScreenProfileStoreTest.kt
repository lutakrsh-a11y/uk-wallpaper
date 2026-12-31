package com.uk.livewallpaper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.uk.livewallpaper.config.PowerProfile
import com.uk.livewallpaper.config.PresetId
import com.uk.livewallpaper.config.ScaleMode
import com.uk.livewallpaper.config.ScreenProfile
import com.uk.livewallpaper.config.ScreenProfileStore
import com.uk.livewallpaper.config.ScreenTarget
import com.uk.livewallpaper.config.SourceType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenProfileStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(ScreenProfileStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        listOf(
            "uk_wall.mp4",
            ScreenProfileStore.HOME_VIDEO_FILE,
            ScreenProfileStore.HOME_THUMB_FILE,
            ScreenProfileStore.LOCK_VIDEO_FILE,
            ScreenProfileStore.LOCK_THUMB_FILE
        ).forEach { name ->
            File(context.filesDir, name).delete()
        }
    }

    @Test
    fun homeAndLockProfilesAreStoredIndependently() {
        val store = ScreenProfileStore(context)

        val home = ScreenProfile(
            target = ScreenTarget.HOME,
            sourceType = SourceType.PRESET,
            presetId = PresetId.EMERALD_PULSE,
            videoFileName = ScreenProfileStore.HOME_VIDEO_FILE,
            thumbFileName = ScreenProfileStore.HOME_THUMB_FILE,
            scaleMode = ScaleMode.CENTER_CROP,
            powerProfile = PowerProfile.QUALITY,
            dimPercent = 15,
            videoWidth = 0,
            videoHeight = 0,
            videoFps = 0f,
            optimized = false,
            updatedAt = 1001L
        )
        val lock = ScreenProfile(
            target = ScreenTarget.LOCK,
            sourceType = SourceType.VIDEO,
            presetId = PresetId.SOLAR_PRISM,
            videoFileName = ScreenProfileStore.LOCK_VIDEO_FILE,
            thumbFileName = ScreenProfileStore.LOCK_THUMB_FILE,
            scaleMode = ScaleMode.FIT_LETTERBOX,
            powerProfile = PowerProfile.ECO,
            dimPercent = 85, // should clamp to 60
            videoWidth = 1080,
            videoHeight = 2400,
            videoFps = 30f,
            optimized = true,
            updatedAt = 2002L
        )

        store.saveProfile(home)
        store.saveProfile(lock)

        val loadedHome = store.getProfile(ScreenTarget.HOME)
        val loadedLock = store.getProfile(ScreenTarget.LOCK)

        assertEquals(SourceType.PRESET, loadedHome.sourceType)
        assertEquals(PresetId.EMERALD_PULSE, loadedHome.presetId)
        assertEquals(PowerProfile.QUALITY, loadedHome.powerProfile)
        assertEquals(ScaleMode.CENTER_CROP, loadedHome.scaleMode)
        assertEquals(15, loadedHome.dimPercent)

        assertEquals(SourceType.VIDEO, loadedLock.sourceType)
        assertEquals(PresetId.SOLAR_PRISM, loadedLock.presetId)
        assertEquals(PowerProfile.ECO, loadedLock.powerProfile)
        assertEquals(ScaleMode.FIT_LETTERBOX, loadedLock.scaleMode)
        assertEquals(60, loadedLock.dimPercent)
        assertEquals(1080, loadedLock.videoWidth)
        assertEquals(2400, loadedLock.videoHeight)
        assertEquals(30f, loadedLock.videoFps, 0.01f)
        assertTrue(loadedLock.optimized)
    }

    @Test
    fun linkScreensDefaultsToFalseAndControlsGetEffectiveProfile() {
        val store = ScreenProfileStore(context)
        assertFalse(store.isLinked())

        val home = store.getProfile(ScreenTarget.HOME).copy(
            sourceType = SourceType.PRESET,
            presetId = PresetId.EMERALD_PULSE,
            powerProfile = PowerProfile.QUALITY,
            updatedAt = 10L
        )
        val lock = store.getProfile(ScreenTarget.LOCK).copy(
            sourceType = SourceType.PRESET,
            presetId = PresetId.SOLAR_PRISM,
            powerProfile = PowerProfile.ECO,
            updatedAt = 20L
        )
        store.saveProfile(home)
        store.saveProfile(lock)

        assertEquals(PresetId.SOLAR_PRISM, store.getEffectiveProfile(ScreenTarget.LOCK).presetId)
        assertEquals(PowerProfile.ECO, store.getEffectiveProfile(ScreenTarget.LOCK).powerProfile)

        store.setLinked(true)
        assertTrue(store.isLinked())
        val effectiveLockWhenLinked = store.getEffectiveProfile(ScreenTarget.LOCK)
        assertEquals(PresetId.EMERALD_PULSE, effectiveLockWhenLinked.presetId)
        assertEquals(PowerProfile.QUALITY, effectiveLockWhenLinked.powerProfile)

        store.setLinked(false)
        assertFalse(store.isLinked())
        assertEquals(PresetId.SOLAR_PRISM, store.getEffectiveProfile(ScreenTarget.LOCK).presetId)
    }

    @Test
    fun migratesLegacyV11VideoAndCleansObsoletePrefs() {
        val legacyBytes = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val legacyFile = File(context.filesDir, "uk_wall.mp4")
        legacyFile.writeBytes(legacyBytes)

        val prefs = context.getSharedPreferences(ScreenProfileStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("muted", true)
            .putLong("updated", 1700000000000L)
            .commit()

        val store = ScreenProfileStore(context)

        assertFalse(legacyFile.exists())
        val migratedHomeFile = store.videoFile(ScreenTarget.HOME)
        assertTrue(migratedHomeFile.exists())
        assertArrayEquals(legacyBytes, migratedHomeFile.readBytes())

        val homeProfile = store.getProfile(ScreenTarget.HOME)
        assertEquals(SourceType.VIDEO, homeProfile.sourceType)
        assertEquals(ScreenProfileStore.HOME_VIDEO_FILE, homeProfile.videoFileName)
        assertEquals(1700000000000L, homeProfile.updatedAt)

        assertFalse(prefs.contains("muted"))
        assertFalse(prefs.contains("updated"))
        assertFalse(store.isLinked())
    }

    @Test
    fun brandingAndStringsAreStrictlyUkWithZeroForbiddenName() {
        assertEquals("Uk", context.getString(R.string.app_name))
        assertEquals("Uk Lock", context.getString(R.string.wallpaper_lock_label))

        val forbidden = Regex("utk" + "arsh", RegexOption.IGNORE_CASE)
        val stringResIds = listOf(
            R.string.app_name,
            R.string.app_subtitle,
            R.string.brand_logo_desc,
            R.string.wallpaper_desc,
            R.string.wallpaper_lock_label,
            R.string.wallpaper_lock_desc,
            R.string.oem_badge_default,
            R.string.tab_home,
            R.string.tab_lock,
            R.string.label_link_screens,
            R.string.label_presets,
            R.string.preset_aurora,
            R.string.preset_emerald,
            R.string.preset_solar,
            R.string.btn_pick_video,
            R.string.status_default,
            R.string.label_power_mode,
            R.string.label_scale_mode,
            R.string.label_dim_slider,
            R.string.telemetry_title,
            R.string.telemetry_default,
            R.string.btn_apply_live,
            R.string.btn_apply_lock_live,
            R.string.btn_apply_lock_frame
        )

        for (id in stringResIds) {
            val value = context.getString(id)
            assertFalse("Unexpected forbidden brand text in string $id: $value", forbidden.containsMatchIn(value))
        }
    }
}
