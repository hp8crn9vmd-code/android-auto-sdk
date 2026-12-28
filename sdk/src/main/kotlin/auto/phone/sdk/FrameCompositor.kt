package auto.phone.sdk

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
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Draws the captured screen into the part of the encoder's frame that the car shows, and black around it.
 * It can also draw the last picture again: a virtual display delivers nothing while the screen is still,
 * and an encoder makes no key frame without a new input frame.
 *
 * It has its own thread. A buffer swap waits for the encoder, whose output another thread must keep releasing.
 * Based on DroidCar's InsetSurface (GPL-3.0-or-later, see README.md).
 */
internal class FrameCompositor(private val output: Surface, private val frameWidth: Int, private val frameHeight: Int) {
    private val thread = HandlerThread("aa-frame-compositor").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var target: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var input: Surface? = null
    private var program = 0
    private var area = VideoArea(0, 0, frameWidth, frameHeight)
    private var hasPicture = false
    private var lastTimeNs = 0L
    private val matrix = FloatArray(16)
    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)) // x, y, u, v
    }

    /** Waits for GL to be set up and returns the surface to capture into. Its buffers have the size of [area]. */
    fun start(area: VideoArea): Surface = call {
        this.area = area
        setUp()
        checkNotNull(input)
    }

    /**
     * Moves the picture, then calls [placed], where the caller resizes the virtual display to match. It does not
     * wait: a swap in progress may need the encoder's thread, which is the one that calls this.
     */
    fun place(area: VideoArea, placed: () -> Unit) {
        handler.post {
            this.area = area
            texture?.setDefaultBufferSize(area.width, area.height)
            draw()
            placed()
        }
    }

    /** Runs [action] after everything asked so far, or at once if this has stopped. */
    fun afterPending(action: () -> Unit) {
        if (!handler.post(action)) action()
    }

    /** Encodes the last picture once more, so that a requested key frame comes even from a still screen. */
    fun redraw() {
        handler.post { draw() }
    }

    fun release() {
        handler.post { tearDown() }
        thread.quitSafely()
        // Bounded: a swap may be waiting for the encoder, which the caller stops next.
        runCatching { thread.join(RELEASE_WAIT_MS) }
    }

    private fun <T> call(action: () -> T): T {
        val task = FutureTask(action)
        handler.post(task)
        try {
            return task.get(CALL_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw IllegalStateException("could not compose video frames", error.cause)
        }
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) { "no recordable EGL configuration" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        target = EGL14.eglCreateWindowSurface(display, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, target, target, context)) { "eglMakeCurrent failed" }
        program = link()
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val source = SurfaceTexture(ids[0])
        texture = source
        source.setDefaultBufferSize(area.width, area.height)
        source.setOnFrameAvailableListener({
            source.updateTexImage()
            source.getTransformMatrix(matrix)
            hasPicture = true
            draw()
        }, handler)
        input = Surface(source)
    }

    private fun draw() {
        if (!hasPicture) return
        GLES20.glViewport(0, 0, frameWidth, frameHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glViewport(area.left, frameHeight - area.top - area.height, area.width, area.height) // GL counts from the bottom.
        GLES20.glUseProgram(program)
        for ((offset, name) in ATTRIBUTES) {
            val location = GLES20.glGetAttribLocation(program, name)
            quad.position(offset)
            GLES20.glVertexAttribPointer(location, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(location)
        }
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, matrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        // One clock for new and repeated pictures: an encoder drops a frame that is not later than the last.
        lastTimeNs = maxOf(System.nanoTime(), lastTimeNs + 1_000)
        EGLExt.eglPresentationTimeANDROID(display, target, lastTimeNs)
        EGL14.eglSwapBuffers(display, target)
    }

    private fun tearDown() {
        hasPicture = false
        texture?.setOnFrameAvailableListener(null)
        input?.release()
        texture?.release()
        input = null
        texture = null
        if (display == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (target != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, target)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        // The default display is shared with the host app, so it is not terminated.
        display = EGL14.EGL_NO_DISPLAY
    }

    private fun link(): Int {
        fun compile(type: Int, source: String): Int = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, source)
            GLES20.glCompileShader(it)
        }
        val result = GLES20.glCreateProgram()
        GLES20.glAttachShader(result, compile(GLES20.GL_VERTEX_SHADER, VERTEX))
        GLES20.glAttachShader(result, compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES20.glLinkProgram(result)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(result, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "could not link the frame shader: ${GLES20.glGetProgramInfoLog(result)}" }
        return result
    }

    private companion object {
        const val CALL_WAIT_MS = 20_000L // Loading a GL driver for the first time can be slow.
        const val RELEASE_WAIT_MS = 500L
        val ATTRIBUTES = listOf(0 to "aPos", 2 to "aUv")
        const val VERTEX = "attribute vec4 aPos; attribute vec4 aUv; uniform mat4 uTex; varying vec2 vUv;" +
            "void main() { gl_Position = aPos; vUv = (uTex * aUv).xy; }"
        const val FRAGMENT = "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float; varying vec2 vUv; uniform samplerExternalOES uSrc;" +
            "void main() { gl_FragColor = texture2D(uSrc, vUv); }"
    }
}
