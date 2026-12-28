// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0
//
// Adapted from the OpenGL capture path in scrcpy (Apache-2.0), modified by The Teleset authors.

package org.teleset.helper.capture

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Puts a GPU stage between the VirtualDisplay and the encoder.
 *
 * The VirtualDisplay draws into a texture; this pipeline draws that texture into the encoder's
 * input surface with an explicit timestamp. Two things that buys:
 *
 * - The picture can be drawn again on demand. When the screen stops moving, the last frame is
 *   drawn once more and [onStill] asks the encoder for a keyframe, so the mirror sharpens to full
 *   quality instead of staying at the quality of the last motion frame.
 * - Every encoded frame carries the capture time it was drawn with, so latency can be measured.
 *
 * All GL work happens on one thread, which owns the EGL context.
 */
class GlPipeline(
    private val encoderSurface: Surface,
    private val width: Int,
    private val height: Int,
    private val still: StillKnobs,
    private val onStill: () -> Unit,
) {
    /** Where the VirtualDisplay draws. Valid after [start]. */
    lateinit var captureSurface: Surface
        private set

    /** One permit per new frame from the VirtualDisplay; the render loop wakes on them. */
    private val wakeups = Semaphore(0)
    @Volatile private var running = false

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var texture = 0
    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uTexMatrix = 0
    private val matrix = FloatArray(16)
    private lateinit var surfaceTexture: SurfaceTexture
    private var thread: Thread? = null
    private var callbacks: HandlerThread? = null

    /** Interleaved x, y, u, v for a full-screen quad drawn as a triangle strip. */
    private val quad: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD.size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(QUAD)
        .also { it.position(0) }

    /** Sets up EGL and the texture on the calling thread, then starts the render thread. */
    fun start() {
        initEgl()
        makeCurrent()
        texture = createExternalTexture()
        program = createProgram()
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        // The helper's main looper is prepared but never run, so frame callbacks need a looper
        // that is actually looping: a thread of our own.
        callbacks = HandlerThread("teleset-frames").apply { start() }
        surfaceTexture = SurfaceTexture(texture).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({
                // For the latency split: when the compositor's frame reached this stage.
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    Log.d(TAG, "avail at_us=${SystemClock.uptimeMillis() * 1000}")
                }
                wakeups.release()
            }, Handler(callbacks!!.looper))
        }
        captureSurface = Surface(surfaceTexture)
        releaseCurrent()

        running = true
        thread = Thread({ renderLoop() }, "teleset-gl").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running) return
        running = false
        wakeups.release()
        runCatching { thread?.join(2_000) }
        // The render thread has ended, so the calling thread can take the context back to free it.
        runCatching {
            makeCurrent()
            GLES20.glDeleteProgram(program)
            GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            releaseCurrent()
        }
        runCatching { surfaceTexture.release() }
        runCatching { callbacks?.quitSafely() }
        runCatching { captureSurface.release() }
        runCatching {
            EGL14.eglDestroySurface(display, eglSurface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }

    /**
     * Shortest time between two drawn frames; 0 draws every frame. On a slow link this caps the
     * frame rate (for example ~30 fps), always drawing the newest picture when the time is up.
     */
    @Volatile var minFrameIntervalNs = 0L

    private fun renderLoop() {
        // In the app (assisted mode) this thread otherwise gets background CPU time while another
        // app plays video in front, which added tens of ms per frame.
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        makeCurrent()
        var lastFrameNs = System.nanoTime()
        var pending = false
        var stillSent = true
        var lastStillNs = System.nanoTime() - still.gapNs
        var newFrames = 0
        var stills = 0
        var reportAt = System.nanoTime() + REPORT_NS
        try {
            while (running) {
                val interval = minFrameIntervalNs
                val waitMs = if (pending && interval > 0) {
                    ((interval - (System.nanoTime() - lastFrameNs)) / 1_000_000).coerceIn(1, POLL_MS)
                } else {
                    POLL_MS
                }
                if (wakeups.tryAcquire(waitMs, TimeUnit.MILLISECONDS)) pending = true
                if (pending && (interval <= 0 || System.nanoTime() - lastFrameNs >= interval)) {
                    pending = false
                    wakeups.drainPermits()
                    surfaceTexture.updateTexImage()
                    surfaceTexture.getTransformMatrix(matrix)
                    draw(surfaceTexture.timestamp)
                    if (Log.isLoggable(TAG, Log.DEBUG)) {
                        Log.d(TAG, "drawn at_us=${SystemClock.uptimeMillis() * 1000}")
                    }
                    lastFrameNs = System.nanoTime()
                    stillSent = false
                    newFrames++
                } else if (!pending && still.enabled && !stillSent && System.nanoTime() - lastFrameNs >= still.afterNs &&
                    System.nanoTime() - lastStillNs >= still.gapNs
                ) {
                    // The picture stopped changing: send it once more as a keyframe, so it sharpens.
                    Log.i(TAG, "still keyframe")
                    onStill()
                    draw(System.nanoTime())
                    stillSent = true
                    lastStillNs = System.nanoTime()
                    stills++
                }
                if (System.nanoTime() >= reportAt) {
                    Log.i(TAG, "gl new_frames=$newFrames still_redraws=$stills")
                    newFrames = 0
                    stills = 0
                    reportAt += REPORT_NS
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.e(TAG, "render loop failed: ${e.message}", e)
        }
    }

    /** Draws the texture's current contents into the encoder surface, stamped with [timestampNs]. */
    private fun draw(timestampNs: Long) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, matrix, 0)
        quad.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, quad)
        quad.position(2)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, timestampNs)
        EGL14.eglSwapBuffers(display, eglSurface)
    }

    private fun initEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed: ${EGL14.eglGetError()}" }

        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "no EGL config for the encoder surface: ${EGL14.eglGetError()}"
        }
        val config = configs[0]!!
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed: ${EGL14.eglGetError()}" }
        eglSurface = EGL14.eglCreateWindowSurface(display, config, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed: ${EGL14.eglGetError()}" }
    }

    private fun makeCurrent() {
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed: ${EGL14.eglGetError()}" }
    }

    private fun releaseCurrent() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun createProgram(): Int {
        val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { "program link failed: ${GLES20.glGetProgramInfoLog(program)}" }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { "shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    companion object {
        private const val TAG = "teleset-gl"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val POLL_MS = 50L
        private const val REPORT_NS = 2_000_000_000L
        // The still-refresh timing comes from StillKnobs, so tuning runs can change it.
        private const val STRIDE_BYTES = 4 * Float.SIZE_BYTES

        private val QUAD = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )

        private const val VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTex);
            }
        """
    }
}
