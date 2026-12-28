package dev.mtwabpin.cameramonitor.record

import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundClockTest {
    private val clock = SoundClock(48_000)

    @Test fun jitterLeavesNoGaps() {
        val random = Random(1)
        val first = clock.place(1_000, 1024)
        for (i in 1..5_000) assertEquals(first + i * 1024L, clock.place(1_000 + i * 1024L + random.nextLong(-200, 200), 1024))
    }

    @Test fun followsAMicrophoneThatRunsSlow() = follows(+1)

    @Test fun followsAMicrophoneThatRunsFast() = follows(-1)

    /** More than an hour, 100 millionths off. */
    private fun follows(direction: Int) {
        var last = -1024L
        for (i in 0..200_000) {
            val measured = i * 1024L + direction * (i * 1024L / 10_000)
            val position = clock.place(measured, 1024)
            assertTrue("piece $i", position > last)
            assertTrue("piece $i is ${position - measured} off", abs(position - measured) <= 600)
            last = position
        }
    }

    @Test fun jumpsOverLostSound() {
        clock.place(0, 1024)
        assertEquals(48_000, clock.place(48_000, 1024))
        assertEquals(49_024, clock.place(49_024, 1024))
    }
}
