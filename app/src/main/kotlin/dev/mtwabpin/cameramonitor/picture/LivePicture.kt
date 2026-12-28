package dev.mtwabpin.cameramonitor.picture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Process
import android.view.Surface
import dev.mtwabpin.cameramonitor.ptp.EventLog
import dev.mtwabpin.cameramonitor.ptp.FrameMailbox
import dev.mtwabpin.cameramonitor.ptp.JpegFrame
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Numbers of the last second. Zero sizes mean that no picture has arrived yet. */
data class PictureStats(
    val width: Int = 0,
    val height: Int = 0,
    val picturesPerSecond: Float = 0f,

    /** Pictures replaced by a newer one before they were drawn, since the start. */
    val skipped: Long = 0,

    /** Damaged JPEGs since the start. */
    val broken: Long = 0,

    /** Median time from the last byte of a picture until it was handed to the screen. */
    val drawMillis: Float = 0f,

    /** System.nanoTime() of the newest picture, 0 before the first. */
    val lastArrivalNanos: Long = 0,
)

/**
 * Takes the newest picture from [mailbox], decodes it and draws it with OpenGL ES on the screen and, while recording, on the encoder's surface.
 * Own thread; all functions can be called from any thread.
 */
class LivePicture(private val mailbox: FrameMailbox, private val log: EventLog) : AutoCloseable {
    /** Where pictures go. The EGL surface is made at the first drawing and again after an error. */
    private class Target(val name: String, val surface: Surface, val width: Int, val height: Int, val swapInterval: Int) {
        var egl: EGLSurface? = null
        var failures = 0
        val usable get() = failures < MAX_FAILURES && surface.isValid
    }

    /** Everything that is gone when the context is lost. */
    private class Gl {
        val egl = Egl()
        val shader = PictureShader()
        val texture = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        var textureWidth = 0
        var textureHeight = 0
    }

    private val currentStats = MutableStateFlow(PictureStats())
    val stats: StateFlow<PictureStats> = currentStats.asStateFlow()

    private val tasks = ConcurrentLinkedQueue<FutureTask<Unit>>()
    @Volatile private var closing = false
    @Volatile private var ended = false

    // From here on only for the drawing thread.
    private var gl: Gl? = null
    private var screen: Target? = null
    private var encoder: Target? = null
    private var encoderTime: (Long) -> Long? = { null }
    private val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    private val options = BitmapFactory.Options().apply { inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888 }
    private var bitmap: Bitmap? = null
    private var bitmapArrival = 0L
    private var hasPicture = false
    private var uploaded = false
    private var sawJpegEnd = false
    private var width = 0
    private var height = 0
    private var broken = 0L
    private var lastArrival = 0L
    private val arrivals = LongArray(HISTORY)
    private val drawTimes = FloatArray(HISTORY)
    private val sorted = FloatArray(HISTORY)
    private var pictures = 0L
    private var statsAt = 0L
    private var lastTrouble = ""
    private var lastTroubleAt = 0L

    private val thread = Thread(::run, "LivePicture").apply { start() }

    /** The screen's surface, or null. When this returns, the old surface isn't used any more. Letterboxes the picture. */
    fun setScreen(surface: Surface?, width: Int = 0, height: Int = 0) {
        onThread("screen") {
            screen?.let(::drop)
            // Interval 0: a newer picture replaces one that waits for the next refresh, and swapping never waits.
            screen = surface?.let { Target("screen", it, width, height, swapInterval = 0) }
            if (System.nanoTime() - bitmapArrival > SECOND) hasPicture = false // not a picture from long ago
            drawScreen()
        }
    }

    /**
     * From now on also draws every picture on [surface], which is [width] x [height], with [presentationNanos] (arrival time in, time in the
     * file out) as its time stamp; null from it leaves the picture out. A picture of another shape is letterboxed.
     * Throws a RuntimeException when the surface can't be used.
     */
    fun startEncoder(surface: Surface, width: Int, height: Int, presentationNanos: (Long) -> Long?) {
        val done = onThread("start of the encoder") {
            encoder?.let(::drop)
            encoder = null
            // Interval 1: the encoder gets every picture.
            val target = Target("encoder", surface, width, height, swapInterval = 1)
            makeCurrent(target)
            encoder = target
            encoderTime = presentationNanos
        }
        check(done) { "the drawing thread is gone or hangs" }
    }

    /** When this returns, the encoder's surface isn't used any more. */
    fun stopEncoder() {
        onThread("end of the encoder") {
            encoder?.let(::drop)
            encoder = null
            encoderTime = { null }
        }
    }

    /** Shows black until the next picture, and forgets the size. */
    fun clear() {
        onThread("clear") {
            mailbox.clear()
            hasPicture = false
            sawJpegEnd = false
            width = 0
            height = 0
            lastArrival = 0
            pictures = 0
            drawScreen()
            publishStats(System.nanoTime())
        }
    }

    override fun close() {
        closing = true
        if (Thread.currentThread() !== thread) thread.join(PATIENCE_MILLIS)
    }

    /** Waits for [work]. False when it didn't happen because the thread has ended or hangs. */
    private fun onThread(what: String, work: () -> Unit): Boolean {
        if (Thread.currentThread() === thread) {
            work()
            return true
        }
        val task = FutureTask(work, Unit)
        tasks.add(task)
        if (ended) task.cancel(false)
        try {
            task.get(PATIENCE_MILLIS, TimeUnit.MILLISECONDS)
            return true
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (_: CancellationException) { // closed: no surface is in use
        } catch (_: TimeoutException) {
            task.cancel(false)
            log.line("picture: the drawing thread hangs ($what)")
        }
        return false
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        while (!closing) {
            while (true) (tasks.poll() ?: break).run()
            // The mailbox only wakes up for pictures, so tasks wait up to this long.
            val frame = mailbox.take(if (System.nanoTime() - lastArrival < SECOND) 10 else 30)
            if (frame != null) {
                try {
                    show(frame)
                } catch (e: RuntimeException) {
                    trouble("picture: $e")
                }
            }
            val now = System.nanoTime()
            if (now - statsAt >= SECOND / 2) publishStats(now)
        }
        try {
            screen?.let(::drop)
            encoder?.let(::drop)
            gl?.egl?.close()
        } catch (e: RuntimeException) {
            trouble("picture: at the end: $e")
        }
        bitmap?.recycle()
        ended = true
        while (true) (tasks.poll() ?: break).cancel(false)
    }

    private fun show(frame: JpegFrame) {
        val arrival = frame.arrivalNanos
        val wanted = screen != null || encoder != null
        val good = try {
            if (wanted) decode(frame) else measure(frame)
        } catch (e: RuntimeException) {
            trouble("picture: decoding: $e")
            false
        } catch (_: OutOfMemoryError) {
            false
        } finally {
            mailbox.release(frame)
        }
        if (!good) {
            broken++
            trouble("picture: damaged JPEG, $broken so far")
            return
        }
        width = bounds.outWidth
        height = bounds.outHeight
        lastArrival = arrival
        var drawMillis = 0f
        if (wanted) {
            bitmapArrival = arrival
            hasPicture = true
            uploaded = false
            // The screen first: the encoder has time.
            if (drawScreen()) drawMillis = (System.nanoTime() - arrival) / 1e6f
            encoder?.let { target -> if (target.usable) encoderTime(arrival)?.let { draw(target, it) } }
        }
        val slot = (pictures++ % HISTORY).toInt()
        arrivals[slot] = arrival
        drawTimes[slot] = drawMillis
    }

    /** Only the size, for the time when nobody sees the picture. Leaves it in [bounds]. */
    private fun measure(frame: JpegFrame): Boolean {
        if (!isComplete(frame)) return false
        BitmapFactory.decodeByteArray(frame.bytes, frame.offset, frame.length, bounds)
        return bounds.outWidth in 1..MAX_SIDE && bounds.outHeight in 1..MAX_SIDE
    }

    /** Into [bitmap], which is only made anew when the size changes. */
    private fun decode(frame: JpegFrame): Boolean {
        if (!measure(frame)) return false
        var into = bitmap
        if (into == null || into.width != bounds.outWidth || into.height != bounds.outHeight) {
            into?.recycle()
            bitmap = null
            into = Bitmap.createBitmap(bounds.outWidth, bounds.outHeight, Bitmap.Config.ARGB_8888)
            bitmap = into
        }
        options.inBitmap = into
        return try {
            BitmapFactory.decodeByteArray(frame.bytes, frame.offset, frame.length, options) === into
        } catch (_: IllegalArgumentException) { // how it reports damage when there is an inBitmap
            false
        }
    }

    /**
     * The decoder fills the missing part of a cut-off JPEG with grey and says nothing. So look for the end mark, but only insist on it when
     * this camera has sent it before.
     */
    private fun isComplete(frame: JpegFrame): Boolean {
        val bytes = frame.bytes
        val start = frame.offset
        val end = start + frame.length
        if (frame.length < 4 || bytes[start] != 0xff.toByte() || bytes[start + 1] != 0xd8.toByte()) return false
        for (i in end - 2 downTo maxOf(start + 2, end - 64)) {
            if (bytes[i] == 0xff.toByte() && bytes[i + 1] == 0xd9.toByte()) {
                sawJpegEnd = true
                return true
            }
        }
        return !sawJpegEnd
    }

    private fun drawScreen(): Boolean = screen?.let { it.usable && draw(it, null) } ?: false

    /** False when it didn't work; then the next picture tries again with a new surface. */
    private fun draw(target: Target, timeNanos: Long?): Boolean {
        try {
            val gl = makeCurrent(target)
            val surface = target.egl!!
            paint(gl, gl.egl.width(surface).takeIf { it > 0 } ?: target.width, gl.egl.height(surface).takeIf { it > 0 } ?: target.height)
            if (timeNanos != null) gl.egl.setTime(surface, timeNanos)
            gl.egl.swap(surface)
            target.failures = 0
            return true
        } catch (e: RuntimeException) { // from EGL, from the shader, or from GLUtils
            target.failures++
            trouble("picture: ${target.name}: ${e.message}" + if (target.usable) "" else ", given up")
            if ((e as? EglException)?.code == EGL14.EGL_CONTEXT_LOST) loseContext() else drop(target)
            return false
        }
    }

    /** Makes what is missing: the context, [Target.egl]. */
    private fun makeCurrent(target: Target): Gl {
        val gl = gl ?: Gl().also { gl = it; uploaded = false }
        target.egl?.let {
            gl.egl.makeCurrent(it)
            return gl
        }
        val surface = gl.egl.createSurface(target.surface)
        target.egl = surface
        gl.egl.makeCurrent(surface)
        gl.egl.swapInterval(target.swapInterval)
        return gl
    }

    /** Lets go of the surface. */
    private fun drop(target: Target) {
        val surface = target.egl ?: return
        target.egl = null
        try {
            gl?.egl?.destroySurface(surface)
        } catch (e: EglException) {
            trouble("picture: ${target.name}: ${e.message}")
            if (e.code == EGL14.EGL_CONTEXT_LOST) loseContext()
        }
    }

    private fun loseContext() {
        val old = gl ?: return
        gl = null
        screen?.egl = null
        encoder?.egl = null
        old.egl.close()
    }

    private fun paint(gl: Gl, surfaceWidth: Int, surfaceHeight: Int) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val picture = bitmap
        if (!hasPicture || picture == null) return
        if (!uploaded) upload(gl, picture)
        val scale = min(surfaceWidth.toFloat() / picture.width, surfaceHeight.toFloat() / picture.height)
        val drawnWidth = (picture.width * scale).roundToInt()
        val drawnHeight = (picture.height * scale).roundToInt()
        GLES20.glViewport((surfaceWidth - drawnWidth) / 2, (surfaceHeight - drawnHeight) / 2, drawnWidth, drawnHeight)
        gl.shader.draw(gl.texture)
    }

    private fun upload(gl: Gl, picture: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, gl.texture)
        if (gl.textureWidth == picture.width && gl.textureHeight == picture.height) {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, picture)
        } else {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, picture, 0)
            val error = GLES20.glGetError()
            if (error != GLES20.GL_NO_ERROR) return trouble("picture: texture ${picture.width}x${picture.height}: GL error 0x%04x".format(error))
            gl.textureWidth = picture.width
            gl.textureHeight = picture.height
        }
        uploaded = true
    }

    private fun publishStats(now: Long) {
        statsAt = now
        var count = 0
        var drawn = 0
        var first = Long.MAX_VALUE
        var last = Long.MIN_VALUE
        for (i in 0 until min(pictures, HISTORY.toLong()).toInt()) {
            if (now - arrivals[i] > SECOND) continue
            count++
            first = min(first, arrivals[i])
            last = maxOf(last, arrivals[i])
            if (drawTimes[i] > 0) sorted[drawn++] = drawTimes[i]
        }
        sorted.sort(0, drawn)
        currentStats.value = PictureStats(
            width = width,
            height = height,
            picturesPerSecond = if (count > 1 && last > first) (count - 1) * 1e9f / (last - first) else count.toFloat(),
            skipped = mailbox.skipped,
            broken = broken,
            drawMillis = if (drawn > 0) sorted[drawn / 2] else 0f,
            lastArrivalNanos = lastArrival,
        )
    }

    /** The same trouble can come with every picture; one line in five seconds is enough. */
    private fun trouble(text: String) {
        val now = System.nanoTime()
        val kind = text.filterNot(Char::isDigit)
        if (kind == lastTrouble && now - lastTroubleAt < 5 * SECOND) return
        lastTrouble = kind
        lastTroubleAt = now
        log.line(text)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val PATIENCE_MILLIS = 3_000L
        const val MAX_FAILURES = 5
        const val MAX_SIDE = 4096
        const val HISTORY = 128
    }
}
