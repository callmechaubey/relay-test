// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controller

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * When one frame passed each stage, in microseconds on this phone's monotonic clock.
 * [captureUs] is the frame's capture time and doubles as its identity.
 */
data class FrameTiming(val captureUs: Long, val encodedUs: Long, val enqueuedUs: Long, val completeUs: Long)

/**
 * Hardware H.264 decoding straight onto a Surface, tuned for latency:
 *
 * * picks a hardware decoder that advertises low-latency mode, and turns it on;
 * * frames are handed over as soon as the network delivers them (no buffering);
 * * each decoded frame is rendered the moment it's ready, never scheduled.
 *
 * [submit] is called on the network thread; codec callbacks run on a dedicated
 * high-priority thread. Frames arriving before a Surface or keyframe exist are
 * dropped until a keyframe (which carries SPS/PPS) can start the decoder.
 */
class VideoDecoder(private val listener: Listener) {

    interface Listener {
        /**
         * A frame was handed to the display. [renderedUs] is this phone's monotonic time at
         * that moment; the timing records every earlier stage of the same frame.
         */
        fun onFrameRendered(timing: FrameTiming, renderedUs: Long)

        /** The decoder needs a fresh keyframe (it was just (re)started or hit an error). */
        fun onNeedKeyFrame()
    }

    private class Frame(var data: ByteArray, var length: Int, var timing: FrameTiming, var key: Boolean)

    private val lock = Any()
    private val thread = HandlerThread("teleset-decoder", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var codec: MediaCodec? = null
    private val pending = ArrayDeque<Frame>()
    private val pool = ArrayDeque<Frame>()
    private val freeInputs = ArrayDeque<Int>()

    /** Timings of frames inside the codec, oldest first. The decoder outputs in the same order. */
    private val inFlight = ArrayDeque<FrameTiming>()

    fun attach(surface: Surface) {
        synchronized(lock) {
            this.surface = surface
            restart()
        }
    }

    fun detach() {
        synchronized(lock) {
            surface = null
            release()
        }
    }

    /** The stream's size changed (e.g. the other phone rotated): rebuild on the next keyframe. */
    fun setVideoSize(width: Int, height: Int) {
        synchronized(lock) {
            if (width == this.width && height == this.height) return
            this.width = width
            this.height = height
            restart()
        }
    }

    fun close() {
        detach()
        thread.quitSafely()
    }

    /** Copies one encoded frame for decoding. [data] is only valid during this call. */
    fun submit(keyFrame: Boolean, timing: FrameTiming, data: ByteBuffer) {
        synchronized(lock) {
            if (codec == null) {
                if (!keyFrame || !tryStart(data)) return
            }
            val len = data.remaining()
            val frame = pool.removeFirstOrNull() ?: Frame(ByteArray(len), 0, timing, false)
            if (frame.data.size < len) frame.data = ByteArray(len + len / 4)
            data.get(frame.data, 0, len)
            frame.length = len
            frame.timing = timing
            frame.key = keyFrame
            pending.addLast(frame)
            feed()
        }
    }

    // ---- internals (all under `lock`) -----------------------------------------

    private fun restart() {
        release()
        // Nothing decodes until the next keyframe; ask for one now instead of waiting.
        if (surface != null && width > 0) listener.onNeedKeyFrame()
    }

    private fun release() {
        codec?.let { c -> runCatching { c.stop() }; runCatching { c.release() } }
        codec = null
        freeInputs.clear()
        inFlight.clear()
        while (pending.isNotEmpty()) pool.addLast(pending.removeFirst())
    }

    /** Starts the decoder from a keyframe's SPS/PPS. */
    private fun tryStart(keyFrame: ByteBuffer): Boolean {
        val target = surface ?: return false
        if (width <= 0 || height <= 0) return false
        val bytes = ByteArray(keyFrame.remaining()).also { keyFrame.duplicate().get(it) }
        val (sps, pps) = AnnexB.parameterSets(bytes) ?: return false

        val info = pickDecoder() ?: return false
        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, 240)
            if (info.getCapabilitiesForType(MIME).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            // Qualcomm decoders have a vendor switch that removes their output queue.
            if (info.name.startsWith("c2.qti") || info.name.startsWith("OMX.qcom")) {
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            }
        }
        return try {
            val c = MediaCodec.createByCodecName(info.name)
            c.setCallback(callback, handler)
            c.configure(format, target, null, 0)
            c.start()
            codec = c
            Log.i(TAG, "decoder ${info.name} ${width}x$height")
            true
        } catch (e: Exception) {
            Log.e(TAG, "could not start decoder", e)
            release()
            false
        }
    }

    private fun feed() {
        val c = codec ?: return
        while (pending.isNotEmpty() && freeInputs.isNotEmpty()) {
            val frame = pending.removeFirst()
            val index = freeInputs.removeFirst()
            try {
                val buf = c.getInputBuffer(index) ?: continue
                buf.clear()
                if (buf.capacity() < frame.length) {
                    Log.w(TAG, "frame of ${frame.length} bytes exceeds input buffer; dropping")
                    c.queueInputBuffer(index, 0, 0, frame.timing.captureUs, 0)
                    listener.onNeedKeyFrame()
                } else {
                    buf.put(frame.data, 0, frame.length)
                    val flags = if (frame.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    c.queueInputBuffer(index, 0, frame.length, frame.timing.captureUs, flags)
                    inFlight.addLast(frame.timing)
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "decoder rejected input", e)
            } finally {
                pool.addLast(frame)
            }
        }
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            synchronized(lock) {
                if (codec !== this@VideoDecoder.codec) return
                freeInputs.addLast(index)
                feed()
            }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            var timing: FrameTiming? = null
            synchronized(lock) {
                if (codec !== this@VideoDecoder.codec) return
                // Render now: no timestamp-based scheduling, no queue.
                runCatching { codec.releaseOutputBuffer(index, true) }
                if (info.size > 0) {
                    // Output keeps input order; drop any timings for frames the decoder skipped.
                    while (inFlight.isNotEmpty() && inFlight.first().captureUs != info.presentationTimeUs) {
                        inFlight.removeFirst()
                    }
                    timing = inFlight.removeFirstOrNull()
                }
            }
            timing?.let { listener.onFrameRendered(it, System.nanoTime() / 1000) }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "decoder error", e)
            synchronized(lock) {
                if (codec === this@VideoDecoder.codec) restart()
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
    }

    companion object {
        private const val TAG = "teleset-decoder"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        /** Prefers a hardware decoder with low-latency support, then any hardware one. */
        fun pickDecoder(): MediaCodecInfo? {
            val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) }
            }
            fun lowLatency(i: MediaCodecInfo) = runCatching {
                i.getCapabilitiesForType(MIME).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            }.getOrDefault(false)
            return candidates.firstOrNull { it.isHardwareAccelerated && lowLatency(it) }
                ?: candidates.firstOrNull { it.isHardwareAccelerated }
                ?: candidates.firstOrNull()
        }
    }
}
