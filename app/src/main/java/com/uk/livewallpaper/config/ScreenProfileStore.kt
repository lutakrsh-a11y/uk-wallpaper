package com.uk.livewallpaper.config

import android.content.Context
import android.content.SharedPreferences
import java.io.File

enum class ScreenTarget(val code: Int) {
    HOME(0),
    LOCK(1)
}

enum class SourceType {
    PRESET,
    VIDEO
}

enum class PresetId(val code: Int, val label: String) {
    OBSIDIAN_AURORA(0, "Obsidian Aurora"),
    EMERALD_PULSE(1, "Emerald Pulse"),
    SOLAR_PRISM(2, "Solar Prism");

    companion object {
        fun fromCode(code: Int): PresetId =
            entries.firstOrNull { it.code == code } ?: OBSIDIAN_AURORA
    }
}

enum class PowerProfile(val code: Int) {
    QUALITY(0),
    BALANCED(1),
    ECO(2);

    companion object {
        fun fromCode(code: Int): PowerProfile =
            entries.firstOrNull { it.code == code } ?: BALANCED
    }
}

enum class ScaleMode(val code: Int) {
    SMART_FILL(0),
    CENTER_CROP(1),
    FIT_LETTERBOX(2);

    companion object {
        fun fromCode(code: Int): ScaleMode =
            entries.firstOrNull { it.code == code } ?: SMART_FILL
    }
}

data class ScreenProfile(
    val target: ScreenTarget,
    val sourceType: SourceType,
    val presetId: PresetId,
    val videoFileName: String,
    val thumbFileName: String,
    val scaleMode: ScaleMode,
    val powerProfile: PowerProfile,
    val dimPercent: Int,
    val videoWidth: Int,
    val videoHeight: Int,
    val videoFps: Float,
    val optimized: Boolean,
    val updatedAt: Long
)

class ScreenProfileStore(private val context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyIfNeeded()
    }

    fun videoFile(target: ScreenTarget): File =
        File(context.filesDir, defaultVideoFileName(target))

    fun thumbFile(target: ScreenTarget): File =
        File(context.filesDir, defaultThumbFileName(target))

    fun isLinked(): Boolean = prefs.getBoolean(KEY_LINK_SCREENS, false)

    fun setLinked(linked: Boolean) {
        prefs.edit()
            .putBoolean(KEY_LINK_SCREENS, linked)
            .apply()
    }

    fun getEffectiveProfile(target: ScreenTarget): ScreenProfile {
        val resolvedTarget = if (target == ScreenTarget.LOCK && isLinked()) {
            ScreenTarget.HOME
        } else {
            target
        }
        return getProfile(resolvedTarget)
    }

    fun getProfile(target: ScreenTarget): ScreenProfile {
        val prefix = keyPrefix(target)
        val defaultVideo = defaultVideoFileName(target)
        val defaultThumb = defaultThumbFileName(target)

        val sourceRaw = prefs.getString("${prefix}_source_type", SourceType.PRESET.name)
        val sourceType = runCatching { SourceType.valueOf(sourceRaw ?: SourceType.PRESET.name) }
            .getOrDefault(SourceType.PRESET)

        val presetCode = prefs.getInt("${prefix}_preset_id", PresetId.OBSIDIAN_AURORA.code)
        val presetId = PresetId.fromCode(presetCode)

        val videoFileName = prefs.getString("${prefix}_video_file", defaultVideo) ?: defaultVideo
        val thumbFileName = prefs.getString("${prefix}_thumb_file", defaultThumb) ?: defaultThumb

        val scaleMode = ScaleMode.fromCode(prefs.getInt("${prefix}_scale_mode", ScaleMode.SMART_FILL.code))
        val powerProfile = PowerProfile.fromCode(prefs.getInt("${prefix}_power_profile", PowerProfile.BALANCED.code))
        val dimPercent = prefs.getInt("${prefix}_dim_percent", 0).coerceIn(0, 60)
        val videoWidth = prefs.getInt("${prefix}_video_width", 0).coerceAtLeast(0)
        val videoHeight = prefs.getInt("${prefix}_video_height", 0).coerceAtLeast(0)
        val videoFps = prefs.getFloat("${prefix}_video_fps", 0f).coerceAtLeast(0f)
        val optimized = prefs.getBoolean("${prefix}_optimized", false)
        val updatedAt = prefs.getLong("${prefix}_updated_at", 0L)

        return ScreenProfile(
            target = target,
            sourceType = sourceType,
            presetId = presetId,
            videoFileName = videoFileName,
            thumbFileName = thumbFileName,
            scaleMode = scaleMode,
            powerProfile = powerProfile,
            dimPercent = dimPercent,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            videoFps = videoFps,
            optimized = optimized,
            updatedAt = updatedAt
        )
    }

    fun saveProfile(profile: ScreenProfile) {
        val prefix = keyPrefix(profile.target)
        val sanitizedDim = profile.dimPercent.coerceIn(0, 60)
        val videoName = profile.videoFileName.ifBlank { defaultVideoFileName(profile.target) }
        val thumbName = profile.thumbFileName.ifBlank { defaultThumbFileName(profile.target) }

        prefs.edit()
            .putString("${prefix}_source_type", profile.sourceType.name)
            .putInt("${prefix}_preset_id", profile.presetId.code)
            .putString("${prefix}_video_file", videoName)
            .putString("${prefix}_thumb_file", thumbName)
            .putInt("${prefix}_scale_mode", profile.scaleMode.code)
            .putInt("${prefix}_power_profile", profile.powerProfile.code)
            .putInt("${prefix}_dim_percent", sanitizedDim)
            .putInt("${prefix}_video_width", profile.videoWidth.coerceAtLeast(0))
            .putInt("${prefix}_video_height", profile.videoHeight.coerceAtLeast(0))
            .putFloat("${prefix}_video_fps", profile.videoFps.coerceAtLeast(0f))
            .putBoolean("${prefix}_optimized", profile.optimized)
            .putLong("${prefix}_updated_at", profile.updatedAt)
            .apply()
    }

    fun migrateLegacyIfNeeded() {
        val editor = prefs.edit()
        var dirty = false

        if (prefs.contains(KEY_LEGACY_MUTED)) {
            editor.remove(KEY_LEGACY_MUTED)
            dirty = true
        }

        val alreadyMigrated = prefs.getBoolean(KEY_MIGRATED_V2, false)
        val legacyFile = File(context.filesDir, LEGACY_VIDEO_FILE)
        val homeVideo = videoFile(ScreenTarget.HOME)

        if (!alreadyMigrated || (legacyFile.exists() && !homeVideo.exists())) {
            if (legacyFile.exists() && legacyFile.length() > 0L) {
                if (!homeVideo.exists() || homeVideo.length() == 0L) {
                    val renamed = legacyFile.renameTo(homeVideo)
                    if (!renamed) {
                        runCatching {
                            legacyFile.inputStream().use { input ->
                                homeVideo.outputStream().use { output ->
                                    input.copyTo(output, bufferSize = 64 * 1024)
                                }
                            }
                            legacyFile.delete()
                        }
                    }
                } else {
                    legacyFile.delete()
                }

                val legacyStamp = prefs.getLong(KEY_LEGACY_UPDATED, 0L)
                    .let { if (it > 0L) it else System.currentTimeMillis() }

                val currentHome = getProfile(ScreenTarget.HOME)
                if (homeVideo.exists() && homeVideo.length() > 0L) {
                    val migratedProfile = currentHome.copy(
                        target = ScreenTarget.HOME,
                        sourceType = SourceType.VIDEO,
                        videoFileName = HOME_VIDEO_FILE,
                        thumbFileName = HOME_THUMB_FILE,
                        updatedAt = if (currentHome.updatedAt > 0L) currentHome.updatedAt else legacyStamp
                    )
                    val prefix = keyPrefix(ScreenTarget.HOME)
                    editor
                        .putString("${prefix}_source_type", migratedProfile.sourceType.name)
                        .putString("${prefix}_video_file", migratedProfile.videoFileName)
                        .putString("${prefix}_thumb_file", migratedProfile.thumbFileName)
                        .putLong("${prefix}_updated_at", migratedProfile.updatedAt)
                }
            } else if (legacyFile.exists()) {
                legacyFile.delete()
            }

            if (prefs.contains(KEY_LEGACY_UPDATED)) {
                editor.remove(KEY_LEGACY_UPDATED)
            }
            if (!prefs.contains(KEY_LINK_SCREENS)) {
                editor.putBoolean(KEY_LINK_SCREENS, false)
            }
            editor.putBoolean(KEY_MIGRATED_V2, true)
            dirty = true
        }

        if (dirty) {
            editor.apply()
        }
    }

    private fun keyPrefix(target: ScreenTarget): String =
        if (target == ScreenTarget.HOME) "home" else "lock"

    private fun defaultVideoFileName(target: ScreenTarget): String =
        if (target == ScreenTarget.HOME) HOME_VIDEO_FILE else LOCK_VIDEO_FILE

    private fun defaultThumbFileName(target: ScreenTarget): String =
        if (target == ScreenTarget.HOME) HOME_THUMB_FILE else LOCK_THUMB_FILE

    companion object {
        const val PREFS_NAME = "uk_wallpaper_prefs"
        const val HOME_VIDEO_FILE = "uk_home.mp4"
        const val HOME_THUMB_FILE = "uk_home_thumb.png"
        const val LOCK_VIDEO_FILE = "uk_lock.mp4"
        const val LOCK_THUMB_FILE = "uk_lock_thumb.png"

        internal const val LEGACY_VIDEO_FILE = "uk_wall.mp4"
        internal const val KEY_LEGACY_MUTED = "muted"
        internal const val KEY_LEGACY_UPDATED = "updated"
        private const val KEY_LINK_SCREENS = "link_screens"
        private const val KEY_MIGRATED_V2 = "migrated_v2"
    }
}
