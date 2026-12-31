package com.uk.livewallpaper.media

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import com.uk.livewallpaper.config.PowerProfile
import com.uk.livewallpaper.config.ScaleMode
import com.uk.livewallpaper.nativeengine.UkNativeEngine
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

data class MediaPlanResult(
    val needsTranscode: Boolean,
    val decodeW: Int,
    val decodeH: Int,
    val renderSurfaceW: Int,
    val renderSurfaceH: Int,
    val targetFps: Float,
    val targetBitrateBps: Int,
    val uvScaleX: Float,
    val uvScaleY: Float,
    val uvOffsetX: Float,
    val uvOffsetY: Float,
    val gpuSavingsPct: Int
)

data class MediaInspectionResult(
    val valid: Boolean,
    val errorReason: String?,
    val width: Int,
    val height: Int,
    val rotationDeg: Int,
    val fps: Float,
    val bitrate: Int,
    val durationMs: Long,
    val mimeType: String,
    val isHdr: Boolean,
    val plan: MediaPlanResult
)

internal data class CodecCaps(
    val found: Boolean,
    val maxW: Int,
    val maxH: Int,
    val maxFps: Float,
    val supportsSwapped: Boolean,
    val wAlign: Int,
    val hAlign: Int
)

object MediaPreflight {

    fun inspect(
        context: Context,
        uri: Uri,
        displayW: Int,
        displayH: Int,
        oemCode: Int,
        powerProfile: PowerProfile,
        scaleMode: ScaleMode
    ): MediaInspectionResult {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            return inspectExtractor(
                extractor = extractor,
                displayW = displayW,
                displayH = displayH,
                oemCode = oemCode,
                powerProfile = powerProfile,
                scaleMode = scaleMode
            )
        } catch (e: Exception) {
            val fallbackPlan = defaultPlan(displayW, displayH)
            return MediaInspectionResult(
                valid = false,
                errorReason = e.message ?: "Unable to read media source",
                width = 0,
                height = 0,
                rotationDeg = 0,
                fps = 0f,
                bitrate = 0,
                durationMs = 0L,
                mimeType = "",
                isHdr = false,
                plan = fallbackPlan
            )
        } finally {
            runCatching { extractor.release() }
        }
    }

    fun planForFile(
        context: Context,
        file: File?,
        videoW: Int,
        videoH: Int,
        videoFps: Float,
        displayW: Int,
        displayH: Int,
        oemCode: Int,
        powerProfile: PowerProfile,
        scaleMode: ScaleMode
    ): MediaPlanResult {
        var codedW = videoW
        var codedH = videoH
        var rotationDeg = 0
        var fps = if (videoFps > 0f) videoFps else 30f
        var bitrate = 0
        var mime = MediaFormat.MIMETYPE_VIDEO_AVC
        var isHdr = false

        if (file != null && file.exists() && file.length() > 0L && (codedW <= 0 || codedH <= 0)) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                val trackIndex = findVideoTrack(extractor)
                if (trackIndex >= 0) {
                    val format = extractor.getTrackFormat(trackIndex)
                    mime = format.getString(MediaFormat.KEY_MIME) ?: mime
                    codedW = getIntCompat(format, MediaFormat.KEY_WIDTH, codedW)
                    codedH = getIntCompat(format, MediaFormat.KEY_HEIGHT, codedH)
                    rotationDeg = normalizeRotation(getIntCompat(format, MediaFormat.KEY_ROTATION, 0))
                    bitrate = getIntCompat(format, MediaFormat.KEY_BIT_RATE, 0)
                    val fmtFps = extractFps(extractor, trackIndex, format)
                    if (fmtFps > 0f) fps = fmtFps
                    isHdr = detectHdr(format, mime)
                }
            } catch (_: Exception) {
                // Keep provided dimensions/defaults if local extraction fails (e.g. JVM unit test)
            } finally {
                runCatching { extractor.release() }
            }
        } else if (file != null && file.exists() && file.length() > 0L) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                val trackIndex = findVideoTrack(extractor)
                if (trackIndex >= 0) {
                    val format = extractor.getTrackFormat(trackIndex)
                    mime = format.getString(MediaFormat.KEY_MIME) ?: mime
                    rotationDeg = normalizeRotation(getIntCompat(format, MediaFormat.KEY_ROTATION, 0))
                    bitrate = getIntCompat(format, MediaFormat.KEY_BIT_RATE, 0)
                    isHdr = detectHdr(format, mime)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { extractor.release() }
            }
        }

        val safeW = if (codedW > 0) codedW else displayW.coerceAtLeast(720)
        val safeH = if (codedH > 0) codedH else displayH.coerceAtLeast(1280)
        val decCaps = queryDecoderCaps(mime, safeW, safeH)
        val encCaps = queryEncoderCaps(MediaFormat.MIMETYPE_VIDEO_AVC)
        val unsupportedCodec = isUnsupportedCodec(mime, decCaps)

        return invokeRustPlanner(
            videoW = safeW,
            videoH = safeH,
            rotationDeg = rotationDeg,
            videoFps = fps,
            videoBitrate = bitrate,
            decCaps = decCaps,
            encCaps = encCaps,
            isHdrOrUnsupported = isHdr || unsupportedCodec,
            displayW = displayW,
            displayH = displayH,
            oemCode = oemCode,
            powerProfile = powerProfile,
            scaleMode = scaleMode
        )
    }

    private fun inspectExtractor(
        extractor: MediaExtractor,
        displayW: Int,
        displayH: Int,
        oemCode: Int,
        powerProfile: PowerProfile,
        scaleMode: ScaleMode
    ): MediaInspectionResult {
        val trackIndex = findVideoTrack(extractor)
        if (trackIndex < 0) {
            return MediaInspectionResult(
                valid = false,
                errorReason = "No video track found in selected file",
                width = 0,
                height = 0,
                rotationDeg = 0,
                fps = 0f,
                bitrate = 0,
                durationMs = 0L,
                mimeType = "",
                isHdr = false,
                plan = defaultPlan(displayW, displayH)
            )
        }

        val format = extractor.getTrackFormat(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
        val width = getIntCompat(format, MediaFormat.KEY_WIDTH, 0)
        val height = getIntCompat(format, MediaFormat.KEY_HEIGHT, 0)
        if (width <= 0 || height <= 0 || mime.isEmpty()) {
            return MediaInspectionResult(
                valid = false,
                errorReason = "Invalid video dimensions or codec metadata",
                width = width,
                height = height,
                rotationDeg = 0,
                fps = 0f,
                bitrate = 0,
                durationMs = 0L,
                mimeType = mime,
                isHdr = false,
                plan = defaultPlan(displayW, displayH)
            )
        }

        val rotationDeg = normalizeRotation(getIntCompat(format, MediaFormat.KEY_ROTATION, 0))
        val durationUs = getLongCompat(format, MediaFormat.KEY_DURATION, 0L)
        val durationMs = (durationUs / 1000L).coerceAtLeast(0L)
        val bitrate = getIntCompat(format, MediaFormat.KEY_BIT_RATE, 0)
        val fps = extractFps(extractor, trackIndex, format)
        val isHdr = detectHdr(format, mime)

        val decCaps = queryDecoderCaps(mime, width, height)
        val encCaps = queryEncoderCaps(MediaFormat.MIMETYPE_VIDEO_AVC)
        val unsupportedCodec = isUnsupportedCodec(mime, decCaps)

        val plan = invokeRustPlanner(
            videoW = width,
            videoH = height,
            rotationDeg = rotationDeg,
            videoFps = fps,
            videoBitrate = bitrate,
            decCaps = decCaps,
            encCaps = encCaps,
            isHdrOrUnsupported = isHdr || unsupportedCodec,
            displayW = displayW,
            displayH = displayH,
            oemCode = oemCode,
            powerProfile = powerProfile,
            scaleMode = scaleMode
        )

        return MediaInspectionResult(
            valid = true,
            errorReason = null,
            width = width,
            height = height,
            rotationDeg = rotationDeg,
            fps = fps,
            bitrate = bitrate,
            durationMs = durationMs,
            mimeType = mime,
            isHdr = isHdr,
            plan = plan
        )
    }

    private fun invokeRustPlanner(
        videoW: Int,
        videoH: Int,
        rotationDeg: Int,
        videoFps: Float,
        videoBitrate: Int,
        decCaps: CodecCaps,
        encCaps: CodecCaps,
        isHdrOrUnsupported: Boolean,
        displayW: Int,
        displayH: Int,
        oemCode: Int,
        powerProfile: PowerProfile,
        scaleMode: ScaleMode
    ): MediaPlanResult {
        val raw = UkNativeEngine.planMediaProfile(
            videoW = videoW,
            videoH = videoH,
            rotationDeg = rotationDeg,
            videoFps = videoFps,
            videoBitrate = videoBitrate,
            decMaxW = decCaps.maxW,
            decMaxH = decCaps.maxH,
            decMaxFps = decCaps.maxFps,
            decSupportsSwapped = decCaps.supportsSwapped,
            decWAlign = decCaps.wAlign,
            decHAlign = decCaps.hAlign,
            encMaxW = encCaps.maxW,
            encMaxH = encCaps.maxH,
            encMaxFps = encCaps.maxFps,
            encWAlign = encCaps.wAlign,
            encHAlign = encCaps.hAlign,
            isHdrOrUnsupported = isHdrOrUnsupported,
            displayW = displayW.coerceAtLeast(1),
            displayH = displayH.coerceAtLeast(1),
            oemCode = oemCode,
            powerCode = powerProfile.code,
            scaleCode = scaleMode.code
        )
        return parsePlanArray(raw, videoW, videoH, videoFps, displayW, displayH)
    }

    internal fun parsePlanArray(
        raw: FloatArray,
        fallbackW: Int,
        fallbackH: Int,
        fallbackFps: Float,
        displayW: Int,
        displayH: Int
    ): MediaPlanResult {
        if (raw.size < 12) return defaultPlan(displayW, displayH)
        return MediaPlanResult(
            needsTranscode = raw[0] >= 0.5f,
            decodeW = raw[1].roundToInt().coerceAtLeast(2),
            decodeH = raw[2].roundToInt().coerceAtLeast(2),
            renderSurfaceW = raw[3].roundToInt().coerceAtLeast(2),
            renderSurfaceH = raw[4].roundToInt().coerceAtLeast(2),
            targetFps = raw[5].coerceIn(1f, 120f),
            targetBitrateBps = raw[6].roundToInt().coerceAtLeast(500_000),
            uvScaleX = if (raw[7] > 0f) raw[7] else 1f,
            uvScaleY = if (raw[8] > 0f) raw[8] else 1f,
            uvOffsetX = raw[9],
            uvOffsetY = raw[10],
            gpuSavingsPct = raw[11].roundToInt().coerceIn(0, 99)
        )
    }

    internal fun queryDecoderCaps(mime: String, videoW: Int, videoH: Int): CodecCaps {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var bestCaps: CodecCaps? = null
            var bestIsHardware = false

            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                if (!supportsMime(info, mime)) continue

                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val vc = caps.videoCapabilities ?: continue
                val isHardware = !isSoftwareOnlyCompat(info)

                val maxW = vc.supportedWidths.upper.coerceAtLeast(640)
                val maxH = vc.supportedHeights.upper.coerceAtLeast(480)
                val wAlign = vc.widthAlignment.coerceAtLeast(2)
                val hAlign = vc.heightAlignment.coerceAtLeast(2)

                val supportsSwapped = videoW > 0 && videoH > 0 && vc.isSizeSupported(videoH, videoW)

                val queryW = videoW.coerceIn(vc.supportedWidths.lower, maxW)
                val queryH = videoH.coerceIn(vc.supportedHeights.lower, maxH)
                val maxFps = runCatching {
                    vc.getSupportedFrameRatesFor(queryW, queryH).upper.toFloat()
                }.getOrElse {
                    vc.supportedFrameRates.upper.toFloat()
                }.coerceIn(1f, 240f)

                val candidate = CodecCaps(
                    found = true,
                    maxW = maxW,
                    maxH = maxH,
                    maxFps = maxFps,
                    supportsSwapped = supportsSwapped,
                    wAlign = wAlign,
                    hAlign = hAlign
                )

                if (bestCaps == null || (isHardware && !bestIsHardware)) {
                    bestCaps = candidate
                    bestIsHardware = isHardware
                    if (isHardware) break
                }
            }

            bestCaps ?: CodecCaps(
                found = false,
                maxW = 1920,
                maxH = 1080,
                maxFps = 60f,
                supportsSwapped = false,
                wAlign = 16,
                hAlign = 16
            )
        } catch (_: Throwable) {
            CodecCaps(
                found = false,
                maxW = 1920,
                maxH = 1080,
                maxFps = 60f,
                supportsSwapped = false,
                wAlign = 16,
                hAlign = 16
            )
        }
    }

    internal fun queryEncoderCaps(mime: String): CodecCaps {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var bestCaps: CodecCaps? = null
            var bestIsHardware = false

            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                if (!supportsMime(info, mime)) continue

                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                val vc = caps.videoCapabilities ?: continue
                val isHardware = !isSoftwareOnlyCompat(info)

                val maxW = vc.supportedWidths.upper.coerceAtLeast(640)
                val maxH = vc.supportedHeights.upper.coerceAtLeast(480)
                val maxFps = vc.supportedFrameRates.upper.toFloat().coerceIn(1f, 240f)
                val wAlign = max(16, vc.widthAlignment)
                val hAlign = max(16, vc.heightAlignment)

                val candidate = CodecCaps(
                    found = true,
                    maxW = maxW,
                    maxH = maxH,
                    maxFps = maxFps,
                    supportsSwapped = true,
                    wAlign = wAlign,
                    hAlign = hAlign
                )

                if (bestCaps == null || (isHardware && !bestIsHardware)) {
                    bestCaps = candidate
                    bestIsHardware = isHardware
                    if (isHardware) break
                }
            }

            bestCaps ?: CodecCaps(
                found = false,
                maxW = 1920,
                maxH = 1080,
                maxFps = 60f,
                supportsSwapped = true,
                wAlign = 16,
                hAlign = 16
            )
        } catch (_: Throwable) {
            CodecCaps(
                found = false,
                maxW = 1920,
                maxH = 1080,
                maxFps = 60f,
                supportsSwapped = true,
                wAlign = 16,
                hAlign = 16
            )
        }
    }

    private fun isUnsupportedCodec(mime: String, decCaps: CodecCaps): Boolean {
        if (mime.equals("video/dolby-vision", ignoreCase = true)) return true
        if (!decCaps.found) {
            // In JVM tests without Android MediaCodecList, treat standard AVC/HEVC as supported;
            // on device if MediaCodecList is populated and decoder is absent, flag transcode.
            val hasAnyCodecs = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.isNotEmpty()
            }.getOrDefault(false)
            if (hasAnyCodecs) return true
        }
        return false
    }

    private fun extractFps(extractor: MediaExtractor, trackIndex: Int, format: MediaFormat): Float {
        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            val fromInt = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrDefault(0f)
            if (fromInt > 0f) return fromInt.coerceIn(1f, 240f)
            val fromFloat = runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0f)
            if (fromFloat > 0f) return fromFloat.coerceIn(1f, 240f)
        }

        // Estimate FPS from sample timestamps when KEY_FRAME_RATE is omitted.
        return try {
            extractor.selectTrack(trackIndex)
            val timestamps = ArrayList<Long>(60)
            var count = 0
            while (count < 60) {
                val sampleTime = extractor.sampleTime
                if (sampleTime < 0L) break
                timestamps.add(sampleTime)
                count++
                if (!extractor.advance()) break
            }
            extractor.unselectTrack(trackIndex)
            if (timestamps.size < 2) {
                30f
            } else {
                val sorted = timestamps.distinct().sorted()
                if (sorted.size < 2) {
                    30f
                } else {
                    val deltas = ArrayList<Long>(sorted.size - 1)
                    for (i in 1 until sorted.size) {
                        val d = sorted[i] - sorted[i - 1]
                        if (d in 2_000L..500_000L) {
                            deltas.add(d)
                        }
                    }
                    if (deltas.isEmpty()) {
                        30f
                    } else {
                        deltas.sort()
                        val medianDeltaUs = deltas[deltas.size / 2]
                        (1_000_000f / medianDeltaUs.toFloat()).coerceIn(1f, 240f)
                    }
                }
            }
        } catch (_: Exception) {
            30f
        }
    }

    private fun detectHdr(format: MediaFormat, mime: String): Boolean {
        if (mime.equals("video/dolby-vision", ignoreCase = true)) return true
        val transfer = getIntCompat(format, MediaFormat.KEY_COLOR_TRANSFER, -1)
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
            return true
        }
        val standard = getIntCompat(format, MediaFormat.KEY_COLOR_STANDARD, -1)
        if (standard == MediaFormat.COLOR_STANDARD_BT2020) {
            return true
        }
        val profile = getIntCompat(format, MediaFormat.KEY_PROFILE, -1)
        if (profile >= 0) {
            if (mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)) {
                if (profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
                ) {
                    return true
                }
            } else if (mime.equals(MediaFormat.MIMETYPE_VIDEO_VP9, ignoreCase = true)) {
                if (profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2 ||
                    profile == MediaCodecInfo.CodecProfileLevel.VP9Profile3 ||
                    profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR ||
                    profile == MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR
                ) {
                    return true
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                mime.equals(MediaFormat.MIMETYPE_VIDEO_AV1, ignoreCase = true)
            ) {
                if (profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 ||
                    profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10 ||
                    profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun findVideoTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) return i
        }
        return -1
    }

    private fun supportsMime(info: MediaCodecInfo, mime: String): Boolean =
        info.supportedTypes.any { it.equals(mime, ignoreCase = true) }

    private fun isSoftwareOnlyCompat(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isSoftwareOnly
        }
        val name = info.name.lowercase()
        return name.startsWith("omx.google.") ||
            name.startsWith("c2.android.") ||
            name.contains(".sw.") ||
            name.contains("ffmpeg")
    }

    private fun getIntCompat(format: MediaFormat, key: String, default: Int): Int =
        if (format.containsKey(key)) {
            runCatching { format.getInteger(key) }.getOrDefault(default)
        } else {
            default
        }

    private fun getLongCompat(format: MediaFormat, key: String, default: Long): Long =
        if (format.containsKey(key)) {
            runCatching { format.getLong(key) }.getOrDefault(default)
        } else {
            default
        }

    private fun normalizeRotation(deg: Int): Int = ((deg % 360) + 360) % 360

    private fun defaultPlan(displayW: Int, displayH: Int): MediaPlanResult {
        val w = displayW.coerceIn(720, 1920)
        val h = displayH.coerceIn(1080, 2560)
        return MediaPlanResult(
            needsTranscode = false,
            decodeW = w,
            decodeH = h,
            renderSurfaceW = w,
            renderSurfaceH = h,
            targetFps = 30f,
            targetBitrateBps = 8_000_000,
            uvScaleX = 1f,
            uvScaleY = 1f,
            uvOffsetX = 0f,
            uvOffsetY = 0f,
            gpuSavingsPct = 20
        )
    }
}
