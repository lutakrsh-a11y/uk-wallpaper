package com.uk.livewallpaper

import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.uk.livewallpaper.config.PowerProfile
import com.uk.livewallpaper.config.PresetId
import com.uk.livewallpaper.config.ScaleMode
import com.uk.livewallpaper.config.ScreenProfile
import com.uk.livewallpaper.config.ScreenProfileStore
import com.uk.livewallpaper.config.ScreenTarget
import com.uk.livewallpaper.config.SourceType
import com.uk.livewallpaper.media.MediaOptimizer
import com.uk.livewallpaper.media.MediaPreflight
import com.uk.livewallpaper.oem.OemGuidance
import com.uk.livewallpaper.oem.WallpaperApplyHelper
import com.uk.livewallpaper.ui.PreviewSurfaceView
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var store: ScreenProfileStore
    private lateinit var oemGuidance: OemGuidance

    private lateinit var brandLogo: ImageView
    private lateinit var oemBadge: TextView
    private lateinit var previewSurface: PreviewSurfaceView
    private lateinit var targetTabs: MaterialButtonToggleGroup
    private lateinit var switchLinkScreens: MaterialSwitch
    private lateinit var presetGroup: MaterialButtonToggleGroup
    private lateinit var btnPickVideo: MaterialButton
    private lateinit var statusText: TextView
    private lateinit var powerGroup: MaterialButtonToggleGroup
    private lateinit var scaleGroup: MaterialButtonToggleGroup
    private lateinit var sliderDim: Slider
    private lateinit var dimValueText: TextView
    private lateinit var telemetryText: TextView
    private lateinit var btnApplyPrimary: MaterialButton
    private lateinit var btnApplyLockLive: MaterialButton
    private lateinit var btnApplyLockFrame: MaterialButton

    private var activeTarget: ScreenTarget = ScreenTarget.HOME
    private var suppressingCallbacks: Boolean = false
    private var importInProgress: Boolean = false
    private var lastTelemetryUpdateMs: Long = 0L

    private val backgroundExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            updateTelemetryView()
            mainHandler.postDelayed(this, TELEMETRY_INTERVAL_MS)
        }
    }

    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            handleVideoPicked(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = ScreenProfileStore(this)
        oemGuidance = WallpaperApplyHelper.detectOemGuidance()

        bindViews()
        oemBadge.text = oemGuidance.badgeText
        setupListeners()
        refreshUiFromStore()
    }

    override fun onResume() {
        super.onResume()
        previewSurface.onResume()
        refreshUiFromStore()
        mainHandler.removeCallbacks(telemetryRunnable)
        mainHandler.post(telemetryRunnable)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(telemetryRunnable)
        previewSurface.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        backgroundExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun bindViews() {
        brandLogo = findViewById(R.id.brand_logo)
        oemBadge = findViewById(R.id.oem_badge)
        previewSurface = findViewById(R.id.preview_surface)
        targetTabs = findViewById(R.id.target_tabs)
        switchLinkScreens = findViewById(R.id.switch_link_screens)
        presetGroup = findViewById(R.id.preset_group)
        btnPickVideo = findViewById(R.id.btn_pick_video)
        statusText = findViewById(R.id.status_text)
        powerGroup = findViewById(R.id.power_group)
        scaleGroup = findViewById(R.id.scale_group)
        sliderDim = findViewById(R.id.slider_dim)
        dimValueText = findViewById(R.id.dim_value_text)
        telemetryText = findViewById(R.id.telemetry_text)
        btnApplyPrimary = findViewById(R.id.btn_apply_primary)
        btnApplyLockLive = findViewById(R.id.btn_apply_lock_live)
        btnApplyLockFrame = findViewById(R.id.btn_apply_lock_frame)
    }

    private fun setupListeners() {
        targetTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressingCallbacks || !isChecked) return@addOnButtonCheckedListener
            activeTarget = if (checkedId == R.id.btn_tab_lock) {
                ScreenTarget.LOCK
            } else {
                ScreenTarget.HOME
            }
            refreshUiFromStore()
        }

        switchLinkScreens.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingCallbacks) return@setOnCheckedChangeListener
            store.setLinked(isChecked)
            refreshUiFromStore()
        }

        presetGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressingCallbacks) return@addOnButtonCheckedListener
            val target = editTarget()
            val current = store.getProfile(target)
            if (!isChecked) {
                if (current.sourceType == SourceType.PRESET && presetGroup.checkedButtonId == View.NO_ID) {
                    suppressingCallbacks = true
                    try {
                        presetGroup.check(presetButtonIdFor(current.presetId))
                    } finally {
                        suppressingCallbacks = false
                    }
                }
                return@addOnButtonCheckedListener
            }

            val selectedPreset = when (checkedId) {
                R.id.btn_preset_emerald -> PresetId.EMERALD_PULSE
                R.id.btn_preset_solar -> PresetId.SOLAR_PRISM
                else -> PresetId.OBSIDIAN_AURORA
            }
            val updated = current.copy(
                sourceType = SourceType.PRESET,
                presetId = selectedPreset,
                updatedAt = System.currentTimeMillis()
            )
            store.saveProfile(updated)
            refreshUiFromStore()
        }

        btnPickVideo.setOnClickListener {
            if (!importInProgress) {
                pickVideoLauncher.launch(arrayOf("video/*"))
            }
        }

        powerGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressingCallbacks || !isChecked) return@addOnButtonCheckedListener
            val power = when (checkedId) {
                R.id.btn_power_quality -> PowerProfile.QUALITY
                R.id.btn_power_eco -> PowerProfile.ECO
                else -> PowerProfile.BALANCED
            }
            val target = editTarget()
            val current = store.getProfile(target)
            store.saveProfile(current.copy(powerProfile = power, updatedAt = System.currentTimeMillis()))
            refreshUiFromStore()
        }

        scaleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressingCallbacks || !isChecked) return@addOnButtonCheckedListener
            val scale = when (checkedId) {
                R.id.btn_scale_crop -> ScaleMode.CENTER_CROP
                R.id.btn_scale_fit -> ScaleMode.FIT_LETTERBOX
                else -> ScaleMode.SMART_FILL
            }
            val target = editTarget()
            val current = store.getProfile(target)
            store.saveProfile(current.copy(scaleMode = scale, updatedAt = System.currentTimeMillis()))
            refreshUiFromStore()
        }

        sliderDim.addOnChangeListener { _, value, fromUser ->
            val dim = value.roundToInt().coerceIn(0, 60)
            dimValueText.text = String.format(Locale.US, "%d%%", dim)
            if (fromUser && !suppressingCallbacks) {
                val target = editTarget()
                val current = store.getProfile(target)
                val updated = current.copy(dimPercent = dim, updatedAt = System.currentTimeMillis())
                store.saveProfile(updated)
                previewSurface.bindProfile(store.getEffectiveProfile(activeTarget))
            }
        }

        btnApplyPrimary.setOnClickListener {
            launchLivePicker(UkWallpaperService::class.java)
        }

        btnApplyLockLive.setOnClickListener {
            launchLivePicker(UkLockWallpaperService::class.java)
        }

        btnApplyLockFrame.setOnClickListener {
            applyStaticLockFrame()
        }
    }

    private fun refreshUiFromStore() {
        val linked = store.isLinked()
        val effective = store.getEffectiveProfile(activeTarget)

        suppressingCallbacks = true
        try {
            targetTabs.check(
                if (activeTarget == ScreenTarget.LOCK) R.id.btn_tab_lock else R.id.btn_tab_home
            )
            switchLinkScreens.isChecked = linked

            if (effective.sourceType == SourceType.PRESET) {
                presetGroup.check(presetButtonIdFor(effective.presetId))
            } else {
                presetGroup.clearChecked()
            }

            powerGroup.check(
                when (effective.powerProfile) {
                    PowerProfile.QUALITY -> R.id.btn_power_quality
                    PowerProfile.ECO -> R.id.btn_power_eco
                    PowerProfile.BALANCED -> R.id.btn_power_balanced
                }
            )

            scaleGroup.check(
                when (effective.scaleMode) {
                    ScaleMode.CENTER_CROP -> R.id.btn_scale_crop
                    ScaleMode.FIT_LETTERBOX -> R.id.btn_scale_fit
                    ScaleMode.SMART_FILL -> R.id.btn_scale_fill
                }
            )

            val snappedDim = ((effective.dimPercent.coerceIn(0, 60) + 2) / 5) * 5
            sliderDim.value = snappedDim.toFloat()
            dimValueText.text = String.format(Locale.US, "%d%%", snappedDim)

            if (!importInProgress) {
                statusText.text = formatProfileStatus(effective, linked)
            }
        } finally {
            suppressingCallbacks = false
        }

        previewSurface.bindProfile(effective)
        updateTelemetryView()
    }

    private fun handleVideoPicked(uri: Uri) {
        val target = editTarget()
        val current = store.getProfile(target)
        val (displayW, displayH) = resolveDisplayDimensions()

        importInProgress = true
        btnPickVideo.isEnabled = false
        statusText.text = "Inspecting video capabilities..."

        backgroundExecutor.execute {
            try {
                val inspection = MediaPreflight.inspect(
                    context = applicationContext,
                    uri = uri,
                    displayW = displayW,
                    displayH = displayH,
                    oemCode = oemGuidance.oemCode,
                    powerProfile = current.powerProfile,
                    scaleMode = current.scaleMode
                )

                if (!inspection.valid) {
                    runOnUiThread {
                        importInProgress = false
                        btnPickVideo.isEnabled = true
                        val reason = inspection.errorReason ?: "Unsupported video file"
                        statusText.text = "Rejected: $reason"
                        Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }

                val plan = inspection.plan
                val actionLabel = if (plan.needsTranscode) {
                    "Optimizing ${inspection.width}×${inspection.height} → ${plan.decodeW}×${plan.decodeH}"
                } else {
                    "Importing ${inspection.width}×${inspection.height}"
                }
                runOnUiThread {
                    statusText.text = "$actionLabel (0%)..."
                }

                var lastReportedPct = -1
                val result = MediaOptimizer.importAndOptimize(
                    context = applicationContext,
                    uri = uri,
                    target = target,
                    store = store,
                    inspection = inspection
                ) { pct ->
                    val clamped = pct.coerceIn(0, 100)
                    if (clamped == 100 || clamped - lastReportedPct >= 5) {
                        lastReportedPct = clamped
                        mainHandler.post {
                            if (importInProgress) {
                                statusText.text = "$actionLabel ($clamped%)..."
                            }
                        }
                    }
                }

                runOnUiThread {
                    importInProgress = false
                    btnPickVideo.isEnabled = true
                    if (result.success && result.profile != null) {
                        refreshUiFromStore()
                        val targetLabel = if (target == ScreenTarget.LOCK) "Lock" else "Home"
                        val fpsLabel = result.outputFps.roundToInt().coerceAtLeast(1)
                        val optSummary = if (result.optimized) {
                            "${inspection.width}×${inspection.height} → ${result.outputWidth}×${result.outputHeight} @ ${fpsLabel}fps (Optimized)"
                        } else {
                            "${result.outputWidth}×${result.outputHeight} @ ${fpsLabel}fps"
                        }
                        statusText.text = "$targetLabel video ready • $optSummary"
                        Toast.makeText(this, "Video ready!", Toast.LENGTH_SHORT).show()
                    } else {
                        val reason = result.errorReason ?: "Unable to import video"
                        statusText.text = "Import failed: $reason"
                        Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    importInProgress = false
                    btnPickVideo.isEnabled = true
                    statusText.text = "Import error: ${e.message ?: "Unexpected failure"}"
                }
            }
        }
    }

    private fun launchLivePicker(serviceClass: Class<out WallpaperService>) {
        previewSurface.releaseForPicker()
        val intent = WallpaperApplyHelper.buildLiveWallpaperIntent(this, serviceClass)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            } catch (e: Exception) {
                statusText.text = "Live wallpaper picker unavailable: ${oemGuidance.lockHint}"
                Toast.makeText(this, "Live wallpaper picker unavailable on this ROM", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applyStaticLockFrame() {
        btnApplyLockFrame.isEnabled = false
        statusText.text = "Applying static Lock Screen frame (≤2560px)..."
        backgroundExecutor.execute {
            val result = WallpaperApplyHelper.applyStaticScreen(
                context = applicationContext,
                target = ScreenTarget.LOCK,
                store = store
            )
            runOnUiThread {
                btnApplyLockFrame.isEnabled = true
                if (result.isSuccess) {
                    statusText.text = "Static Lock Screen frame applied via FLAG_LOCK"
                    Toast.makeText(this, "Lock Screen wallpaper applied!", Toast.LENGTH_SHORT).show()
                } else {
                    val err = result.exceptionOrNull()?.message ?: "Unknown error"
                    statusText.text = "Static Lock Screen error: $err"
                    Toast.makeText(this, "Lock Screen apply failed: $err", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun updateTelemetryView() {
        val now = System.currentTimeMillis()
        if (now - lastTelemetryUpdateMs < 250L) return
        lastTelemetryUpdateMs = now

        val snap = previewSurface.telemetrySnapshot()
        if (snap.size < 5) {
            telemetryText.text = getString(R.string.telemetry_default)
            return
        }
        val rendered = snap[0]
        val skippedDup = snap[1]
        val skippedPacing = snap[2]
        val effectiveFpsMilli = snap[3]
        val gpuSavingsPct = snap[4]

        if (rendered == 0L && effectiveFpsMilli == 0L) {
            telemetryText.text = String.format(
                Locale.US,
                "Engine warm • ~%d%% GPU savings • 0%% draw when hidden",
                gpuSavingsPct.coerceAtLeast(0L)
            )
        } else {
            val fps = effectiveFpsMilli / 1000.0
            telemetryText.text = String.format(
                Locale.US,
                "%.1f fps • %d drawn • %d skipped • ~%d%% GPU saved",
                fps,
                rendered,
                skippedDup + skippedPacing,
                gpuSavingsPct.coerceAtLeast(0L)
            )
        }
    }

    private fun formatProfileStatus(profile: ScreenProfile, linked: Boolean): String {
        val scope = when {
            linked -> "Home + Lock (Linked)"
            activeTarget == ScreenTarget.LOCK -> "Lock Screen"
            else -> "Home Screen"
        }
        return if (profile.sourceType == SourceType.PRESET) {
            "$scope • ${profile.presetId.label} • ${profile.powerProfile.name.lowercase(Locale.US).replaceFirstChar { it.uppercase() }}"
        } else {
            val file = store.videoFile(profile.target)
            if (file.exists() && file.length() > 0L) {
                val mb = file.length() / (1024.0 * 1024.0)
                val dims = if (profile.videoWidth > 0 && profile.videoHeight > 0) {
                    "${profile.videoWidth}×${profile.videoHeight}"
                } else {
                    "Video"
                }
                val optTag = if (profile.optimized) " • Optimized" else ""
                String.format(Locale.US, "%s • %s (%.1f MB%s)", scope, dims, mb, optTag)
            } else {
                "$scope • No video file found — pick a video or preset"
            }
        }
    }

    private fun editTarget(): ScreenTarget =
        if (store.isLinked()) ScreenTarget.HOME else activeTarget

    private fun presetButtonIdFor(presetId: PresetId): Int = when (presetId) {
        PresetId.OBSIDIAN_AURORA -> R.id.btn_preset_aurora
        PresetId.EMERALD_PULSE -> R.id.btn_preset_emerald
        PresetId.SOLAR_PRISM -> R.id.btn_preset_solar
    }

    private fun resolveDisplayDimensions(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        return if (w > 0 && h > 0) w to h else 1080 to 2400
    }

    companion object {
        private const val TELEMETRY_INTERVAL_MS = 1000L
    }
}
