package dev.mtwabpin.cameramonitor.ptp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LivePictureLoopTest {
    private val log = Lines()
    private val clock = FakeClock()
    private val mailbox = FrameMailbox()

    /** When the camera has which picture ready, in milliseconds since the start. */
    private val ready = ArrayList<Double>()

    /** How long each picture waited in the camera until it was asked for. */
    private val delays = ArrayList<Double>()
    private var asks = 0
    private var sent = 0
    private var data: (Int) -> ByteArray = { livePicture(jpeg(2_000, it)) }

    private var begin = 0.0
    private val now get() = clock.millis - begin

    /** The a6600: always only the newest picture, and "too early" when that was already fetched. */
    private val pictureCamera = a6600 {
        asks++
        val newest = ready.binarySearch(now).let { if (it >= 0) it + 1 else -it - 1 }
        if (newest <= sent) {
            null
        } else {
            sent = newest
            delays += now - ready[newest - 1]
            data(newest)
        }
    }

    private fun FakeUsb.connected() = SonyCamera(this, log) { clock.nanos }.also { it.connect(); begin = clock.millis }

    private fun forget() {
        ready.clear()
        delays.clear()
        asks = 0
        sent = 0
    }

    private fun pictures(perSecond: Int, seconds: Double, jitter: Double = 0.0) {
        val random = Random(7)
        val from = ready.lastOrNull() ?: 0.0
        val count = (seconds * perSecond).toInt()
        // The jitter moves single pictures and leaves the camera's clock alone.
        for (i in 1..count) ready += from + i * 1000.0 / perSecond + if (jitter > 0 && i < count) random.nextDouble(-jitter, jitter) else 0.0
    }

    /** Runs until all pictures are over. Android's sleeps take a little longer than asked for, so these do too. */
    private fun run() {
        val live = FakeUsb(clock, camera = pictureCamera).connected()
        LivePictureLoop(live, mailbox, log) { clock.advance(it + 0.15) }.run { now < ready.last() + 5 }
    }

    @Test
    fun `gets every picture within a few milliseconds at each rate`() {
        for (rate in listOf(15, 20, 30)) {
            forget()
            pictures(rate, 20.0, jitter = 2.0)
            run()
            assertEquals("$rate/s", ready.size, delays.size)
            assertTrue("$rate/s: longest delay ${delays.max()} ms", delays.max() < 5.5)
            assertTrue("$rate/s: usual delay ${delays.average()} ms", delays.average() < 2.0)
            val each = asks.toDouble() / ready.size
            assertTrue("$rate/s: $each questions per picture", each < 14)
        }
    }

    @Test
    fun `follows each change of the rate`() {
        for ((before, after) in listOf(15 to 20, 15 to 30, 20 to 15, 20 to 30, 30 to 15, 30 to 20)) {
            forget()
            pictures(before, 5.0)
            pictures(after, 5.0)
            run()
            val name = "$before to $after"
            assertEquals(name, ready.size, delays.size)
            assertTrue("$name: longest delay ${delays.max()} ms", delays.max() < 7.5)
            val end = delays.takeLast(20)
            assertTrue("$name: delay at the end ${end.average()} ms", end.average() < 2.5)
        }
    }

    @Test
    fun `finds the pace again when the camera gets much faster`() {
        pictures(15, 3.0)
        pictures(60, 3.0)
        run()
        assertTrue("lost ${ready.size - delays.size}", ready.size - delays.size <= 2)
        assertTrue("longest delay ${delays.takeLast(100).max()} ms", delays.takeLast(100).max() < 5.5)
    }

    @Test
    fun `learns the interval`() {
        val pace = Pace()
        var time = 0L
        fun gaps(vararg millis: Int) = millis.forEach { gap ->
            pace.nothingYet()
            time += gap * 1_000_000L
            pace.picture(time)
        }
        gaps(1, 67, 67)
        assertEquals(67_000_000, pace.usual)
        assertEquals("half of it", 33, pace.pauseMillis(time))
        gaps(140)
        assertEquals("one hiccup changes nothing", 67_000_000, pace.usual)
        gaps(67, 33)
        assertEquals("faster at once", 33_000_000, pace.usual)
        gaps(67, 67)
        assertEquals("slower after two", 67_000_000, pace.usual)
        gaps(5000)
        assertEquals("unknown after a pause", 0, pace.usual)
        assertEquals(2, pace.pauseMillis(time))
    }

    @Test
    fun `a long time without pictures is no error`() {
        pictures(20, 2.0)
        ready += ready.last() + 60_000
        pictures(30, 2.0)
        run()
        assertEquals(ready.size, delays.size)
        assertTrue("longest delay ${delays.max()} ms", delays.max() < 11)
        assertTrue("$asks questions", asks < 7_500)
        assertTrue("$log", log.all.any { " 0 pictures" in it })
    }

    @Test
    fun `publishes the pictures and gives every buffer back`() {
        pictures(30, 2.0)
        run()
        assertEquals(60, mailbox.published)
        assertEquals(59, mailbox.skipped)
        assertEquals(60L, mailbox.take(0)?.number)
        // The loop's own frame is back: two are free, the third was just taken.
        assertTrue(List(2) { mailbox.frameToFill() }.all { it.number > 0 })
    }

    @Test
    fun `reports about every ten seconds`() {
        pictures(20, 25.0)
        ready.removeAt(100)
        run()
        val reports = log.all.filter { "pictures (" in it }
        assertEquals("$log", 3, reports.size)
        val first = Regex("""10\.\d s: (199|200) pictures \((19\.[89]|20\.0)/s\), \d+ too early, 0 repeated, 0 broken, longest gap (9[89]|10[0-2]) ms, one answer \d\.\d ms""")
        assertTrue(reports[0], first.matches(reports[0]))
        assertTrue(reports[1], "longest gap 5" in reports[1])
    }

    @Test
    fun `counts repeated and broken pictures and goes on`() {
        pictures(20, 8.0)
        data = { if (it % 10 == 0) ByteArray(100) else livePicture(jpeg(2_000, if (it % 10 == 5) it - 1 else it)) }
        run()
        assertEquals(160 - 32, mailbox.published.toInt())
        assertTrue("$log", "16 repeated, 16 broken" in log.all.last())
    }

    @Test
    fun `repeated silence is an error, a short one is not`() {
        pictures(20, 100.0)
        var silent = 0
        val live = FakeUsb(clock, camera = { if (it.code == Operation.GET_OBJECT && silent > 0) silent-- else pictureCamera(it) }).connected()
        val loop = LivePictureLoop(live, mailbox, log) { clock.advance(it.toDouble()) }
        // Three lost answers: one question that failed twice, and one that worked at the second try.
        var wasSilent = false
        loop.run {
            if (now > 1000 && !wasSilent) {
                wasSilent = true
                silent = 3
            }
            now < 10_000
        }
        assertEquals(0, silent)
        assertTrue("${mailbox.published}", mailbox.published > 100)

        silent = Int.MAX_VALUE
        val from = now
        assertThrows(CameraException.NoAnswer::class.java) { loop.run { true } }
        assertTrue("${now - from} ms", now - from < 5_000)
    }

    @Test
    fun `an unplugged cable ends the loop`() {
        pictures(20, 100.0)
        val usb = FakeUsb(clock, camera = pictureCamera)
        val loop = LivePictureLoop(usb.connected(), mailbox, log) {
            clock.advance(it.toDouble())
            if (now > 1000) usb.isUnplugged = true
        }
        assertThrows(CameraException.Gone::class.java) { loop.run { true } }
        assertTrue("${mailbox.published}", mailbox.published in 18L..20L)
    }

    @Test
    fun `refusals are fine for a moment only`() {
        pictures(20, 100.0)
        var refusal = 0
        val live = FakeUsb(clock, camera = { if (it.code == Operation.GET_OBJECT && refusal != 0) answer(it, refusal) else pictureCamera(it) }).connected()
        val loop = LivePictureLoop(live, mailbox, log) { clock.advance(it.toDouble()) }
        loop.run {
            refusal = if (now in 1000.0..2000.0) 0x2019 else 0
            now < 4000
        }
        refusal = 0x2019
        assertThrows(CameraException.Refused::class.java) { loop.run { true } }
        assertTrue("$now", now in 6900.0..7200.0)
        refusal = Response.SESSION_NOT_OPEN
        val from = now
        assertThrows(CameraException.Refused::class.java) { loop.run { true } }
        assertTrue(now - from < 10)
    }

    @Test
    fun `an interruption ends the loop`() {
        pictures(20, 1.0)
        val live = FakeUsb(clock, camera = pictureCamera).connected()
        LivePictureLoop(live, mailbox, log) { throw InterruptedException() }.run { true }
        assertTrue(Thread.interrupted())
    }
}
