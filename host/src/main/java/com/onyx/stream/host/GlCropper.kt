package com.onyx.stream.host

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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch

/**
 * Optional GPU pass: takes the phone screen and draws it into the 16:9 encoder surface,
 * cropping the sides so a game's own black side bars are cut off and the TV is filled.
 * One textured quad per frame (well under 1 ms on the Pixel GPU).
 */
class GlCropper(private val encoderSurface: Surface, private val outW: Int, private val outH: Int,
                srcW: Int, srcH: Int) {

    private val thread = HandlerThread("onyx-gl", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    lateinit var inputSurface: Surface
        private set

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var st: SurfaceTexture? = null
    private var tex = 0
    private var prog = 0
    private var aPos = 0
    private var aTex = 0
    private var uTex = 0
    @Volatile private var srcW = srcW
    @Volatile private var srcH = srcH
    private val mtx = FloatArray(16)
    private val pos: FloatBuffer = floats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val uv: FloatBuffer = floats(FloatArray(8))

    init {
        val latch = CountDownLatch(1)
        var err: Throwable? = null
        handler.post { try { setup() } catch (t: Throwable) { err = t }; latch.countDown() }
        latch.await()
        err?.let { throw RuntimeException("GL setup failed: ${it.message}", it) }
    }

    private fun floats(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

    private fun setup() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(dpy, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attribs, 0, cfgs, 0, 1, n, 0)
        val cfg = cfgs[0] ?: throw IllegalStateException("no EGL config")
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        surf = EGL14.eglCreateWindowSurface(dpy, cfg, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, surf, surf, ctx)

        prog = program(
            """
            attribute vec4 aPos; attribute vec4 aTex; uniform mat4 uTex; varying vec2 vTex;
            void main() { gl_Position = aPos; vTex = (uTex * aTex).xy; }
            """.trimIndent(),
            """
            #extension GL_OES_EGL_image_external : require
            precision mediump float; varying vec2 vTex; uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
            """.trimIndent())
        aPos = GLES20.glGetAttribLocation(prog, "aPos")
        aTex = GLES20.glGetAttribLocation(prog, "aTex")
        uTex = GLES20.glGetUniformLocation(prog, "uTex")

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        tex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val s = SurfaceTexture(tex)
        s.setDefaultBufferSize(srcW, srcH)
        s.setOnFrameAvailableListener({ draw() }, handler)
        st = s
        inputSurface = Surface(s)
    }

    private fun shader(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        return sh
    }

    private fun program(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    /** Phone rotated: change the capture size (encoder keeps running untouched). */
    fun setSource(w: Int, h: Int) {
        handler.post { srcW = w; srcH = h; st?.setDefaultBufferSize(w, h) }
    }

    private fun draw() {
        val s = st ?: return
        try {
            s.updateTexImage()
            s.getTransformMatrix(mtx)
            val srcAspect = srcW.toFloat() / srcH
            val outAspect = outW.toFloat() / outH
            var u0 = 0f; var u1 = 1f
            var vx = 0; var vw = outW
            if (srcAspect > outAspect) {
                // Wider than the TV: crop the sides so the picture fills the screen.
                val keep = outAspect / srcAspect
                u0 = (1f - keep) / 2f; u1 = 1f - u0
            } else {
                // Taller (portrait): fit with side bars, nothing cut off.
                vw = (outH * srcAspect).toInt(); vx = (outW - vw) / 2
            }
            uv.put(0, u0); uv.put(1, 0f); uv.put(2, u1); uv.put(3, 0f)
            uv.put(4, u0); uv.put(5, 1f); uv.put(6, u1); uv.put(7, 1f)

            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glViewport(vx, 0, vw, outH)
            GLES20.glUseProgram(prog)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
            GLES20.glUniformMatrix4fv(uTex, 1, false, mtx, 0)
            pos.position(0); uv.position(0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, pos)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, uv)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGLExt.eglPresentationTimeANDROID(dpy, surf, s.timestamp)
            EGL14.eglSwapBuffers(dpy, surf)
        } catch (_: Exception) {}
    }

    fun release() {
        val latch = CountDownLatch(1)
        handler.post {
            try {
                st?.setOnFrameAvailableListener(null)
                st?.release(); st = null
                if (this::inputSurface.isInitialized) inputSurface.release()
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(dpy, surf)
                EGL14.eglDestroyContext(dpy, ctx)
                EGL14.eglTerminate(dpy)
            } catch (_: Exception) {}
            latch.countDown()
        }
        try { latch.await(1, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
        thread.quitSafely()
    }
}
