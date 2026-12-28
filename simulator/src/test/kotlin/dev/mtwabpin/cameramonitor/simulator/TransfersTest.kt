package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.LIVE_PICTURE_HANDLE
import dev.mtwabpin.cameramonitor.ptp.Operation
import dev.mtwabpin.cameramonitor.ptp.TransportException
import dev.mtwabpin.cameramonitor.ptp.TransportTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/** The rules of USB bulk transfers. Without filling, a live picture's transfer is 12 + 1012 = 1024 bytes longer than its JPEG. */
class TransfersTest {
    private val clock = FakeClock()
    private val buffer = ByteArray(100_000)

    /** A started camera that was just asked for a picture of [jpegSize] bytes. */
    private fun asked(jpegSize: Int): SimulatedCamera {
        val camera = SimulatedCamera(MarkedPictures { jpegSize }, SimulatedMode.PHOTO, clock)
        camera.filling = Filling.NONE
        val host = TestHost(camera)
        host.start()
        clock.advanceMillis(40)
        host.send(Operation.GET_OBJECT, LIVE_PICTURE_HANDLE)
        return camera
    }

    private fun SimulatedCamera.read(length: Int) = read(buffer, 0, length, 10)

    @Test fun aShortPacketEndsTheTransfer() {
        val camera = asked(5000)
        assertEquals("data without the response", 6024, camera.read(65_536))
        assertEquals("response", 12, camera.read(65_536))
        assertThrows(TransportTimeout::class.java) { camera.read(65_536) }
    }

    @Test fun aReadReturnsAtMostTheAskedLengthAndTheNextGoesOn() {
        val camera = asked(5000)
        assertEquals(listOf(2048, 2048, 1928, 12), List(4) { camera.read(2048) })
    }

    @Test fun anEmptyPacketFollowsMultiplesOf512() {
        val camera = asked(3072)
        assertEquals("the full buffer ends the read first", 4096, camera.read(4096))
        assertEquals("empty packet", 0, camera.read(4096))
        assertEquals(12, camera.read(4096))
    }

    @Test fun aLongerReadSwallowsTheEmptyPacket() {
        val camera = asked(3072)
        assertEquals(4096, camera.read(8192))
        assertEquals("response, no empty packet", 12, camera.read(8192))
    }

    @Test fun aFullBufferWithAShortLastPacketNeedsNoEmptyPacket() {
        val camera = asked(5000)
        assertEquals("6024 = 11 packets and a short one that just fits", 6024, camera.read(6024))
        assertEquals(12, camera.read(512))
    }

    @Test fun aPacketThatDoesNotFitOverflows() {
        val camera = asked(5000)
        val problem = assertThrows(TransportException::class.java) { camera.read(1000) }
        assertFalse(problem is TransportTimeout)
        assertEquals("two packets are lost", 6024 - 1024, camera.read(65_536))
        assertEquals(12, camera.read(512))
    }

    @Test fun anOddLengthIsFineWhenTheTransferIsShorter() {
        val camera = asked(5000)
        assertEquals(6024, camera.read(7001))
        assertEquals(12, camera.read(12))
    }

    @Test fun readsGoToTheOffset() {
        val camera = asked(5000)
        buffer.fill(7)
        assertEquals(1024, camera.read(buffer, 512, 1024, 10))
        assertEquals(7, buffer[511].toInt())
        assertEquals("length field", 6024L, buffer.u32(512))
        assertEquals(7, buffer[512 + 1024].toInt())
    }

    private fun checkParts(filling: Filling) {
        val sizes = listOf(100, 512, 1024, 15 * 1024, 16 * 1024 - 1, 16 * 1024, 16 * 1024 + 1, 31 * 1024, 60_000, 152_064, 152_065)
        val seen = listOf(512, 16 * 1024, 1 shl 20).map { part ->
            val camera = SimulatedCamera(MarkedPictures { sizes[(it - 1).toInt()] }, SimulatedMode.PHOTO, clock)
            camera.filling = filling
            val host = TestHost(camera, part)
            host.start()
            sizes.map {
                clock.advanceMillis(34)
                host.picture()!!
            }
        }
        for (pictures in seen) sizes.indices.forEach {
            assertEquals(sizes[it], pictures[it].jpeg.size)
            assertArrayEquals(seen[0][it].jpeg, pictures[it].jpeg)
            assertArrayEquals(seen[0][it].filling, pictures[it].filling)
        }
    }

    @Test fun partsAndOneBigReadGiveTheSame() = checkParts(Filling.NONE)
    @Test fun partsAndOneBigReadGiveTheSameBlocks() = checkParts(Filling.OLD_PICTURE)
}
