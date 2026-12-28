package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.CameraException
import dev.mtwabpin.cameramonitor.ptp.FrameMailbox
import dev.mtwabpin.cameramonitor.ptp.JpegFrame
import dev.mtwabpin.cameramonitor.ptp.LivePictureLoop
import dev.mtwabpin.cameramonitor.ptp.LiveResult
import dev.mtwabpin.cameramonitor.ptp.PtpTransport
import dev.mtwabpin.cameramonitor.ptp.SonyCamera
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app's own reader against the simulated camera. */
class RealReaderTest {
    private val clock = FakeClock()
    private val pictures = MarkedPictures()
    private val simulated = SimulatedCamera(pictures, SimulatedMode.PHOTO, clock)

    /** Shortens the reader's timeouts, so that the silent faults don't take seconds. */
    private class Impatient(private val inner: SimulatedCamera) : PtpTransport by inner {
        override fun write(data: ByteArray, length: Int, timeoutMillis: Int) = inner.write(data, length, minOf(timeoutMillis, 30))
        override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int) =
            inner.read(buffer, offset, length, minOf(timeoutMillis, 30))
    }

    private fun reader(camera: SimulatedCamera = simulated) = SonyCamera(Impatient(camera), { }, clock)

    private fun JpegFrame.picture() = Picture(bytes.copyOfRange(offset, offset + length))

    private fun SonyCamera.assertPicture(number: Long) {
        clock.advanceMillis(34)
        val frame = JpegFrame()
        assertEquals(LiveResult.NEW, nextPicture(frame))
        val picture = frame.picture()
        assertEquals(number, picture.number)
        assertTrue(picture.startsRight && picture.endsRight)
        assertEquals("only the JPEG", pictures.size(number), frame.length)
    }

    @Test fun connectsAndReadsTheProperties() {
        val camera = reader()
        camera.connect()
        val properties = camera.properties()
        assertTrue("${properties.size} properties", properties.size > 50)
        assertTrue(properties.any { it.code == 0x5004 })
        camera.assertPicture(1)
        camera.close()
    }

    /** The loop's pauses move the fake clock, so five seconds of pictures take no time. */
    private fun checkLoop(mode: SimulatedMode) {
        for (filling in Filling.entries) {
            val simulated = SimulatedCamera(pictures, mode, clock)
            simulated.filling = filling
            val camera = reader(simulated)
            camera.connect()
            val mailbox = FrameMailbox()
            val seen = mutableListOf<Picture>()
            val end = clock.nanos + 5_000_000_000
            LivePictureLoop(camera, mailbox, { }, { clock.advanceMillis(maxOf(1, it)) }).run {
                mailbox.take(0)?.let {
                    seen += it.picture()
                    mailbox.release(it)
                }
                // An answer takes time, too.
                clock.nanos += 100_000
                clock.nanos < end
            }
            val expected = 5 * mode.picturesPerSecond
            assertTrue("$filling: ${seen.size} of $expected pictures", seen.size in expected - 2..expected)
            assertEquals("$filling: none left out, none twice", (1L..seen.size).toList(), seen.map { it.number })
            assertTrue("$filling", seen.all { it.width == mode.width && it.height == mode.height && it.endsRight })
            assertTrue("$filling: only the JPEGs", seen.all { it.jpeg.size == pictures.size(it.number) && it.filling.isEmpty() })
        }
    }

    @Test fun loopKeepsUpWithMovie30p() = checkLoop(SimulatedMode.MOVIE_30P)
    @Test fun loopKeepsUpWithMovie60p() = checkLoop(SimulatedMode.MOVIE_60P)
    @Test fun loopKeepsUpWithPhoto() = checkLoop(SimulatedMode.PHOTO)

    @Test fun tooEarlyIsNoError() {
        val camera = reader()
        camera.connect()
        assertEquals(LiveResult.TOO_EARLY, camera.nextPicture(JpegFrame()))
        camera.assertPicture(1)
        assertEquals(LiveResult.TOO_EARLY, camera.nextPicture(JpegFrame()))
    }

    @Test fun picturesOfEverySizeArriveWithEveryFilling() {
        val sizes = listOf(100, 31 * 1024, 512, 152_064, 16 * 1024, 152_065, 16 * 1024 + 1, 600_000, 1000, 700_416, 20_000)
        for (filling in Filling.entries) {
            val simulated = SimulatedCamera(MarkedPictures { sizes[(it - 1).toInt()] }, SimulatedMode.PHOTO, clock)
            simulated.filling = filling
            val camera = reader(simulated)
            camera.connect()
            val frame = JpegFrame()
            for (size in sizes) {
                clock.advanceMillis(34)
                assertEquals("$filling, $size bytes", LiveResult.NEW, camera.nextPicture(frame))
                assertEquals("$filling", size, frame.length)
                assertTrue("$filling, $size bytes", frame.picture().endsRight)
            }
        }
    }

    @Test fun brokenPicturesAreSkippedAndTheLoopGoesOn() {
        for (filling in Filling.entries) {
            val simulated = SimulatedCamera(pictures, SimulatedMode.PHOTO, clock)
            simulated.filling = filling
            val camera = reader(simulated)
            camera.connect()
            // The reader takes a missing end mark for damage only after it has seen one.
            camera.assertPicture(1)
            simulated.fault = Fault.BROKEN_JPEG
            clock.advanceMillis(34)
            assertEquals("$filling", LiveResult.BROKEN, camera.nextPicture(JpegFrame()))
            val mailbox = FrameMailbox()
            val middle = clock.nanos + 1_000_000_000
            LivePictureLoop(camera, mailbox, { }, { clock.advanceMillis(maxOf(1, it)) }).run {
                clock.nanos += 100_000
                if (clock.nanos > middle) simulated.fault = Fault.NONE else assertEquals("$filling", 0L, mailbox.published)
                clock.nanos < middle + 1_000_000_000
            }
            assertTrue("$filling: ${mailbox.published} good pictures in the second half", mailbox.published in 28..31)
        }
    }

    @Test fun unpluggedIsGone() {
        val camera = reader()
        camera.connect()
        camera.assertPicture(1)
        simulated.fault = Fault.UNPLUGGED
        assertThrows(CameraException.Gone::class.java) { camera.nextPicture(JpegFrame()) }
        camera.close()

        val again = reader(SimulatedCamera(pictures, SimulatedMode.PHOTO, clock))
        again.connect()
        again.assertPicture(1)
    }

    @Test fun unpluggingEndsTheRunningLoop() {
        val real = SimulatedCamera(pictures, SimulatedMode.PHOTO)
        val camera = SonyCamera(real, { })
        camera.connect()
        val mailbox = FrameMailbox()
        val problem = AtomicReference<Throwable>()
        val loop = thread {
            problem.set(runCatching { LivePictureLoop(camera, mailbox, { }).run { true } }.exceptionOrNull())
        }
        val frame = mailbox.take(2_000)
        real.fault = Fault.UNPLUGGED
        loop.join(2_000)
        assertFalse("no picture in time", frame == null)
        assertFalse("still running", loop.isAlive)
        assertTrue("${problem.get()}", problem.get() is CameraException.Gone)
        camera.close()
    }

    @Test fun silenceIsNoAnswer() {
        simulated.fault = Fault.SILENT
        assertThrows(CameraException.NoAnswer::class.java) { reader().connect() }
        assertConnectsAgain()
    }

    @Test fun silenceWhileReadingPicturesIsNoAnswer() {
        val camera = reader()
        camera.connect()
        camera.assertPicture(1)
        simulated.fault = Fault.SILENT
        assertThrows(CameraException.NoAnswer::class.java) { camera.nextPicture(JpegFrame()) }
        assertConnectsAgain()
    }

    @Test fun halfAnAnswerIsNoAnswer() {
        val camera = reader()
        camera.connect()
        camera.assertPicture(1)
        simulated.fault = Fault.HALF_ANSWER
        clock.advanceMillis(34)
        assertThrows(CameraException.NoAnswer::class.java) { camera.nextPicture(JpegFrame()) }
        assertConnectsAgain()
    }

    @Test fun picturesWithoutTheStartAreRefused() {
        assertThrows(CameraException.Refused::class.java) { reader().nextPicture(JpegFrame()) }
        assertConnectsAgain()
    }

    /** On the same cable, as after the camera has come back to its senses. */
    private fun assertConnectsAgain() {
        simulated.fault = Fault.NONE
        val camera = reader()
        camera.connect()
        camera.assertPicture(1)
        camera.close()
    }
}
