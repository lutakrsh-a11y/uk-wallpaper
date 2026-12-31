package com.uk.livewallpaper.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.view.Surface
import com.uk.livewallpaper.config.ScreenProfile
import com.uk.livewallpaper.config.ScreenProfileStore
import com.uk.livewallpaper.config.ScreenTarget
import com.uk.livewallpaper.config.SourceType
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class OptimizedImportResult(
    val success: Boolean,
    val errorReason: String?,
    val profile: ScreenProfile?,
    val optimized: Boolean,
    val outputWidth: Int,
    val outputHeight: Int,
    val outputFps: Float,
    val outputBytes: Long,
    val videoFile: File? = null,
    val thumbFile: File? = null
)

object MediaOptimizer {

    private const val MAX_STATIC_EDGE_PX = 2560
    private const val MAX_THUMB_EDGE_PX = 1280
    private const val TIMEOUT_USEC = 10_000L

    fun importAndOptimize(
        context: Context,
        uri: Uri,
        target: ScreenTarget,
        store: ScreenProfileStore,
        inspection: MediaInspectionResult,
        onProgress: (Int) -> Unit
    ): OptimizedImportResult {
        if (!inspection.valid) {
            return OptimizedImportResult(
                success = false,
                errorReason = inspection.errorReason ?: "Invalid video source",
                profile = null,
                optimized = false,
                outputWidth = 0,
                outputHeight = 0,
                outputFps = 0f,
                outputBytes = 0L
            )
        }

        val destVideo = store.videoFile(target)
        val destThumb = store.thumbFile(target)
        val tmpVideo = File(destVideo.parentFile, "${destVideo.name}.tmp")
        val tmpThumb = File(destThumb.parentFile, "${destThumb.name}.tmp")

        var outW = inspection.width
        var outH = inspection.height
        var outFps = inspection.fps.coerceIn(1f, 120f)
        var wasOptimized = false

        try {
            onProgress(5)
            if (tmpVideo.exists()) tmpVideo.delete()
            if (tmpThumb.exists()) tmpThumb.delete()

            if (!inspection.plan.needsTranscode) {
                copyUriToFile(context, uri, tmpVideo)
                onProgress(78)
                outW = inspection.width
                outH = inspection.height
                outFps = inspection.fps.coerceIn(1f, 120f)
                wasOptimized = false
            } else {
                val transcoded = transcodeVideo(
                    context = context,
                    uri = uri,
                    inspection = inspection,
                    outFile = tmpVideo,
                    onProgress = { pct -> onProgress(5 + (pct * 0.75f).roundToInt()) }
                )
                if (transcoded.success) {
                    outW = transcoded.width
                    outH = transcoded.height
                    outFps = transcoded.fps
                    wasOptimized = true
                } else {
                    // Fallback: copy original if device encoder failed unexpectedly and file is non-empty.
                    if (tmpVideo.exists()) tmpVideo.delete()
                    copyUriToFile(context, uri, tmpVideo)
                    onProgress(78)
                    outW = inspection.width
                    outH = inspection.height
                    outFps = inspection.fps.coerceIn(1f, 120f)
                    wasOptimized = false
                }
            }

            if (!tmpVideo.exists() || tmpVideo.length() == 0L) {
                throw IllegalStateException("Imported video file is empty")
            }

            if (destVideo.exists()) destVideo.delete()
            if (!tmpVideo.renameTo(destVideo)) {
                tmpVideo.copyTo(destVideo, overwrite = true)
                tmpVideo.delete()
            }

            onProgress(85)
            extractAndSaveThumbnail(context, destVideo, uri, tmpThumb)
            if (tmpThumb.exists() && tmpThumb.length() > 0L) {
                if (destThumb.exists()) destThumb.delete()
                if (!tmpThumb.renameTo(destThumb)) {
                    tmpThumb.copyTo(destThumb, overwrite = true)
                    tmpThumb.delete()
                }
            }

            onProgress(95)
            val existing = store.getProfile(target)
            val updated = existing.copy(
                target = target,
                sourceType = SourceType.VIDEO,
                videoFileName = destVideo.name,
                thumbFileName = destThumb.name,
                videoWidth = outW,
                videoHeight = outH,
                videoFps = outFps,
                optimized = wasOptimized,
                updatedAt = System.currentTimeMillis()
            )
            store.saveProfile(updated)
            onProgress(100)

            return OptimizedImportResult(
                success = true,
                errorReason = null,
                profile = updated,
                optimized = wasOptimized,
                outputWidth = outW,
                outputHeight = outH,
                outputFps = outFps,
                outputBytes = destVideo.length(),
                videoFile = destVideo,
                thumbFile = destThumb.takeIf { it.exists() }
            )
        } catch (e: Exception) {
            if (tmpVideo.exists()) tmpVideo.delete()
            if (tmpThumb.exists()) tmpThumb.delete()
            return OptimizedImportResult(
                success = false,
                errorReason = e.message ?: "Failed to import video",
                profile = null,
                optimized = false,
                outputWidth = 0,
                outputHeight = 0,
                outputFps = 0f,
                outputBytes = 0L
            )
        }
    }

    private fun copyUriToFile(context: Context, uri: Uri, dest: File) {
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IllegalStateException("Cannot open selected video stream")
    }

    private fun extractAndSaveThumbnail(
        context: Context,
        videoFile: File,
        fallbackUri: Uri,
        destThumb: File
    ) {
        val retriever = MediaMetadataRetriever()
        var bitmap: Bitmap? = null
        try {
            try {
                retriever.setDataSource(videoFile.absolutePath)
            } catch (_: Exception) {
                retriever.setDataSource(context, fallbackUri)
            }

            val edgeLimit = MAX_THUMB_EDGE_PX.coerceAtMost(MAX_STATIC_EDGE_PX)
            bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    500_000L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    edgeLimit,
                    edgeLimit
                ) ?: retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    edgeLimit,
                    edgeLimit
                )
            } else {
                retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }

            val src = bitmap ?: return
            val bounded = capBitmapEdge(src, MAX_STATIC_EDGE_PX)
            try {
                FileOutputStream(destThumb).use { out ->
                    bounded.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            } finally {
                if (bounded !== src) {
                    bounded.recycle()
                }
            }
        } catch (_: Exception) {
            // Non-fatal: warm-start procedural frame remains available if thumbnail extraction fails.
        } finally {
            bitmap?.recycle()
            runCatching { retriever.release() }
        }
    }

    internal fun capBitmapEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = max(w, h)
        if (longest <= maxEdge || longest <= 0) return bitmap
        val scale = maxEdge.toFloat() / longest.toFloat()
        val newW = (w * scale).roundToInt().coerceAtLeast(1)
        val newH = (h * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    private data class TranscodeOutcome(
        val success: Boolean,
        val width: Int,
        val height: Int,
        val fps: Float
    )

    private fun transcodeVideo(
        context: Context,
        uri: Uri,
        inspection: MediaInspectionResult,
        outFile: File,
        onProgress: (Int) -> Unit
    ): TranscodeOutcome {
        val plan = inspection.plan
        val targetFps = plan.targetFps.coerceIn(15f, 60f)
        val isRotated90Or270 = inspection.rotationDeg == 90 || inspection.rotationDeg == 270
        val orientedSrcW = if (isRotated90Or270) inspection.height else inspection.width
        val orientedSrcH = if (isRotated90Or270) inspection.width else inspection.height
        val srcIsPortrait = orientedSrcH > orientedSrcW

        var encW = alignDown16(plan.decodeW.coerceAtLeast(64))
        var encH = alignDown16(plan.decodeH.coerceAtLeast(64))
        val planIsPortrait = encH > encW

        var extraGlRotationDeg = 0
        var muxerOrientationHint = 0

        if (srcIsPortrait != planIsPortrait) {
            // Prefer encoding upright if AVC encoder supports swapped portrait/landscape dimensions;
            // otherwise encode in coded orientation with a compensating GL rotation + muxer hint.
            if (isAvcEncoderSizeSupported(encH, encW)) {
                val tmp = encW
                encW = encH
                encH = tmp
            } else {
                extraGlRotationDeg = -90
                muxerOrientationHint = 90
            }
        } else if (!isAvcEncoderSizeSupported(encW, encH)) {
            if (isAvcEncoderSizeSupported(encH, encW)) {
                val tmp = encW
                encW = encH
                encH = tmp
                extraGlRotationDeg = -90
                muxerOrientationHint = 90
            } else {
                val maxW = if (encW >= encH) 1280 else 720
                val maxH = if (encW >= encH) 720 else 1280
                val scale = min(maxW.toFloat() / encW.toFloat(), maxH.toFloat() / encH.toFloat())
                    .coerceAtMost(1f)
                encW = alignDown16((encW * scale).roundToInt())
                encH = alignDown16((encH * scale).roundToInt())
            }
        }

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var muxerTrack = -1
        var eglHelper: TranscodeEglHelper? = null

        try {
            extractor.setDataSource(context, uri, null)
            var videoTrack = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    inputFormat = fmt
                    break
                }
            }
            if (videoTrack < 0 || inputFormat == null) {
                return TranscodeOutcome(false, 0, 0, 0f)
            }
            extractor.selectTrack(videoTrack)

            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return TranscodeOutcome(false, 0, 0, 0f)
            val durationUs = if (inspection.durationMs > 0L) inspection.durationMs * 1000L else 0L

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, plan.targetBitrateBps.coerceIn(1_000_000, 25_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps.roundToInt().coerceIn(15, 60))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            eglHelper = TranscodeEglHelper(inputSurface, encW, encH, extraGlRotationDeg)

            decoder = MediaCodec.createDecoderByType(inputMime)
            decoder.configure(inputFormat, eglHelper.decoderSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (muxerOrientationHint != 0) {
                muxer.setOrientationHint(muxerOrientationHint)
            }

            val decoderBufInfo = MediaCodec.BufferInfo()
            val encoderBufInfo = MediaCodec.BufferInfo()
            var extractorDone = false
            var decoderDone = false
            var encoderDone = false
            var lastEncodedPtsUs = Long.MIN_VALUE
            val minFrameDeltaUs = (1_000_000.0 / targetFps.toDouble()).toLong().coerceAtLeast(16_000L)

            while (!encoderDone) {
                if (!extractorDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_USEC)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)
                        if (buf != null) {
                            val sampleSize = extractor.readSampleData(buf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                extractorDone = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                var decoderOutputAvailable = !decoderDone
                while (decoderOutputAvailable) {
                    val outIdx = decoder.dequeueOutputBuffer(decoderBufInfo, TIMEOUT_USEC)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            decoderOutputAvailable = false
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                        outIdx >= 0 -> {
                            val eos = (decoderBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val ptsUs = decoderBufInfo.presentationTimeUs
                            val keepFrame = decoderBufInfo.size > 0 &&
                                (lastEncodedPtsUs == Long.MIN_VALUE || (ptsUs - lastEncodedPtsUs) >= (minFrameDeltaUs - 2_000L))

                            decoder.releaseOutputBuffer(outIdx, keepFrame)
                            if (keepFrame) {
                                eglHelper.awaitNewImageAndDraw(ptsUs * 1000L)
                                lastEncodedPtsUs = ptsUs
                                if (durationUs > 0L) {
                                    val pct = ((ptsUs.toFloat() / durationUs.toFloat()) * 100f)
                                        .roundToInt()
                                        .coerceIn(0, 98)
                                    onProgress(pct)
                                }
                            }
                            if (eos) {
                                encoder.signalEndOfInputStream()
                                decoderDone = true
                                decoderOutputAvailable = false
                            }
                        }
                        else -> decoderOutputAvailable = false
                    }
                }

                var encoderOutputAvailable = true
                while (encoderOutputAvailable) {
                    val encIdx = encoder.dequeueOutputBuffer(encoderBufInfo, TIMEOUT_USEC)
                    when {
                        encIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            encoderOutputAvailable = false
                        }
                        encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerTrack = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        encIdx >= 0 -> {
                            val encodedBuf = encoder.getOutputBuffer(encIdx)
                            if (encodedBuf != null && encoderBufInfo.size > 0 &&
                                (encoderBufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted
                            ) {
                                encodedBuf.position(encoderBufInfo.offset)
                                encodedBuf.limit(encoderBufInfo.offset + encoderBufInfo.size)
                                muxer.writeSampleData(muxerTrack, encodedBuf, encoderBufInfo)
                            }
                            val eos = (encoderBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder.releaseOutputBuffer(encIdx, false)
                            if (eos) {
                                encoderDone = true
                                encoderOutputAvailable = false
                            }
                        }
                        else -> encoderOutputAvailable = false
                    }
                }
            }

            onProgress(100)
            return TranscodeOutcome(
                success = muxerStarted && outFile.exists() && outFile.length() > 0L,
                width = encW,
                height = encH,
                fps = targetFps
            )
        } catch (_: Throwable) {
            return TranscodeOutcome(false, 0, 0, 0f)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { eglHelper?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun alignDown16(v: Int): Int = ((v / 16) * 16).coerceAtLeast(16)

    private fun isAvcEncoderSizeSupported(w: Int, h: Int): Boolean {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) {
                    continue
                }
                val vc = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities ?: continue
                if (vc.isSizeSupported(w, h)) return true
            }
            false
        } catch (_: Throwable) {
            true
        }
    }

    private class TranscodeEglHelper(
        encoderSurface: Surface,
        private val outW: Int,
        private val outH: Int,
        private val extraRotationDeg: Int
    ) : SurfaceTexture.OnFrameAvailableListener {

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        private val frameLock = Object()
        private var frameAvailable = false

        private var oesTexId = 0
        private var surfaceTexture: SurfaceTexture
        val decoderSurface: Surface

        private var program = 0
        private var aPosLoc = 0
        private var aTexLoc = 0
        private var uTexMatrixLoc = 0
        private val stMatrix = FloatArray(16)
        private val rotMatrix = FloatArray(16).apply {
            Matrix.setIdentityM(this, 0)
            if (extraRotationDeg != 0) {
                Matrix.translateM(this, 0, 0.5f, 0.5f, 0f)
                Matrix.rotateM(this, 0, extraRotationDeg.toFloat(), 0f, 0f, 1f)
                Matrix.translateM(this, 0, -0.5f, -0.5f, 0f)
            }
        }
        private val finalTexMatrix = FloatArray(16)
        private val quadBuffer: FloatBuffer

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw IllegalStateException("eglInitialize failed")
            }

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0 || configs[0] == null
            ) {
                throw IllegalStateException("eglChooseConfig failed")
            }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw IllegalStateException("eglCreateContext failed")
            }

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException("eglCreateWindowSurface failed")
            }

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw IllegalStateException("eglMakeCurrent failed")
            }

            val quadData = floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            )
            quadBuffer = ByteBuffer.allocateDirect(quadData.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(quadData)
                    position(0)
                }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            oesTexId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            program = buildProgram()
            aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
            aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
            uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")

            surfaceTexture = SurfaceTexture(oesTexId)
            surfaceTexture.setOnFrameAvailableListener(this)
            decoderSurface = Surface(surfaceTexture)
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            synchronized(frameLock) {
                frameAvailable = true
                frameLock.notifyAll()
            }
        }

        fun awaitNewImageAndDraw(ptsNs: Long) {
            synchronized(frameLock) {
                val deadline = System.currentTimeMillis() + 2000L
                while (!frameAvailable) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) break
                    frameLock.wait(remaining)
                }
                frameAvailable = false
            }

            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(stMatrix)
            if (extraRotationDeg != 0) {
                Matrix.multiplyMM(finalTexMatrix, 0, stMatrix, 0, rotMatrix, 0)
            } else {
                System.arraycopy(stMatrix, 0, finalTexMatrix, 0, 16)
            }

            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, finalTexMatrix, 0)

            quadBuffer.position(0)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
            GLES20.glEnableVertexAttribArray(aPosLoc)

            quadBuffer.position(2)
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
            GLES20.glEnableVertexAttribArray(aTexLoc)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(aPosLoc)
            GLES20.glDisableVertexAttribArray(aTexLoc)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            runCatching { decoderSurface.release() }
            runCatching { surfaceTexture.release() }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (oesTexId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                oesTexId = 0
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglSurface = EGL14.EGL_NO_SURFACE
            eglContext = EGL14.EGL_NO_CONTEXT
        }

        private fun buildProgram(): Int {
            val vsSrc = """
                attribute vec4 aPosition;
                attribute vec2 aTexCoord;
                uniform mat4 uTexMatrix;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                }
            """.trimIndent()
            val fsSrc = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTexCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTexCoord);
                }
            """.trimIndent()
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            return prog
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            return shader
        }

        companion object {
            private const val EGL_RECORDABLE_ANDROID = 0x3142
        }
    }
}
