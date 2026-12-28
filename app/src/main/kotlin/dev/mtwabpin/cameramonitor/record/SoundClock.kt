package dev.mtwabpin.cameramonitor.record

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Places pieces of sound on the picture's clock, counted in samples. The measured times jitter and the microphone's clock runs a little
 * differently from the phone's, but neighbouring pieces belong together: they follow each other without a gap until the difference is
 * clearly more than jitter, and then move by all of it at once.
 */
internal class SoundClock(rate: Int) {
    private val tolerance = rate / 100 // 10 ms
    private val gap = rate / 10 // 100 ms: sound was lost
    private var next = Long.MIN_VALUE
    private var difference = 0.0

    /** The position for a piece of [length] samples that was measured to start at [measured]. Always after the one before. */
    fun place(measured: Long, length: Int): Long {
        var position = next
        if (next == Long.MIN_VALUE || measured - next > gap) {
            position = measured
            difference = 0.0
        } else {
            difference += (measured - next - difference) / 32
            if (abs(difference) > tolerance) {
                position += difference.roundToLong().coerceAtLeast(-length / 2L)
                difference = 0.0
            }
        }
        next = position + length
        return position
    }
}
