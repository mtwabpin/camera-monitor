package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.LIVE_PICTURE_HANDLE
import dev.mtwabpin.cameramonitor.ptp.Operation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What stands behind the JPEG in the block of a live picture. */
class FillingTest {
    private val clock = FakeClock()

    private fun camera(vararg sizes: Int) = SimulatedCamera(MarkedPictures { sizes[((it - 1) % sizes.size).toInt()] }, SimulatedMode.PHOTO, clock)

    private fun TestHost.next(): Picture {
        clock.advanceMillis(34)
        return picture()!!
    }

    @Test fun oldPicturesAreTheDefault() = assertEquals(Filling.OLD_PICTURE, camera(20_000).filling)

    @Test fun withoutFillingTheSizeIsTheJpegs() {
        val camera = camera(20_000)
        camera.filling = Filling.NONE
        val host = TestHost(camera)
        host.start()
        val picture = host.next()
        assertEquals(20_000, picture.jpeg.size)
        assertEquals(0, picture.filling.size)
    }

    @Test fun zerosFillTheBlock() {
        val camera = camera(30_000, 20_000)
        camera.filling = Filling.ZEROS
        val host = TestHost(camera)
        host.start()
        for (size in listOf(30_000, 20_000)) {
            val picture = host.next()
            assertEquals(size, picture.jpeg.size)
            assertEquals(152_064 - size, picture.filling.size)
            assertTrue(picture.filling.all { it == 0.toByte() })
        }
    }

    @Test fun longerPicturesLeaveTheirEndsBehind() {
        val sizes = intArrayOf(30_000, 20_000, 25_000, 10_000)
        val host = TestHost(camera(*sizes))
        host.start()
        val block = ByteArray(152_064)
        sizes.forEachIndexed { i, size ->
            val picture = host.next()
            assertEquals(size, picture.jpeg.size)
            picture.jpeg.copyInto(block)
            assertArrayEquals("picture ${i + 1}", block, picture.jpeg + picture.filling)
        }
        val ends = (20 until block.size - 1).filter { block[it] == 0xff.toByte() && block[it + 1] == 0xd9.toByte() }.map { it + 2 }
        assertEquals("the newest end and two older ones", listOf(10_000, 25_000, 30_000), ends)
    }

    @Test fun aBiggerPictureGetsTheNextMultipleOf512() {
        val host = TestHost(camera(152_063, 152_064, 152_065, 200_000, 20_000))
        host.start()
        val fillings = List(5) { host.next().filling.size }
        assertEquals(listOf(1, 0, 511, 192, 152_064 - 20_000), fillings)
    }

    @Test fun fillingChangesWhileRunning() {
        val camera = camera(30_000, 20_000, 20_000, 20_000)
        val host = TestHost(camera)
        host.start()
        host.next()
        assertTrue("old picture", host.next().filling.any { it != 0.toByte() })
        camera.filling = Filling.ZEROS
        assertTrue("zeros", host.next().filling.all { it == 0.toByte() })
        camera.filling = Filling.NONE
        assertEquals("nothing", 0, host.next().filling.size)
    }

    /** 12 + 1012 + 152,064 bytes are 299 full packets, so every live picture ends with an empty packet. */
    @Test fun theBlockNeedsAnEmptyPacket() {
        val camera = camera(20_000)
        val host = TestHost(camera)
        host.start()
        clock.advanceMillis(34)
        host.send(Operation.GET_OBJECT, LIVE_PICTURE_HANDLE)
        val buffer = ByteArray(299 * 512)
        assertEquals(listOf(299 * 512, 0, 12), List(3) { camera.read(buffer, 0, buffer.size, 10) })
    }
}
