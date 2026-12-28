package dev.mtwabpin.cameramonitor.simulator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PicturesTest {
    private val clock = FakeClock()

    private class Arrival(val millis: Long, val picture: Picture)

    /** Asks every millisecond of the fake clock. */
    private fun TestHost.watch(millis: Int): List<Arrival> = buildList {
        for (i in 1..millis) {
            clock.advanceMillis(1)
            picture()?.let { add(Arrival(i.toLong(), it)) }
        }
    }

    private fun checkMode(mode: SimulatedMode) {
        val host = TestHost(SimulatedCamera(MarkedPictures(), mode, clock))
        host.start()
        val seen = host.watch(20_000)
        val rate = mode.picturesPerSecond
        assertEquals(20 * rate, seen.size)
        seen.forEachIndexed { i, arrival ->
            val number = i + 1L
            assertEquals(number, arrival.picture.number)
            assertEquals("picture $number is due without drift", (number * 1000 + rate - 1) / rate, arrival.millis)
            assertEquals(number * 1000 / rate, arrival.picture.elapsedMillis)
            assertEquals(mode.width, arrival.picture.width)
            assertEquals(mode.height, arrival.picture.height)
            assertTrue(arrival.picture.startsRight && arrival.picture.endsRight)
        }
    }

    @Test fun movie30pGives15PicturesPerSecond() = checkMode(SimulatedMode.MOVIE_30P)
    @Test fun movie60pGives20PicturesPerSecond() = checkMode(SimulatedMode.MOVIE_60P)
    @Test fun photoGives30PicturesPerSecond() = checkMode(SimulatedMode.PHOTO)

    @Test fun modeChangesWhileRunning() {
        val camera = SimulatedCamera(MarkedPictures(), SimulatedMode.MOVIE_30P, clock)
        val host = TestHost(camera)
        host.start()
        val seen = mutableListOf<Arrival>()
        for (mode in listOf(SimulatedMode.MOVIE_30P, SimulatedMode.PHOTO, SimulatedMode.MOVIE_60P, SimulatedMode.PHOTO)) {
            camera.mode = mode
            assertEquals(mode, camera.mode)
            val part = host.watch(2_000)
            assertEquals(2 * mode.picturesPerSecond, part.size)
            assertTrue(part.all { it.picture.width == mode.width && it.picture.height == mode.height })
            val gaps = part.zipWithNext { a, b -> b.millis - a.millis }
            val even = 1000L / mode.picturesPerSecond
            assertTrue("even gaps: $gaps", gaps.all { it in even..even + 1 })
            seen += part
        }
        assertEquals("numbers go on", (1L..seen.size).toList(), seen.map { it.picture.number })
        assertTrue("time goes on", seen.zipWithNext { a, b -> b.picture.elapsedMillis > a.picture.elapsedMillis }.all { it })
    }

    @Test fun askingLateGivesTheNewestPictureOnce() {
        val host = TestHost(SimulatedCamera(MarkedPictures(), SimulatedMode.MOVIE_60P, clock))
        host.start()
        clock.advanceMillis(50)
        assertEquals(1L, host.picture()!!.number)
        clock.advanceMillis(1_010)
        val late = host.picture()!!
        assertEquals(21L, late.number)
        assertEquals(1_050L, late.elapsedMillis)
        assertNull(host.picture())
        clock.advanceMillis(40)
        assertEquals("the schedule didn't move", 22L, host.picture()!!.number)
    }

    @Test fun noDriftAfterAnHour() {
        val host = TestHost(SimulatedCamera(MarkedPictures(), SimulatedMode.PHOTO, clock))
        host.start()
        clock.advanceMillis(3_600_000)
        val picture = host.picture()!!
        assertEquals(108_000L, picture.number)
        assertEquals(3_600_000L, picture.elapsedMillis)
        clock.nanos += 33_333_332
        assertNull(host.picture())
        clock.nanos += 1
        assertEquals(108_001L, host.picture()!!.number)
    }

    @Test fun headerIsTheSavedOneExceptOffsetAndSize() {
        val host = TestHost(SimulatedCamera(MarkedPictures(), SimulatedMode.PHOTO, clock))
        host.start()
        clock.advanceMillis(40)
        val saved = javaClass.getResourceAsStream("/a6600/header.bin")!!.readBytes()
        val sent = host.askPicture().data!!
        assertEquals(saved.drop(8), sent.take(1012).drop(8))
        assertEquals(1012L, sent.u32(0))
        assertEquals(sent.size - 1012L, sent.u32(4))
    }
}
