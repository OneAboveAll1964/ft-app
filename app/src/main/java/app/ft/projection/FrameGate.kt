package app.ft.projection

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import app.ft.core.DiagLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * EGL/OpenGL ES 2.0 surface bridge that accepts virtual-display frames on [input] ([SurfaceTexture]),
 * optionally letterboxes them to [width] x [height], and paces buffer swaps onto the encoder [output]
 * surface at the target frame rate while throttling idle keepalives.
 */
class FrameGate(
    private val inWidth: Int,
    private val inHeight: Int,
    private val width: Int,
    private val height: Int,
    private val output: Surface,
    private val preserveAspect: Boolean = false,
    private val onFailure: ((Throwable) -> Unit)? = null
) {
    private val tag = "Gate"
    private val failed = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var program = 0
    private var textureName = 0
    private var position = -1
    private var coord = -1
    private var transform = -1
    private val matrix = FloatArray(16)
    private val quad = run {
        // Letterbox without cropping or distorting the incoming presentation.
        val scale = if (preserveAspect) minOf(width.toFloat() / inWidth, height.toFloat() / inHeight) else 0f
        val x = if (preserveAspect) inWidth * scale / width else 1f
        val y = if (preserveAspect) inHeight * scale / height else 1f
        floats(-x, -y, x, -y, -x, y, x, y)
    }
    private val uv = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    private var ready = false
    private var fresh = false
    private var empty = 0
    private var lastNs = 0L
    private var newFrames = 0
    private var repeats = 0
    private var skipped = 0
    private var reportedNs = 0L
    private var lateNs = 0L
    @Volatile private var intervalNs = 33_333_333L
    @Volatile private var awakeUntilNs = 0L
    /** Input [Surface] backed by the gate's [SurfaceTexture]; available after [start] succeeds. */
    var input: Surface? = null
        private set

    private val tick = Runnable { onTick() }

    /**
     * Starts the dedicated GL render thread and initializes the EGL pipeline synchronously (up to 3 s).
     * Returns `true` if [input] is ready for virtual-display rendering.
     */
    fun start(fps: Int): Boolean {
        setRate(fps)
        val t = HandlerThread("FT-FrameGate", Process.THREAD_PRIORITY_DISPLAY).also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        val done = CountDownLatch(1)
        var ok = false
        h.post {
            ok = runCatching { setUp(h) }
                .onFailure { DiagLog.e(tag, "Frame gate failed to start; sending every rendered frame directly to the encoder | input=${inWidth}x$inHeight output=${width}x$height", it) }
                .isSuccess
            done.countDown()
        }
        if (!done.await(3, TimeUnit.SECONDS)) ok = false
        if (!ok) stop()
        return ok
    }

    /** Updates the target output frame rate (clamped to `1..60` fps) and schedules a draw check. */
    fun setRate(fps: Int) {
        intervalNs = 1_000_000_000L / fps.coerceIn(1, 60)
        handler?.post { requestDraw() }
    }

    /** Triggers an immediate pace-checked redraw (used after keyframe requests). */
    fun redraw() {
        handler?.post { requestDraw() }
    }

    /** Temporarily suppresses idle keepalive throttling for [ms] milliseconds. */
    fun wake(ms: Long) {
        awakeUntilNs = System.nanoTime() + ms * 1_000_000L
        handler?.post {
            empty = 0
            requestDraw()
        }
    }

    private fun setUp(h: Handler) {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(d != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(d, version, 0, version, 1)) { "EGL did not start" }
        display = d
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(d, wanted, 0, configs, 0, 1, count, 0) && count[0] > 0) { "no EGL config the encoder can take" }
        val config = configs[0] ?: error("no EGL config")
        val ctx = EGL14.eglCreateContext(d, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(ctx != EGL14.EGL_NO_CONTEXT) { "no EGL context" }
        context = ctx
        val s = EGL14.eglCreateWindowSurface(d, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        check(s != EGL14.EGL_NO_SURFACE) { "no EGL surface on the encoder" }
        surface = s
        check(EGL14.eglMakeCurrent(d, s, s, ctx)) { "EGL context could not be made current" }
        program = link()
        position = GLES20.glGetAttribLocation(program, "aPosition")
        coord = GLES20.glGetAttribLocation(program, "aCoord")
        transform = GLES20.glGetUniformLocation(program, "uTransform")
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureName = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureName)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(textureName)
        st.setDefaultBufferSize(inWidth, inHeight)
        st.setOnFrameAvailableListener({ onFrame() }, h)
        texture = st
        input = Surface(st)
        reportedNs = System.nanoTime()
        DiagLog.i(tag, "Frame gate ready, pacing frames at the rate requested by the head unit | input=${inWidth}x$inHeight output=${width}x$height fps=${1_000_000_000L / intervalNs} preserveAspect=$preserveAspect")
    }

    private fun onFrame() {
        val st = texture ?: return
        if (runCatching { st.updateTexImage() }.isFailure) return
        val drawnNs = st.timestamp
        val arrivedNs = System.nanoTime()
        val late = (arrivedNs - drawnNs) / 1_000_000
        if (drawnNs > 0 && late > 500 && late <= 60_000 && arrivedNs - lateNs > 5_000_000_000L) {
            lateNs = arrivedNs
            DiagLog.w(tag, "Frame arrived at the frame gate well after it was drawn | delayMs=$late")
        }
        if (fresh) skipped++
        fresh = true
        empty = 0
        ready = true
        requestDraw()
    }

    // All requests run on the gate handler, including touch wakeups and redraws.
    private fun requestDraw() {
        val h = handler ?: return
        if (!ready) return
        val wait = lastNs + intervalNs - System.nanoTime()
        if (wait <= SLACK_NS) {
            h.removeCallbacks(tick)
            draw()
        } else {
            // A fresh frame or touch replaces a distant idle keepalive deadline.
            h.removeCallbacks(tick)
            h.postDelayed(tick, (wait + 999_999) / 1_000_000)
        }
    }

    private fun onTick() {
        val h = handler ?: return
        if (!ready) return
        val wait = lastNs + intervalNs - System.nanoTime()
        if (wait > SLACK_NS) {
            h.removeCallbacks(tick)
            h.postDelayed(tick, (wait + 999_999) / 1_000_000)
            return
        }
        if (!fresh) {
            empty = (empty + 1).coerceAtMost(IDLE_TICKS)
        }
        draw()
    }

    private fun draw() {
        val h = handler ?: return
        val st = texture ?: return
        if (!ready) return
        val now = System.nanoTime()
        try {
            st.getTransformMatrix(matrix)
            GLES20.glViewport(0, 0, width, height)
            if (preserveAspect) {
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureName)
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 8, quad)
            GLES20.glEnableVertexAttribArray(coord)
            GLES20.glVertexAttribPointer(coord, 2, GLES20.GL_FLOAT, false, 8, uv)
            GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGLExt.eglPresentationTimeANDROID(display, surface, now)
            check(EGL14.eglSwapBuffers(display, surface)) { "eglSwapBuffers error=${EGL14.eglGetError()}" }
        } catch (t: Throwable) {
            if (handler != null && failed?.compareAndSet(false, true) == true) {
                DiagLog.e(tag, "Frame gate failed while drawing frame; notifying projection controller | stage=draw", t)
                onFailure?.invoke(t)
            }
        }
        if (fresh) newFrames++ else repeats++
        fresh = false
        lastNs = now
        h.removeCallbacks(tick)
        // Sleep between keepalives instead of waking at full FPS to skip work.
        val delayNs = intervalNs * if (empty >= IDLE_TICKS && now >= awakeUntilNs) IDLE_EVERY else 1
        h.postDelayed(tick, (delayNs + 999_999) / 1_000_000)
        if (now - reportedNs >= REPORT_NS) {
            val windowSec = (now - reportedNs) / 1_000_000_000
            val targetFps = 1_000_000_000L / intervalNs
            DiagLog.i(tag, "Frame gate throughput summary | windowSec=$windowSec targetFps=$targetFps newFrames=$newFrames repeats=$repeats skipped=$skipped")
            newFrames = 0
            repeats = 0
            skipped = 0
            reportedNs = now
        }
    }

    private fun link(): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "shader link failed: ${GLES20.glGetProgramInfoLog(p)}" }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return p
    }

    private fun compile(type: Int, source: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, source)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "shader compile failed: ${GLES20.glGetShaderInfoLog(s)}" }
        return s
    }

    /** Releases the input [Surface], [SurfaceTexture], GL objects, and EGL context on the gate thread. */
    fun stop() {
        val h = handler ?: run {
            thread?.quitSafely()
            thread = null
            return
        }
        handler = null
        val done = CountDownLatch(1)
        h.post {
            h.removeCallbacks(tick)
            runCatching { texture?.setOnFrameAvailableListener(null) }
            runCatching { input?.release() }
            runCatching { texture?.release() }
            input = null
            texture = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    if (program != 0) GLES20.glDeleteProgram(program)
                    if (textureName != 0) GLES20.glDeleteTextures(1, intArrayOf(textureName), 0)
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglReleaseThread()
                }
            }
            program = 0
            textureName = 0
            surface = EGL14.EGL_NO_SURFACE
            context = EGL14.EGL_NO_CONTEXT
            display = EGL14.EGL_NO_DISPLAY
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        thread?.quitSafely()
        thread = null
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val SLACK_NS = 4_000_000L
        private const val IDLE_TICKS = 8
        private const val IDLE_EVERY = 20
        private const val REPORT_NS = 30_000_000_000L

        private val VERTEX = """
            attribute vec4 aPosition;
            attribute vec4 aCoord;
            uniform mat4 uTransform;
            varying vec2 vCoord;
            void main() {
                gl_Position = aPosition;
                vCoord = (uTransform * aCoord).xy;
            }
        """.trimIndent()

        private val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vCoord);
            }
        """.trimIndent()

        private fun floats(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(v)
                position(0)
            }
    }
}
