package com.uk.livewallpaper.nativeengine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object UkNativeEngine {

    val isNativeLoaded: Boolean = try {
        System.loadLibrary("uk_engine")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    private val fallbackHandleSeq = AtomicLong(1L)
    private val fallbackEngines = ConcurrentHashMap<Long, FallbackEngineState>()

    private data class FallbackEngineState(
        var visible: Boolean = false,
        var targetFrameIntervalMs: Int = 33,
        var warmStartSinceNs: Long = 0L,
        var lastSubmitVsyncNs: Long = 0L,
        var lastRenderedPtsNs: Long = Long.MIN_VALUE,
        var framesRendered: Long = 0L,
        var framesSkippedDup: Long = 0L,
        var framesSkippedPacing: Long = 0L
    )

    fun createEngine(oemCode: Int, displayW: Int, displayH: Int): Long {
        if (isNativeLoaded) {
            return nativeCreateEngine(oemCode, displayW, displayH)
        }
        val handle = fallbackHandleSeq.getAndIncrement()
        fallbackEngines[handle] = FallbackEngineState()
        return handle
    }

    fun destroyEngine(handle: Long) {
        if (handle <= 0L) return
        if (isNativeLoaded) {
            nativeDestroyEngine(handle)
        } else {
            fallbackEngines.remove(handle)
        }
    }

    fun planMediaProfile(
        videoW: Int,
        videoH: Int,
        rotationDeg: Int,
        videoFps: Float,
        videoBitrate: Int,
        decMaxW: Int,
        decMaxH: Int,
        decMaxFps: Float,
        decSupportsSwapped: Boolean,
        decWAlign: Int,
        decHAlign: Int,
        encMaxW: Int,
        encMaxH: Int,
        encMaxFps: Float,
        encWAlign: Int,
        encHAlign: Int,
        isHdrOrUnsupported: Boolean,
        displayW: Int,
        displayH: Int,
        oemCode: Int,
        powerCode: Int,
        scaleCode: Int
    ): FloatArray {
        if (isNativeLoaded) {
            return nativePlanMediaProfile(
                videoW, videoH, rotationDeg, videoFps, videoBitrate,
                decMaxW, decMaxH, decMaxFps, decSupportsSwapped, decWAlign, decHAlign,
                encMaxW, encMaxH, encMaxFps, encWAlign, encHAlign,
                isHdrOrUnsupported,
                displayW, displayH, oemCode, powerCode, scaleCode
            )
        }
        return fallbackPlanMediaProfile(
            videoW, videoH, rotationDeg, videoFps, videoBitrate,
            decMaxW, decMaxH, decMaxFps, decSupportsSwapped, decWAlign, decHAlign,
            encMaxW, encMaxH, encMaxFps, encWAlign, encHAlign,
            isHdrOrUnsupported, displayW, displayH, powerCode, scaleCode
        )
    }

    fun updateLifecycle(
        handle: Long,
        visible: Boolean,
        isPreview: Boolean,
        isKeyguardLocked: Boolean,
        batterySaver: Boolean,
        thermalLevel: Int,
        powerCode: Int,
        screenTargetCode: Int,
        timestampNs: Long
    ): IntArray {
        if (isNativeLoaded) {
            return nativeUpdateLifecycle(
                handle, visible, isPreview, isKeyguardLocked,
                batterySaver, thermalLevel, powerCode, screenTargetCode, timestampNs
            )
        }
        val st = fallbackEngines[handle] ?: return intArrayOf(5, 0, 0, 1000, 0)
        val wasVisible = st.visible
        st.visible = visible
        if (!visible) {
            st.targetFrameIntervalMs = 1000
            st.warmStartSinceNs = 0L
            return intArrayOf(5, 0, 0, 1000, 0)
        }
        if (!wasVisible || st.warmStartSinceNs == 0L) {
            st.warmStartSinceNs = timestampNs
        }
        var targetFps = when (powerCode) {
            0 -> 60f
            2 -> 24f
            else -> 30f
        }
        if (isPreview && targetFps < 30f) targetFps = 30f
        if (batterySaver) targetFps = min(targetFps, 24f)
        if (thermalLevel >= 3) targetFps = min(targetFps, 15f)
        else if (thermalLevel == 2) targetFps = min(targetFps, 24f)

        val intervalMs = (1000f / max(1f, targetFps)).roundToInt().coerceIn(16, 100)
        st.targetFrameIntervalMs = intervalMs
        val inWarm = (timestampNs - st.warmStartSinceNs) < 350_000_000L
        return intArrayOf(if (inWarm) 2 else 3, 1, 1, intervalMs, if (inWarm) 1 else 0)
    }

    fun shouldSubmitFrame(
        handle: Long,
        framePtsNs: Long,
        vsyncNs: Long,
        shaderAnimating: Boolean,
        decoderUpdated: Boolean
    ): Boolean {
        if (isNativeLoaded) {
            return nativeShouldSubmitFrame(handle, framePtsNs, vsyncNs, shaderAnimating, decoderUpdated)
        }
        val st = fallbackEngines[handle] ?: return false
        if (!st.visible) return false
        if (!decoderUpdated && !shaderAnimating) {
            st.framesSkippedDup++
            return false
        }
        if (decoderUpdated && !shaderAnimating &&
            st.lastRenderedPtsNs != Long.MIN_VALUE &&
            framePtsNs == st.lastRenderedPtsNs
        ) {
            st.framesSkippedDup++
            return false
        }
        val minIntervalNs = st.targetFrameIntervalMs.toLong() * 1_000_000L
        if (st.lastSubmitVsyncNs > 0L && vsyncNs > st.lastSubmitVsyncNs) {
            if ((vsyncNs - st.lastSubmitVsyncNs) + 1_500_000L < minIntervalNs) {
                st.framesSkippedPacing++
                return false
            }
        }
        st.lastSubmitVsyncNs = vsyncNs
        if (decoderUpdated) st.lastRenderedPtsNs = framePtsNs
        st.framesRendered++
        return true
    }

    fun computeShaderParams(
        renderW: Int,
        renderH: Int,
        decodeW: Int,
        decodeH: Int,
        dimPercent: Int,
        powerCode: Int,
        fadeAlpha: Float,
        timeSec: Float
    ): FloatArray {
        if (isNativeLoaded) {
            return nativeComputeShaderParams(
                renderW, renderH, decodeW, decodeH, dimPercent, powerCode, fadeAlpha, timeSec
            )
        }
        val upscale = max(
            renderW.coerceAtLeast(1).toFloat() / decodeW.coerceAtLeast(1).toFloat(),
            renderH.coerceAtLeast(1).toFloat() / decodeH.coerceAtLeast(1).toFloat()
        )
        val baseSharpen = if (upscale > 1.05f) ((upscale - 1f) * 0.28f + 0.10f).coerceIn(0.10f, 0.34f) else 0.06f
        val sharpen = when (powerCode) {
            0 -> baseSharpen
            2 -> baseSharpen * 0.72f
            else -> baseSharpen * 0.90f
        }
        val clampedDim = dimPercent.coerceIn(0, 60)
        val dimFactor = (1f - clampedDim / 100f).coerceIn(0.40f, 1f)
        val ditherAmp = if (clampedDim >= 25) 2.1f / 255f else 1.4f / 255f
        val vignette = when (powerCode) {
            0 -> 0.08f
            2 -> 0.04f
            else -> 0.06f
        }
        val contrast = when (powerCode) {
            0 -> 1.04f
            2 -> 1.00f
            else -> 1.02f
        }
        return floatArrayOf(sharpen, dimFactor, ditherAmp, fadeAlpha.coerceIn(0f, 1f), vignette, contrast)
    }

    fun getTelemetry(handle: Long): LongArray {
        if (isNativeLoaded) {
            return nativeGetTelemetry(handle)
        }
        val st = fallbackEngines[handle] ?: return longArrayOf(0L, 0L, 0L, 0L, 0L)
        val skipped = st.framesSkippedDup + st.framesSkippedPacing
        val total = st.framesRendered + skipped
        val savings = if (total > 0L) ((skipped * 100L) / total).coerceIn(0L, 95L) else 0L
        return longArrayOf(st.framesRendered, st.framesSkippedDup, st.framesSkippedPacing, 0L, savings)
    }

    fun generateProceduralFrame(presetCode: Int, width: Int, height: Int, timeSec: Float): ByteArray {
        if (isNativeLoaded) {
            return nativeGenerateProceduralFrame(presetCode, width, height, timeSec)
        }
        if (width <= 0 || height <= 0) return ByteArray(0)
        val w = width.coerceAtMost(4096)
        val h = height.coerceAtMost(4096)
        val out = ByteArray(w * h * 4)
        val (baseR, baseG, baseB) = when (presetCode) {
            1 -> Triple(4, 18, 20)
            2 -> Triple(16, 8, 22)
            else -> Triple(6, 9, 20)
        }
        val (midR, midG, midB) = when (presetCode) {
            1 -> Triple(0, 245, 155)
            2 -> Triple(255, 196, 18)
            else -> Triple(0, 238, 162)
        }
        var idx = 0
        for (y in 0 until h) {
            val ny = y.toFloat() / max(1, h).toFloat()
            val env = (1f - abs(ny - 0.48f) * 1.4f).coerceIn(0.2f, 1f)
            for (x in 0 until w) {
                val nx = x.toFloat() / max(1, w).toFloat()
                val wave = ((sin((nx * 4.5 + ny * 3.0 + timeSec * 0.9) * PI) + 1.0) * 0.5).toFloat()
                val w1 = wave * wave * env
                out[idx++] = (baseR + ((midR - baseR) * w1)).roundToInt().coerceIn(0, 255).toByte()
                out[idx++] = (baseG + ((midG - baseG) * w1)).roundToInt().coerceIn(0, 255).toByte()
                out[idx++] = (baseB + ((midB - baseB) * w1)).roundToInt().coerceIn(0, 255).toByte()
                out[idx++] = 255.toByte()
            }
        }
        return out
    }

    private fun fallbackPlanMediaProfile(
        videoW: Int,
        videoH: Int,
        rotationDeg: Int,
        videoFps: Float,
        videoBitrate: Int,
        decMaxW: Int,
        decMaxH: Int,
        decMaxFps: Float,
        decSupportsSwapped: Boolean,
        decWAlign: Int,
        decHAlign: Int,
        encMaxW: Int,
        encMaxH: Int,
        encMaxFps: Float,
        encWAlign: Int,
        encHAlign: Int,
        isHdrOrUnsupported: Boolean,
        displayW: Int,
        displayH: Int,
        powerCode: Int,
        scaleCode: Int
    ): FloatArray {
        val dispW = displayW.coerceAtLeast(64)
        val dispH = displayH.coerceAtLeast(64)
        val codedW = if (videoW > 0) videoW else dispW
        val codedH = if (videoH > 0) videoH else dispH
        val dMaxW = if (decMaxW > 0) decMaxW else 1920
        val dMaxH = if (decMaxH > 0) decMaxH else 1080
        val dMaxFps = if (decMaxFps > 1f) decMaxFps else 60f
        val eMaxW = if (encMaxW > 0) encMaxW else min(dMaxW, 1920)
        val eMaxH = if (encMaxH > 0) encMaxH else min(dMaxH, 1080)

        val directFit = codedW <= dMaxW && codedH <= dMaxH
        val swappedFit = decSupportsSwapped && codedW <= dMaxH && codedH <= dMaxW
        val under4k = codedW.toLong() * codedH.toLong() <= 3840L * 2160L
        val fpsOk = videoFps <= 0f || videoFps <= dMaxFps + 0.5f
        val needsTranscode = isHdrOrUnsupported || (!directFit && !swappedFit) || !under4k || !fpsOk

        val (decodeW, decodeH) = if (needsTranscode) {
            val alignW = maxOf(decWAlign, encWAlign, 16).coerceAtMost(64)
            val alignH = maxOf(decHAlign, encHAlign, 16).coerceAtMost(64)
            val bw = min(dMaxW, eMaxW).coerceAtLeast(alignW)
            val bh = min(dMaxH, eMaxH).coerceAtLeast(alignH)
            val downscale = min(bw.toFloat() / codedW, bh.toFloat() / codedH).coerceAtMost(1f)
            val rw = ((codedW * downscale).roundToInt().coerceAtMost(bw) / alignW) * alignW
            val rh = ((codedH * downscale).roundToInt().coerceAtMost(bh) / alignH) * alignH
            rw.coerceAtLeast(alignW.coerceAtMost(bw)) to rh.coerceAtLeast(alignH.coerceAtMost(bh))
        } else {
            codedW to codedH
        }

        val normRot = ((rotationDeg % 360) + 360) % 360
        val (orientedW, orientedH) = if (normRot == 90 || normRot == 270) decodeH to decodeW else decodeW to decodeH

        val scale = when (powerCode) {
            0 -> 1.0f
            2 -> 0.72f
            else -> 0.88f
        }
        val surfW = (((dispW * scale).roundToInt()) and 1.inv()).coerceAtLeast(64)
        val surfH = (((dispH * scale).roundToInt()) and 1.inv()).coerceAtLeast(64)

        val powerFps = when (powerCode) {
            0 -> 60f
            2 -> 24f
            else -> 30f
        }
        var fpsCap = min(powerFps, dMaxFps)
        if (needsTranscode && encMaxFps > 1f) fpsCap = min(fpsCap, encMaxFps)
        val targetFps = if (videoFps > 1f) min(videoFps, fpsCap).coerceAtLeast(1f) else fpsCap.coerceAtLeast(1f)
        val bitrate = if (!needsTranscode && videoBitrate > 0) {
            videoBitrate.coerceIn(500_000, 28_000_000)
        } else {
            (decodeW.toFloat() * decodeH * targetFps * 0.11f).roundToInt().coerceIn(1_500_000, 24_000_000)
        }

        val videoAspect = orientedW.toFloat() / orientedH.toFloat()
        val viewAspect = surfW.toFloat() / surfH.toFloat()
        val (uvScaleX, uvScaleY) = when (scaleCode) {
            2 -> if (videoAspect > viewAspect) 1f to (videoAspect / viewAspect) else (viewAspect / videoAspect) to 1f
            else -> if (videoAspect > viewAspect) (viewAspect / videoAspect) to 1f else 1f to (videoAspect / viewAspect)
        }
        val uvOffsetX = (1f - uvScaleX) * 0.5f
        val uvOffsetY = (1f - uvScaleY) * 0.5f
        val baseline = dispW.toDouble() * dispH * 60.0
        val actual = surfW.toDouble() * surfH * targetFps
        val savings = if (baseline > 0.0) (((1.0 - actual / baseline) * 100.0).roundToInt()).coerceIn(0, 95) else 0

        return floatArrayOf(
            if (needsTranscode) 1f else 0f,
            decodeW.toFloat(),
            decodeH.toFloat(),
            surfW.toFloat(),
            surfH.toFloat(),
            targetFps,
            bitrate.toFloat(),
            uvScaleX,
            uvScaleY,
            uvOffsetX,
            uvOffsetY,
            savings.toFloat()
        )
    }

    @JvmStatic
    private external fun nativeCreateEngine(oemCode: Int, displayW: Int, displayH: Int): Long

    @JvmStatic
    private external fun nativeDestroyEngine(handle: Long)

    @JvmStatic
    private external fun nativePlanMediaProfile(
        videoW: Int,
        videoH: Int,
        rotationDeg: Int,
        videoFps: Float,
        videoBitrate: Int,
        decMaxW: Int,
        decMaxH: Int,
        decMaxFps: Float,
        decSupportsSwapped: Boolean,
        decWAlign: Int,
        decHAlign: Int,
        encMaxW: Int,
        encMaxH: Int,
        encMaxFps: Float,
        encWAlign: Int,
        encHAlign: Int,
        isHdrOrUnsupported: Boolean,
        displayW: Int,
        displayH: Int,
        oemCode: Int,
        powerCode: Int,
        scaleCode: Int
    ): FloatArray

    @JvmStatic
    private external fun nativeUpdateLifecycle(
        handle: Long,
        visible: Boolean,
        isPreview: Boolean,
        isKeyguardLocked: Boolean,
        batterySaver: Boolean,
        thermalLevel: Int,
        powerCode: Int,
        screenTargetCode: Int,
        timestampNs: Long
    ): IntArray

    @JvmStatic
    private external fun nativeShouldSubmitFrame(
        handle: Long,
        framePtsNs: Long,
        vsyncNs: Long,
        shaderAnimating: Boolean,
        decoderUpdated: Boolean
    ): Boolean

    @JvmStatic
    private external fun nativeComputeShaderParams(
        renderW: Int,
        renderH: Int,
        decodeW: Int,
        decodeH: Int,
        dimPercent: Int,
        powerCode: Int,
        fadeAlpha: Float,
        timeSec: Float
    ): FloatArray

    @JvmStatic
    private external fun nativeGetTelemetry(handle: Long): LongArray

    @JvmStatic
    private external fun nativeGenerateProceduralFrame(
        presetCode: Int,
        width: Int,
        height: Int,
        timeSec: Float
    ): ByteArray
}
