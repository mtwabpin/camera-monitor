package dev.mtwabpin.cameramonitor.picture

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface

internal class EglException(call: String, val code: Int = EGL14.eglGetError()) : RuntimeException("$call: EGL error 0x%04x".format(code))

/** One OpenGL ES 2 context for the screen and for the encoder, with a tiny surface of its own for the time when there is neither. */
internal class Egl : AutoCloseable {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext
    private val idle: EGLSurface

    init {
        val version = IntArray(2)
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) throw EglException("eglInitialize")
        config = chooseConfig()
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        if (context == EGL14.EGL_NO_CONTEXT) throw EglException("eglCreateContext")
        idle = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        if (idle == EGL14.EGL_NO_SURFACE) throw EglException("eglCreatePbufferSurface")
        makeIdle()
    }

    private fun chooseConfig(): EGLConfig {
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        if (!EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) || count[0] == 0) throw EglException("eglChooseConfig")
        return configs[0]!!
    }

    fun createSurface(surface: Surface): EGLSurface {
        val created = try {
            EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        } catch (e: IllegalArgumentException) { // the surface was released already
            throw EglException("eglCreateWindowSurface (${e.message})", EGL14.EGL_BAD_NATIVE_WINDOW)
        }
        if (created == null || created == EGL14.EGL_NO_SURFACE) throw EglException("eglCreateWindowSurface")
        return created
    }

    fun destroySurface(surface: EGLSurface) {
        makeIdle() // a current surface would live on
        EGL14.eglDestroySurface(display, surface)
    }

    fun makeCurrent(surface: EGLSurface) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) throw EglException("eglMakeCurrent")
    }

    fun makeIdle() = makeCurrent(idle)

    /** For the current surface: 0 replaces a picture that isn't shown yet, 1 waits until there is room for the next. */
    fun swapInterval(interval: Int) {
        EGL14.eglSwapInterval(display, interval)
    }

    fun swap(surface: EGLSurface) {
        if (!EGL14.eglSwapBuffers(display, surface)) throw EglException("eglSwapBuffers")
    }

    fun setTime(surface: EGLSurface, nanos: Long) {
        EGLExt.eglPresentationTimeANDROID(display, surface, nanos)
    }

    fun width(surface: EGLSurface) = query(surface, EGL14.EGL_WIDTH)
    fun height(surface: EGLSurface) = query(surface, EGL14.EGL_HEIGHT)

    private fun query(surface: EGLSurface, what: Int): Int {
        val value = IntArray(1)
        EGL14.eglQuerySurface(display, surface, what, value, 0)
        return value[0]
    }

    /** Leaves the display alone: the app's own windows use it too. */
    override fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, idle)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }
}
