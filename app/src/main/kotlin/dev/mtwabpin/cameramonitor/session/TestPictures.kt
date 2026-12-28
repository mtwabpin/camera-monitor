package dev.mtwabpin.cameramonitor.session

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import dev.mtwabpin.cameramonitor.simulator.PictureSource
import java.io.ByteArrayOutputStream

/**
 * Draws the simulated camera's test pattern. For one thread at a time.
 *
 * What each part shows: the colour bars and the grey ramp wrong colours, the corner marks a cut-off edge, the circle wrong proportions, the
 * white bar that crosses the picture in 4 seconds jerks, and the clock the delay. The circle is white in the first picture of every full second.
 *
 * For automatic checks of a recording, the bottom edge holds the picture number as black and white blocks, each 32 px wide and 24 px high:
 *
 *     x = 32        always white
 *     x = 64..575   16 blocks with the lowest 16 bits of the picture number, most significant bit left, white = 1
 *     x = 576       always black
 *
 * The outer two tell where the row is and which brightness counts as white and black.
 */
class TestPictures : PictureSource {
    private val jpegBytes = ByteArrayOutputStream(256 * 1024)
    private var background: Bitmap? = null
    private lateinit var picture: Bitmap
    private lateinit var canvas: Canvas

    private val fill = Paint()
    private val smooth = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.MONOSPACE
    }
    private val clock = "00:00.000".toCharArray()
    private val count = "picture 000000".toCharArray()
    private var lastSecond = -1L

    override fun jpeg(width: Int, height: Int, number: Long, elapsedMillis: Long): ByteArray {
        val back = background?.takeIf { it.width == width && it.height == height } ?: prepare(width, height)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawBitmap(back, 0f, 0f, null)

        val second = elapsedMillis / 1000
        if (second != lastSecond) canvas.drawCircle(CIRCLE_X * w, CIRCLE_Y * h, CIRCLE_RADIUS * h, smooth)
        lastSecond = second

        clock.putNumber(0, 2, elapsedMillis / 60_000)
        clock.putNumber(3, 2, second % 60)
        clock.putNumber(6, 3, elapsedMillis % 1000)
        text.textSize = CLOCK_SIZE * w
        canvas.drawText(clock, 0, clock.size, TEXT_X * w, CLOCK_Y * h, text)
        count.putNumber(count.size - 6, 6, number)
        text.textSize = SMALL_SIZE * w
        canvas.drawText(count, 0, count.size, TEXT_X * w, COUNT_Y * h, text)

        val barX = (elapsedMillis % CROSSING_MILLIS) * w / CROSSING_MILLIS
        canvas.drawRect(barX, LANE_TOP * h, barX + BAR_WIDTH, LANE_BOTTOM * h, smooth)

        for (i in 0 until BITS) {
            fill.color = if ((number shr (BITS - 1 - i)) and 1L == 1L) Color.WHITE else Color.BLACK
            drawBlock(canvas, 1 + i, h)
        }

        jpegBytes.reset()
        check(picture.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegBytes)) { "the test picture couldn't be compressed" }
        return jpegBytes.toByteArray()
    }

    /** Block 0 is the white one, 1 to 16 are the bits, 17 is the black one. */
    private fun drawBlock(canvas: Canvas, index: Int, h: Float) {
        val x = (BLOCKS_X + index * BLOCK_WIDTH).toFloat()
        canvas.drawRect(x, h - BLOCK_HEIGHT, x + BLOCK_WIDTH, h, fill)
    }

    private fun CharArray.putNumber(start: Int, digits: Int, value: Long) {
        var rest = value
        for (i in start + digits - 1 downTo start) {
            this[i] = '0' + (rest % 10).toInt()
            rest /= 10
        }
    }

    /** Makes both bitmaps for a new size and draws everything that never moves. */
    private fun prepare(width: Int, height: Int): Bitmap {
        val w = width.toFloat()
        val h = height.toFloat()
        picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
        canvas = Canvas(picture)
        val back = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { setHasAlpha(false) }
        val on = Canvas(back)
        on.drawColor(Color.rgb(48, 48, 48))

        BARS.forEachIndexed { i, color ->
            fill.color = color
            on.drawRect(w * i / BARS.size, 0f, w * (i + 1) / BARS.size, BARS_BOTTOM * h, fill)
        }
        val ramp = Paint().apply { shader = LinearGradient(0f, 0f, w, 0f, Color.BLACK, Color.WHITE, Shader.TileMode.CLAMP) }
        on.drawRect(0f, BARS_BOTTOM * h, w, RAMP_BOTTOM * h, ramp)

        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        val x = CIRCLE_X * w
        val y = CIRCLE_Y * h
        val radius = CIRCLE_RADIUS * h
        on.drawCircle(x, y, radius, line)
        on.drawLine(x - radius, y, x + radius, y, line)
        on.drawLine(x, y - radius, x, y + radius, line)

        text.textSize = SMALL_SIZE * w
        on.drawText("Simulated camera", TEXT_X * w, TITLE_Y * h, text)

        fill.color = Color.BLACK
        on.drawRect(0f, LANE_TOP * h, w, LANE_BOTTOM * h, fill)

        drawCorners(on, w, h)
        fill.color = Color.WHITE
        drawBlock(on, 0, h)
        fill.color = Color.BLACK
        drawBlock(on, 1 + BITS, h)
        background = back
        return back
    }

    /** White angles with a black edge, because the colour bars are behind the upper ones. */
    private fun drawCorners(on: Canvas, w: Float, h: Float) {
        for ((color, thick) in listOf(Color.BLACK to 8f, Color.WHITE to 4f)) {
            fill.color = color
            for (left in listOf(true, false)) for (top in listOf(true, false)) {
                val x = if (left) 0f else w - CORNER
                val y = if (top) 0f else h - CORNER
                on.drawRect(x, if (top) 0f else h - thick, x + CORNER, if (top) thick else h, fill)
                on.drawRect(if (left) 0f else w - thick, y, if (left) thick else w, y + CORNER, fill)
            }
        }
    }

    private companion object {
        const val JPEG_QUALITY = 85
        const val CROSSING_MILLIS = 4000L
        const val BAR_WIDTH = 12f

        const val BITS = 16
        const val BLOCKS_X = 32
        const val BLOCK_WIDTH = 32
        const val BLOCK_HEIGHT = 24
        const val CORNER = 24f

        // Shares of the height, or of the width for x and the text sizes. The texts end left of the circle in both shapes.
        const val BARS_BOTTOM = 0.30f
        const val RAMP_BOTTOM = 0.38f
        const val TITLE_Y = 0.46f
        const val CLOCK_Y = 0.61f
        const val COUNT_Y = 0.71f
        const val LANE_TOP = 0.80f
        const val LANE_BOTTOM = 0.93f
        const val TEXT_X = 0.06f
        const val CLOCK_SIZE = 0.10f
        const val SMALL_SIZE = 0.036f
        const val CIRCLE_X = 0.82f
        const val CIRCLE_Y = 0.59f
        const val CIRCLE_RADIUS = 0.17f

        val BARS = intArrayOf(
            Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.RED, Color.BLUE, Color.BLACK,
        )
    }
}
