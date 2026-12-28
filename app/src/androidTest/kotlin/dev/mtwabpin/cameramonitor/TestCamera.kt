package dev.mtwabpin.cameramonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import dev.mtwabpin.cameramonitor.ptp.FrameMailbox
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** Publishes drawn pictures at uneven times, like the USB thread does. */
class TestCamera(private val mailbox: FrameMailbox) : AutoCloseable {
    /** Arrival times of all good pictures. */
    val arrivals = CopyOnWriteArrayList<Long>()

    @Volatile var pictures: List<ByteArray> = emptyList()
    @Volatile var paused = false
    @Volatile var damageNext = false
    @Volatile private var closed = false
    private val random = Random(7)
    private val thread = Thread(::run, "Test camera")

    fun start() = apply { thread.start() }

    override fun close() {
        closed = true
        thread.join()
    }

    private fun run() {
        var number = 0L
        while (!closed) {
            Thread.sleep(random.nextLong(33, 90))
            if (paused) continue
            val jpeg = pictures[(number++ % pictures.size).toInt()]
            val frame = mailbox.frameToFill()
            frame.ensureCapacity(HEADER + jpeg.size)
            jpeg.copyInto(frame.bytes, HEADER)
            frame.offset = HEADER
            val damaged = damageNext
            damageNext = false
            frame.length = if (damaged) jpeg.size / 2 else jpeg.size
            frame.number = number
            frame.arrivalNanos = System.nanoTime()
            if (!damaged) arrivals.add(frame.arrivalNanos)
            mailbox.publish(frame)
        }
    }

    companion object {
        private const val HEADER = 1012
        val COLOUR = Color.rgb(200, 90, 40)

        /** A plain colour with a white bar that moves along the lower edge. */
        fun draw(width: Int, height: Int, count: Int = 12): List<ByteArray> {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val white = Paint().apply { color = Color.WHITE }
            return List(count) { i ->
                canvas.drawColor(COLOUR)
                val x = width * i / count.toFloat()
                canvas.drawRect(x, height * 0.9f, x + width / count.toFloat(), height.toFloat(), white)
                ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
            }
        }
    }
}
