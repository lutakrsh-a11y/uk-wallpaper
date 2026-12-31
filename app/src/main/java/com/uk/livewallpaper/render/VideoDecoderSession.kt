package com.uk.livewallpaper.render

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToLong

class VideoDecoderSession(
    private val ownerId: String,
    private val priority: DecoderArbiter.Priority,
    private val outputSurface: Surface,
    private val onDecodedPts: (monotonicPtsNs: Long) -> Unit,
    private val onFallbackToWarmStart: (reason: String) -> Unit
) : DecoderArbiter.Listener {

    private val stateLock = Object()
    private val running = AtomicBoolean(false)
    @Volatile
    private var paused = true
    @Volatile
    private var targetFps: Float = 30f
    @Volatile
    private var currentFile: File? = null
    @Volatile
    private var sessionToken: Long = 0L

    private var workerThread: Thread? = null

    fun startOrUpdate(file: File, targetFps: Float, startPaused: Boolean) {
        var threadToJoin: Thread? = null
        synchronized(stateLock) {
            this.targetFps = targetFps.coerceIn(1f, 120f)
            val fileChanged = currentFile?.absolutePath != file.absolutePath ||
                currentFile?.lastModified() != file.lastModified() ||
                currentFile?.length() != file.length()
            if (!fileChanged && running.get()) {
                paused = startPaused
                stateLock.notifyAll()
                return
            }
            threadToJoin = stopLocked()
        }
        joinWorkerSafely(threadToJoin)
        synchronized(stateLock) {
            currentFile = file
            paused = startPaused
            if (!startPaused) {
                launchWorkerLocked(file)
            }
        }
    }

    fun setPaused(pause: Boolean) {
        var threadToJoin: Thread? = null
        synchronized(stateLock) {
            paused = pause
            if (!pause && !running.get()) {
                threadToJoin = workerThread
                workerThread = null
            }
            stateLock.notifyAll()
        }
        if (threadToJoin != null) {
            joinWorkerSafely(threadToJoin)
        }
        synchronized(stateLock) {
            if (!paused && !running.get()) {
                val file = currentFile
                if (file != null && file.exists() && file.length() > 0L) {
                    launchWorkerLocked(file)
                }
            }
        }
    }

    fun updateTargetFps(fps: Float) {
        targetFps = fps.coerceIn(1f, 120f)
    }

    fun stop() {
        val threadToJoin: Thread?
        synchronized(stateLock) {
            paused = true
            threadToJoin = stopLocked()
        }
        joinWorkerSafely(threadToJoin)
        synchronized(stateLock) {
            if (!running.get()) {
                DecoderArbiter.release(ownerId)
            }
        }
    }

    override fun onYieldDecoder() {
        // Preempted by a higher-priority session (e.g. system picker or in-app preview).
        // Stop and join the prior decoder thread before notifying fallback so hardware codec
        // slots are freed cleanly without INSUFFICIENT_RESOURCES contention.
        val threadToJoin: Thread?
        synchronized(stateLock) {
            paused = true
            threadToJoin = stopLocked()
        }
        joinWorkerSafely(threadToJoin)
        onFallbackToWarmStart("Decoder yielded to higher-priority preview")
    }

    private fun launchWorkerLocked(file: File) {
        if (!file.exists() || file.length() == 0L || !outputSurface.isValid) {
            onFallbackToWarmStart("Video file unavailable or surface invalid")
            return
        }
        val token = ++sessionToken
        running.set(true)
        val t = Thread({
            runDecodeLoop(file, token)
        }, "UkDecoder-$ownerId")
        t.isDaemon = true
        workerThread = t
        t.start()
    }

    private fun stopLocked(): Thread? {
        sessionToken++
        running.set(false)
        stateLock.notifyAll()
        val t = workerThread
        workerThread = null
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            return t
        }
        return null
    }

    private fun joinWorkerSafely(t: Thread?) {
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun runDecodeLoop(file: File, myToken: Long) {
        var attempt = 0
        var lastError = "Decoder unavailable"

        while (running.get() && sessionToken == myToken && attempt <= MAX_RETRIES) {
            if (waitWhilePaused(myToken)) break

            if (!DecoderArbiter.acquire(ownerId, priority, this)) {
                onFallbackToWarmStart("Higher-priority decoder active")
                break
            }

            var extractor: MediaExtractor? = null
            var codec: MediaCodec? = null
            try {
                extractor = MediaExtractor()
                extractor.setDataSource(file.absolutePath)
                var videoTrack = -1
                var format: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) {
                        videoTrack = i
                        format = fmt
                        break
                    }
                }
                if (videoTrack < 0 || format == null) {
                    lastError = "No video track found"
                    break
                }
                extractor.selectTrack(videoTrack)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: break

                codec = MediaCodec.createDecoderByType(mime)
                codec.configure(format, outputSurface, null, 0)
                codec.start()

                attempt = 0 // Reset retries once codec starts cleanly
                decodeFramesLoop(extractor, codec, myToken)
                break // Normal exit (stopped or yielded)
            } catch (ce: MediaCodec.CodecException) {
                lastError = ce.diagnosticInfo ?: ce.message ?: "CodecException"
                val canRetry = attempt < MAX_RETRIES && (
                    ce.isTransient ||
                        ce.isRecoverable ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                            ce.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCES)
                    )
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor?.release() }
                codec = null
                extractor = null
                releaseArbiterIfCurrent(myToken)

                if (!canRetry || !running.get() || sessionToken != myToken) {
                    onFallbackToWarmStart(lastError)
                    break
                }
                attempt++
                try {
                    Thread.sleep(60L * attempt)
                } catch (_: InterruptedException) {
                    break
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                lastError = t.message ?: "Decode error"
                if (attempt >= MAX_RETRIES || !running.get() || sessionToken != myToken) {
                    onFallbackToWarmStart(lastError)
                    break
                }
                attempt++
                try {
                    Thread.sleep(50L * attempt)
                } catch (_: InterruptedException) {
                    break
                }
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor?.release() }
                releaseArbiterIfCurrent(myToken)
            }
        }

        synchronized(stateLock) {
            if (sessionToken == myToken) {
                running.set(false)
                if (workerThread === Thread.currentThread()) {
                    workerThread = null
                }
            }
        }
    }

    private fun releaseArbiterIfCurrent(myToken: Long) {
        synchronized(stateLock) {
            if (sessionToken == myToken) {
                DecoderArbiter.release(ownerId)
            }
        }
    }

    private fun waitWhilePaused(myToken: Long): Boolean {
        synchronized(stateLock) {
            while (paused && running.get() && sessionToken == myToken) {
                try {
                    stateLock.wait()
                } catch (_: InterruptedException) {
                    return true
                }
            }
            return !running.get() || sessionToken != myToken
        }
    }

    private fun decodeFramesLoop(
        extractor: MediaExtractor,
        codec: MediaCodec,
        myToken: Long
    ) {
        val info = MediaCodec.BufferInfo()
        var inputEos = false
        var loopBasePtsNs = 0L
        var lastLoopPtsUs = 0L
        var wallBaseNs = 0L
        var ptsBaseUs = 0L
        var lastRenderedWallNs = 0L

        while (running.get() && sessionToken == myToken) {
            if (paused) {
                if (waitWhilePaused(myToken)) return
                // Re-anchor wall clock after resume so we don't fast-forward
                wallBaseNs = 0L
                lastRenderedWallNs = 0L
            }

            if (!inputEos) {
                val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)
                    if (buf != null) {
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                            codec.queueInputBuffer(inIdx, 0, size, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }
            }

            val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                outIdx >= 0 -> {
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val hasFrame = info.size > 0 && !paused && running.get() && sessionToken == myToken

                    if (hasFrame) {
                        val ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
                        lastLoopPtsUs = max(lastLoopPtsUs, ptsUs)

                        if (wallBaseNs == 0L || ptsUs < ptsBaseUs) {
                            wallBaseNs = System.nanoTime()
                            ptsBaseUs = ptsUs
                        }

                        val targetWallNs = wallBaseNs + (ptsUs - ptsBaseUs) * 1000L
                        var nowNs = System.nanoTime()
                        val leadNs = targetWallNs - nowNs
                        if (leadNs > 2_000_000L) {
                            val sleepMs = (leadNs / 1_000_000L).coerceAtMost(60L)
                            if (sleepMs > 0L) {
                                Thread.sleep(sleepMs)
                                nowNs = System.nanoTime()
                            }
                        }

                        val fps = targetFps.coerceIn(1f, 120f)
                        val minIntervalNs = (1_000_000_000.0 / fps.toDouble()).roundToLong()
                        val shouldRenderToSurface = lastRenderedWallNs == 0L ||
                            (nowNs - lastRenderedWallNs) >= (minIntervalNs * 82L / 100L)

                        codec.releaseOutputBuffer(outIdx, shouldRenderToSurface)
                        if (shouldRenderToSurface) {
                            lastRenderedWallNs = nowNs
                            onDecodedPts(loopBasePtsNs + ptsUs * 1000L)
                        }
                    } else {
                        codec.releaseOutputBuffer(outIdx, false)
                    }

                    if (isEos) {
                        val frameStepNs = (1_000_000_000.0 / targetFps.coerceIn(1f, 120f).toDouble()).roundToLong()
                        loopBasePtsNs += lastLoopPtsUs * 1000L + frameStepNs
                        lastLoopPtsUs = 0L
                        wallBaseNs = 0L
                        ptsBaseUs = 0L
                        inputEos = false
                        extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec.flush()
                    }
                }
            }
        }
    }

    companion object {
        private const val TIMEOUT_US = 8_000L
        private const val JOIN_TIMEOUT_MS = 350L
        private const val MAX_RETRIES = 3
    }
}
