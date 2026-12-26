package com.uk.livewallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var muteSwitch: Switch

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) { }
        statusText.text = "Copying video locally..."
        Thread {
            try {
                val dest = File(filesDir, VIDEO_FILE)
                val tmp = File(filesDir, "$VIDEO_FILE.tmp")
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                } ?: throw IllegalStateException("Cannot open video")
                if (dest.exists()) dest.delete()
                tmp.renameTo(dest)

                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(KEY_UPDATED, System.currentTimeMillis())
                    .apply()

                runOnUiThread {
                    val mb = dest.length() / (1024.0 * 1024.0)
                    statusText.text = String.format("Ready: %.1f MB (muted: %s)", mb, if (isMuted()) "ON" else "OFF")
                    Toast.makeText(this, "Video ready! Tap Set Wallpaper.", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text = "Error: ${e.message}"
                }
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.status_text)
        muteSwitch = findViewById(R.id.mute_switch)
        val btnPick = findViewById<Button>(R.id.btn_pick)
        val btnApply = findViewById<Button>(R.id.btn_apply)

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        muteSwitch.isChecked = prefs.getBoolean(KEY_MUTED, true)
        muteSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit()
                .putBoolean(KEY_MUTED, checked)
                .putLong(KEY_UPDATED, System.currentTimeMillis())
                .apply()
            updateStatus()
        }

        btnPick.setOnClickListener {
            pickVideo.launch(arrayOf("video/*"))
        }

        btnApply.setOnClickListener {
            val f = File(filesDir, VIDEO_FILE)
            if (!f.exists() || f.length() == 0L) {
                Toast.makeText(this, "Pick a video first!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    ComponentName(this@MainActivity, UkWallpaperService::class.java)
                )
            }
            startActivity(intent)
        }

        updateStatus()
    }

    private fun isMuted(): Boolean =
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MUTED, true)

    private fun updateStatus() {
        val f = File(filesDir, VIDEO_FILE)
        statusText.text = if (f.exists() && f.length() > 0L) {
            String.format("Ready: %.1f MB (muted: %s)", f.length() / (1024.0 * 1024.0), if (isMuted()) "ON" else "OFF")
        } else {
            "No video selected yet. Tap Pick Video."
        }
    }

    companion object {
        const val PREFS = "uk_wallpaper_prefs"
        const val KEY_MUTED = "muted"
        const val KEY_UPDATED = "updated"
        const val VIDEO_FILE = "uk_wall.mp4"
    }
}
