// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper.capture

import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import org.teleset.protocol.SessionConfig
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures the controlled phone's screen and encodes it as H.264.
 *
 * Frames go VirtualDisplay -> [GlPipeline] -> hardware encoder. The GPU stage lets a still
 * picture be sent again as a sharp keyframe; if it can't start, the VirtualDisplay feeds the
 * encoder directly and the picture is only as sharp as the motion frames.
 */
class ScreenEncoder(
    private val sink: VideoSink,
    private val config: SessionConfig,
    private val source: ScreenSource,
) {
    private val stopped = AtomicBoolean(false)
    private var thread: Thread? = null
    private val outputStats = OutputStats()

    @Volatile private var codec: MediaCodec? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var inputSurface: Surface? = null
    @Volatile private var pipeline: GlPipeline? = null

    /**
     * True while the bitrate controller has found a slow link (mobile data, weak Wi-Fi): the
     * picture then gets softer instead of late. See [applyLinkSpeed].
     */
    @Volatile private var slowLink = config.bitrate < SLOW_LINK_BPS

    var screenWidth = 1080; private set
    var screenHeight = 2400; private set
    var videoWidth = 1080; private set
    var videoHeight = 2400; private set

    fun start() {
        source.screenSize().let { (w, h) ->
            screenWidth = w
            screenHeight = h
        }
        val (vW, vH) = computeDimensions(screenWidth, screenHeight, config.maxSize)
        videoWidth = vW
        videoHeight = vH

        thread = Thread({ runEncoder() }, "teleset-screen-encoder").apply {
            isDaemon = true
            start()
        }
    }

    fun requestKeyFrame() {
        val c = codec ?: return
        try {
            val bundle = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            c.setParameters(bundle)
        } catch (e: Exception) {
            Log.w(TAG, "could not request keyframe: ${e.message}")
        }
    }

    fun setBitrate(bitsPerSecond: Int) {
        val c = codec ?: return
        try {
            val bundle = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitsPerSecond)
            }
            c.setParameters(bundle)
        } catch (e: Exception) {
            Log.w(TAG, "could not set bitrate: ${e.message}")
        }
        val slow = bitsPerSecond < SLOW_LINK_BPS
        if (slow != slowLink) {
            slowLink = slow
            applyLinkSpeed()
        }
    }

    /**
     * On a slow link: no quality ceiling (so a low bitrate target really sends less, as a softer
     * picture), at most ~30 frames a second, and no "sharp refresh" keyframe after the picture
     * stops (a big burst a slow link can't carry). On a fast link: all three back.
     */
    private fun applyLinkSpeed() {
        val slow = slowLink
        pipeline?.minFrameIntervalNs = if (slow) SLOW_LINK_FRAME_NS else 0L
        val c = codec ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                c.setParameters(Bundle().apply {
                    putInt(MediaFormat.KEY_VIDEO_QP_I_MAX, if (slow) QP_NO_CEILING else QP_I_MAX)
                    putInt(MediaFormat.KEY_VIDEO_QP_P_MAX, if (slow) QP_NO_CEILING else QP_P_MAX)
                })
            }.onFailure { Log.w(TAG, "could not change the quality ceiling: ${it.message}") }
        }
        Log.i(TAG, if (slow) "slow link: softer picture, 30 fps, no sharp refresh" else "fast link: full quality")
    }

    fun stop() {
        if (stopped.getAndSet(true)) return
        runCatching { virtualDisplay?.release() }
        runCatching { pipeline?.stop() }
        runCatching { inputSurface?.release() }
        runCatching {
            codec?.stop()
            codec?.release()
        }
        thread?.interrupt()
    }

    private fun runEncoder() {
        // Same reason as the GPU stage: don't wait behind the app in front for CPU time.
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        try {
            // Announce video geometry
            sink.onVideoConfig(videoWidth, videoHeight)

            val c = openEncoder()
            codec = c
            val encoderInput = inputSurface ?: throw IllegalStateException("encoder has no input surface")

            val captureTarget = startGpuStage(encoderInput)
            virtualDisplay = source.createDisplay(videoWidth, videoHeight, captureTarget)

            val bufferInfo = MediaCodec.BufferInfo()
            var codecConfigBuffer: ByteArray? = null

            while (!stopped.get()) {
                val index = c.dequeueOutputBuffer(bufferInfo, 10_000)
                if (index >= 0) {
                    val encodedUs = System.nanoTime() / 1000
                    val outputBuffer = c.getOutputBuffer(index)
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            val cfg = ByteArray(bufferInfo.size)
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.get(cfg)
                            codecConfigBuffer = cfg
                        } else {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                            val payloadToSend: ByteBuffer
                            if (isKey) {
                                val cfg = codecConfigBuffer
                                val hasSps = isSps(outputBuffer)
                                if (!hasSps && cfg != null) {
                                    val combined = ByteBuffer.allocateDirect(cfg.size + bufferInfo.size)
                                    combined.put(cfg)
                                    combined.put(outputBuffer)
                                    combined.flip()
                                    payloadToSend = combined
                                } else {
                                    payloadToSend = outputBuffer
                                }
                            } else {
                                payloadToSend = outputBuffer
                            }

                            // The capture time: the presentation time the frame was drawn with.
                            val ptsUs = if (bufferInfo.presentationTimeUs > 0) {
                                bufferInfo.presentationTimeUs
                            } else {
                                SystemClock.elapsedRealtimeNanos() / 1000
                            }

                            sink.onFrame(isKey, ptsUs, encodedUs, payloadToSend)
                            outputStats.record(bufferInfo.size, isKey, ptsUs)
                        }
                    }
                    c.releaseOutputBuffer(index, false)
                }
            }
        } catch (e: Exception) {
            if (!stopped.get()) {
                Log.e(TAG, "screen encoder exception: ${e.message}", e)
                sink.onError("encoder failed: ${e.message ?: e.javaClass.simpleName}")
            }
        } finally {
            stop()
        }
    }

    /**
     * Starts the GPU stage and returns the surface the VirtualDisplay should draw into. If the
     * stage can't start (no EGL, or an unusual device), returns the encoder's input directly.
     */
    private fun startGpuStage(encoderInput: Surface): Surface {
        return try {
            val stage = GlPipeline(encoderInput, videoWidth, videoHeight, StillKnobs.load()) {
                // The sharp-refresh keyframe is a big burst: skip it while the link is slow.
                if (!slowLink) requestKeyFrame()
            }
            stage.start()
            pipeline = stage
            if (slowLink) stage.minFrameIntervalNs = SLOW_LINK_FRAME_NS
            Log.i(TAG, "GPU stage running: sharp refresh enabled")
            stage.captureSurface
        } catch (e: Exception) {
            Log.w(TAG, "GPU stage unavailable, encoding straight from the display: ${e.message}")
            runCatching { pipeline?.stop() }
            pipeline = null
            encoderInput
        }
    }

    /**
     * Configures and starts the H.264 encoder. The controller asks for its own refresh rate
     * (for example 120 Hz), and not every encoder can run that rate at this size. If the
     * encoder refuses a rate, step down (120 -> 60 -> 30) rather than ending the session.
     */
    private fun openEncoder(): MediaCodec {
        var lastError: Exception? = null
        for (fps in listOf(config.maxFps, 60, 30).map { it.coerceAtLeast(15) }.distinct()) {
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                val name = c.codecInfo.name
                val qualcomm = name.startsWith("c2.qti") || name.startsWith("OMX.qcom")
                val caps = c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val intraRefresh = caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_IntraRefresh)
                // Constant bitrate spends the budget on detail; variable bitrate can leave motion frames
                // starved, which is what makes a scrolling picture look blurred.
                val cbr = caps.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate)
                    if (cbr) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    // Intra refresh spreads the periodic intra blocks over many frames instead of
                    // one large keyframe burst. Without it, a short keyframe interval is kept.
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, if (intraRefresh) 30 else 5)
                    if (intraRefresh) setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, INTRA_REFRESH_FRAMES)
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    // A quality ceiling: fast motion still keeps text and edges sharp, because the
                    // encoder can't pick a coarse quantizer just to hit the bitrate.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, if (slowLink) QP_NO_CEILING else QP_I_MAX)
                        setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, if (slowLink) QP_NO_CEILING else QP_P_MAX)
                    }
                    // Qualcomm encoders have a vendor switch that drops their output queue.
                    if (qualcomm) setInteger("vendor.qti-ext-enc-low-latency.enable", 1)
                }
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = c.createInputSurface()
                c.start()
                Log.i(TAG, "encoder $name started at $fps fps, intra-refresh=$intraRefresh, cbr=$cbr")
                return c
            } catch (e: Exception) {
                Log.w(TAG, "encoder refused $fps fps: ${e.message ?: e.javaClass.simpleName}")
                lastError = e
                runCatching { inputSurface?.release() }
                inputSurface = null
                runCatching { c.release() }
            }
        }
        throw lastError ?: IllegalStateException("no usable encoder configuration")
    }

    private fun isSps(buffer: ByteBuffer): Boolean {
        val pos = buffer.position()
        if (buffer.remaining() < 5) return false
        val b0 = buffer.get(pos)
        val b1 = buffer.get(pos + 1)
        val b2 = buffer.get(pos + 2)
        val b3 = buffer.get(pos + 3)

        val nalHeaderIndex = when {
            b0 == 0.toByte() && b1 == 0.toByte() && b2 == 0.toByte() && b3 == 1.toByte() -> pos + 4
            b0 == 0.toByte() && b1 == 0.toByte() && b2 == 1.toByte() -> pos + 3
            else -> return false
        }
        if (nalHeaderIndex >= buffer.limit()) return false
        val nalType = (buffer.get(nalHeaderIndex).toInt() and 0x1F)
        return nalType == 7
    }

    /**
     * Summarises encoder output every couple of seconds: frame size, keyframe bursts, and how long
     * a frame takes from capture to coming out of the encoder. Lets latency be traced to a stage.
     */
    private class OutputStats {
        private var windowStartUs = 0L
        private var frames = 0
        private var bytes = 0L
        private var keys = 0
        private var keyBytes = 0L
        private var latencySumUs = 0L
        private var latencyMaxUs = 0L
        private var latencyCount = 0

        fun record(size: Int, key: Boolean, captureUs: Long) {
            val nowUs = System.nanoTime() / 1000
            if (windowStartUs == 0L) windowStartUs = nowUs
            frames++
            bytes += size
            if (key) {
                keys++
                keyBytes += size
            }
            if (captureUs > 0) {
                val latencyUs = nowUs - captureUs
                latencySumUs += latencyUs
                latencyMaxUs = maxOf(latencyMaxUs, latencyUs)
                latencyCount++
            }
            val windowUs = nowUs - windowStartUs
            if (windowUs >= WINDOW_US) {
                val fps = frames * 1_000_000.0 / windowUs
                val avgKb = bytes / 1024.0 / frames
                val keyKb = if (keys > 0) keyBytes / 1024.0 / keys else 0.0
                val latencyAvgMs = if (latencyCount > 0) latencySumUs / 1000.0 / latencyCount else 0.0
                Log.i(
                    TAG,
                    "encoder %.1f fps, %.1f KB/frame, %d keyframes (%.0f KB each), capture-to-output %.1f ms avg %.1f ms max"
                        .format(fps, avgKb, keys, keyKb, latencyAvgMs, latencyMaxUs / 1000.0),
                )
                windowStartUs = nowUs
                frames = 0
                bytes = 0L
                keys = 0
                keyBytes = 0L
                latencySumUs = 0L
                latencyMaxUs = 0L
                latencyCount = 0
            }
        }
    }

    companion object {
        private const val TAG = "teleset-screen-encoder"
        private const val WINDOW_US = 2_000_000L
        /** Frames over which intra refresh sweeps the whole picture once. */
        private const val INTRA_REFRESH_FRAMES = 60
        /** Quantizer ceilings (lower is sharper; H.264 ranges 0-51). */
        private const val QP_I_MAX = 26
        private const val QP_P_MAX = 30
        /** H.264's coarsest quantizer: no quality ceiling at all. */
        private const val QP_NO_CEILING = 51
        /** Below this bitrate target the link counts as slow. */
        private const val SLOW_LINK_BPS = 6_000_000
        /** ~30 frames a second on a slow link. */
        private const val SLOW_LINK_FRAME_NS = 33_333_333L

        fun computeDimensions(screenWidth: Int, screenHeight: Int, maxSize: Int): Pair<Int, Int> {
            val major = maxOf(screenWidth, screenHeight)
            if (major <= maxSize) {
                return (screenWidth and -8) to (screenHeight and -8)
            }
            val scale = maxSize.toFloat() / major.toFloat()
            val w = ((screenWidth * scale).toInt() and -8).coerceAtLeast(8)
            val h = ((screenHeight * scale).toInt() and -8).coerceAtLeast(8)
            return w to h
        }
    }
}
