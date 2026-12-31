package com.uk.livewallpaper

import com.uk.livewallpaper.config.ScreenTarget

class UkLockWallpaperService : UkWallpaperService() {
    override val defaultTarget: ScreenTarget = ScreenTarget.LOCK
}
