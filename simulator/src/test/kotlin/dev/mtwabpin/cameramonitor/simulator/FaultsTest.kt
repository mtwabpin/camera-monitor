package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.LIVE_PICTURE_HANDLE
import dev.mtwabpin.cameramonitor.ptp.Operation
import dev.mtwabpin.cameramonitor.ptp.TransportDisconnected
import dev.mtwabpin.cameramonitor.ptp.TransportTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FaultsTest {
    private val clock = FakeClock()
    private val camera = SimulatedCamera(MarkedPictures(), SimulatedMode.PHOTO, clock)
    private val host = TestHost(camera)

    private fun nextPicture(): Picture {
        clock.advanceMillis(34)
        return host.picture()!!
    }

    private fun assertWorksAgain() {
        camera.fault = Fault.NONE
        host.start()
        val picture = nextPicture()
        assertEquals(1L, picture.number)
        assertTrue(picture.startsRight && picture.endsRight)
    }

    @Test fun unpluggedDisconnectsEveryCallForGood() {
        host.start()
        nextPicture()
        camera.fault = Fault.UNPLUGGED
        repeat(2) {
            assertThrows(TransportDisconnected::class.java) { host.send(Operation.SONY_ALL_PROPERTIES) }
            assertThrows(TransportDisconnected::class.java) { host.readTransfer() }
        }
        camera.fault = Fault.NONE
        assertThrows(TransportDisconnected::class.java) { host.openSession() }
    }

    @Test fun unpluggedInTheMiddleOfAPictureLosesTheRest() {
        host.start()
        clock.advanceMillis(34)
        host.send(Operation.GET_OBJECT, LIVE_PICTURE_HANDLE)
        assertEquals(1024, camera.read(ByteArray(1024), 0, 1024, 10))
        camera.fault = Fault.UNPLUGGED
        assertThrows(TransportDisconnected::class.java) { host.readTransfer() }
    }

    @Test fun closedMeansDisconnected() {
        host.start()
        camera.close()
        camera.close()
        assertThrows(TransportDisconnected::class.java) { host.send(Operation.SONY_ALL_PROPERTIES) }
        assertThrows(TransportDisconnected::class.java) { host.readTransfer() }
    }

    /** [end] must wake a read that waits for a minute, or without end. */
    private fun assertWakes(timeoutMillis: Int, end: () -> Unit) {
        host.start()
        val started = CountDownLatch(1)
        val problem = AtomicReference<Throwable>()
        val reader = thread {
            started.countDown()
            problem.set(runCatching { camera.read(ByteArray(512), 0, 512, timeoutMillis) }.exceptionOrNull())
        }
        started.await()
        while (reader.state == Thread.State.RUNNABLE) Thread.onSpinWait()
        val from = System.nanoTime()
        end()
        reader.join(2_000)
        val millis = (System.nanoTime() - from) / 1_000_000
        assertFalse("still waiting", reader.isAlive)
        assertTrue("${problem.get()}", problem.get() is TransportDisconnected)
        assertTrue("woke after $millis ms", millis < 200)
    }

    @Test fun unpluggingWakesAWaitingRead() = assertWakes(60_000) { camera.fault = Fault.UNPLUGGED }
    @Test fun closingWakesAWaitingRead() = assertWakes(60_000) { camera.close() }
    @Test fun closingWakesAReadWithoutTimeout() = assertWakes(0) { camera.close() }

    @Test fun aReadWithNothingToDeliverWaitsForItsTimeout() {
        host.start()
        val from = System.nanoTime()
        assertThrows(TransportTimeout::class.java) { camera.read(ByteArray(512), 0, 512, 20) }
        val millis = (System.nanoTime() - from) / 1e6
        assertTrue("waited $millis ms", millis >= 20)
    }

    @Test fun silentTakesCommandsAndNeverAnswers() {
        host.start()
        nextPicture()
        camera.fault = Fault.SILENT
        repeat(2) {
            host.send(Operation.SONY_ALL_PROPERTIES)
            assertThrows(TransportTimeout::class.java) { host.readTransfer() }
        }
        host.send(Operation.OPEN_SESSION, 1, transaction = 0)
        assertThrows(TransportTimeout::class.java) { host.readTransfer() }
        assertWorksAgain()
    }

    @Test fun silentFromTheStart() {
        camera.fault = Fault.SILENT
        host.send(Operation.OPEN_SESSION, 1, transaction = 0)
        assertThrows(TransportTimeout::class.java) { host.readTransfer() }
        assertWorksAgain()
    }

    @Test fun silentInTheMiddleOfAnAnswer() {
        host.start()
        host.send(Operation.SONY_ALL_PROPERTIES)
        assertEquals(1024, camera.read(ByteArray(1024), 0, 1024, 10))
        camera.fault = Fault.SILENT
        assertThrows(TransportTimeout::class.java) { host.readTransfer() }
        assertWorksAgain()
    }

    @Test fun afterSilenceOnlyANewSessionHelps() {
        host.start()
        camera.fault = Fault.SILENT
        camera.fault = Fault.NONE
        host.send(Operation.SONY_ALL_PROPERTIES)
        assertThrows(TransportTimeout::class.java) { host.readTransfer() }
        assertWorksAgain()
    }

    /** Reads until nothing more comes and returns how much came. */
    private fun readHalf(part: Int): Int {
        val buffer = ByteArray(1 shl 20)
        var have = 0
        assertThrows(TransportTimeout::class.java) { while (true) have += camera.read(buffer, have, part, 10) }
        val whole = buffer.u32(0)
        assertEquals("only full packets, so that the transfer isn't over", 0, have % 512)
        assertTrue("$have of $whole", have in whole * 4 / 10..whole * 6 / 10)
        return have
    }

    private fun checkHalfAnswer(part: Int) {
        host.start()
        nextPicture()
        camera.fault = Fault.HALF_ANSWER
        assertEquals("other commands still work", 0x2001, host.ask(Operation.SONY_ALL_PROPERTIES).code)
        assertEquals("too early is no picture", 0x200f, host.askPicture().code)
        clock.advanceMillis(34)
        host.send(Operation.GET_OBJECT, LIVE_PICTURE_HANDLE)
        readHalf(part)
        host.send(Operation.SONY_ALL_PROPERTIES)
        assertThrows(TransportTimeout::class.java) { host.readTransfer() }
        assertWorksAgain()
    }

    @Test fun halfAnswerInParts() = checkHalfAnswer(4096)
    @Test fun halfAnswerInOneRead() = checkHalfAnswer(1 shl 19)

    @Test fun aNewSessionDropsAnUnreadHalf() {
        host.start()
        camera.fault = Fault.HALF_ANSWER
        clock.advanceMillis(34)
        host.send(Operation.GET_OBJECT, LIVE_PICTURE_HANDLE)
        assertEquals(512, camera.read(ByteArray(512), 0, 512, 10))
        assertWorksAgain()
    }

    private fun checkBrokenJpeg(filling: Filling, contentSize: Int) {
        val whole = MarkedPictures().jpeg(1024, 680, 2, 66)
        camera.filling = filling
        host.start()
        assertTrue(nextPicture().endsRight)
        camera.fault = Fault.BROKEN_JPEG
        val broken = nextPicture() // checks offset and size
        assertEquals(2L, broken.number)
        assertTrue(broken.startsRight)
        assertFalse("no end", broken.endsRight)
        assertEquals("size in the header", contentSize, broken.jpeg.size)
        assertTrue("the inside is changed", (0 until whole.size * 3 / 4).count { broken.jpeg[it] != whole[it] } > whole.size / 4)
        val ends = (20 until contentSize - 1).count { broken.jpeg[it] == 0xff.toByte() && broken.jpeg[it + 1] == 0xd9.toByte() }
        assertEquals("nothing that passes for an end", 0, ends)
        assertEquals("other answers are whole", 1604, host.ask(Operation.SONY_ALL_PROPERTIES).data!!.size)
        assertFalse(nextPicture().endsRight)
        camera.fault = Fault.NONE
        assertTrue("whole again in the same session", nextPicture().endsRight)
    }

    @Test fun brokenJpegWithoutFilling() = checkBrokenJpeg(Filling.NONE, 20_666 * 3 / 4)
    @Test fun brokenJpegBeforeZeros() = checkBrokenJpeg(Filling.ZEROS, 152_064)
    @Test fun brokenJpegBeforeAnOldPicture() = checkBrokenJpeg(Filling.OLD_PICTURE, 152_064)

    @Test fun aTinyBrokenJpegIsNoProblem() {
        val tiny = SimulatedCamera({ _, _, _, _ -> byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte()) }, SimulatedMode.PHOTO, clock)
        tiny.filling = Filling.NONE
        tiny.fault = Fault.BROKEN_JPEG
        val host = TestHost(tiny)
        host.start()
        clock.advanceMillis(34)
        assertEquals(3, host.picture()!!.jpeg.size)
    }

    /** Pulling the cable while the picture is being drawn must not wait for the drawing. */
    @Test fun faultsDoNotWaitForADrawing() {
        lateinit var slow: SimulatedCamera
        slow = SimulatedCamera({ width, height, number, elapsed ->
            thread { slow.fault = Fault.UNPLUGGED }.join(2_000)
            assertEquals(Fault.UNPLUGGED, slow.fault)
            MarkedPictures().jpeg(width, height, number, elapsed)
        }, SimulatedMode.PHOTO, clock)
        val host = TestHost(slow)
        host.start()
        clock.advanceMillis(34)
        assertThrows(TransportDisconnected::class.java) { host.askPicture() }
    }
}
