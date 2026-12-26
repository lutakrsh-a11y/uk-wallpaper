package com.uk.livewallpaper

import android.content.Context
import android.media.MediaPlayer
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import java.io.File

class UkWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = UkEngine()

    inner class UkEngine : Engine() {
        private var player: MediaPlayer? = null
        private var lastLoadedStamp: Long = -1L
        private var visible: Boolean = false

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            preparePlayer(holder)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            if (player == null) {
                preparePlayer(holder)
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            val p = player
            val prefs = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val stamp = prefs.getLong(MainActivity.KEY_UPDATED, 0L)
            if (visible) {
                if (p == null || stamp != lastLoadedStamp) {
                    surfaceHolder?.let { preparePlayer(it) }
                } else {
                    try {
                        val muted = prefs.getBoolean(MainActivity.KEY_MUTED, true)
                        val vol = if (muted) 0f else 1f
                        p.setVolume(vol, vol)
                        if (!p.isPlaying) p.start()
                    } catch (_: Exception) {
                        surfaceHolder?.let { preparePlayer(it) }
                    }
                }
            } else {
                try {
                    if (p != null && p.isPlaying) p.pause()
                } catch (_: Exception) { }
            }
        }

        private fun preparePlayer(holder: SurfaceHolder) {
            releasePlayer()
            val file = File(filesDir, MainActivity.VIDEO_FILE)
            if (!file.exists() || file.length() == 0L) return

            val prefs = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val muted = prefs.getBoolean(MainActivity.KEY_MUTED, true)
            lastLoadedStamp = prefs.getLong(MainActivity.KEY_UPDATED, 0L)

            try {
                val mp = MediaPlayer()
                mp.setSurface(holder.surface)
                mp.setDataSource(file.absolutePath)
                mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                mp.isLooping = true
                val vol = if (muted) 0f else 1f
                mp.setVolume(vol, vol)
                mp.setOnPreparedListener { ready ->
                    try {
                        ready.isLooping = true
                        ready.setVolume(vol, vol)
                        if (visible || isPreview) ready.start()
                    } catch (_: Exception) { }
                }
                mp.setOnErrorListener { _, _, _ ->
                    true
                }
                mp.prepareAsync()
                player = mp
            } catch (_: Exception) {
                releasePlayer()
            }
        }

        private fun releasePlayer() {
            val mp = player
            player = null
            if (mp != null) {
                try { mp.stop() } catch (_: Exception) { }
                try { mp.reset() } catch (_: Exception) { }
                try { mp.release() } catch (_: Exception) { }
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            releasePlayer()
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            releasePlayer()
            super.onDestroy()
        }
    }
}
