package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.LIVE_PICTURE_HANDLE
import dev.mtwabpin.cameramonitor.ptp.Operation
import dev.mtwabpin.cameramonitor.ptp.TransportException
import dev.mtwabpin.cameramonitor.ptp.TransportTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandsTest {
    private val clock = FakeClock()
    private val camera = SimulatedCamera(MarkedPictures(), SimulatedMode.PHOTO, clock)
    private val host = TestHost(camera)

    private fun saved(name: String) = javaClass.getResourceAsStream("/a6600/$name")!!.readBytes()

    @Test fun startSequenceGivesTheSavedExtensionInfo() {
        assertEquals(0x2001, host.openSession().code)
        assertEquals(0x2001, host.ask(Operation.SONY_CONNECT, 1, 0, 0).code)
        assertEquals(0x2001, host.ask(Operation.SONY_CONNECT, 2, 0, 0).code)
        val info = host.ask(Operation.SONY_EXTENSION_INFO, 0xc8)
        assertEquals(0x2001, info.code)
        assertEquals(136, info.data!!.size)
        assertArrayEquals(saved("extinfo.bin"), info.data)
        assertEquals(0x2001, host.ask(Operation.SONY_CONNECT, 3, 0, 0).code)
    }

    @Test fun propertiesAreTheSavedOnes() {
        host.start()
        val answer = host.ask(Operation.SONY_ALL_PROPERTIES)
        assertEquals(0x2001, answer.code)
        assertEquals(1604, answer.data!!.size)
        assertArrayEquals(saved("props.bin"), answer.data)
    }

    @Test fun commandsNeedASession() {
        for (operation in listOf(Operation.SONY_CONNECT, Operation.GET_OBJECT, Operation.SONY_ALL_PROPERTIES, Operation.CLOSE_SESSION, 0x1234)) {
            assertEquals(0x2003, host.ask(operation, 1).code)
        }
    }

    @Test fun secondOpenSessionIsRefusedAndTheFirstGoesOn() {
        host.start()
        val next = host.transaction
        assertEquals(0x201e, host.openSession().code)
        assertEquals(0x2001, host.ask(Operation.SONY_ALL_PROPERTIES, transaction = next).code)
    }

    @Test fun openSessionChecksItsNumbers() {
        assertEquals(0x201d, host.ask(Operation.OPEN_SESSION, 0, transaction = 0).code)
        assertEquals(0x2004, host.ask(Operation.OPEN_SESSION, 1, transaction = 1).code)
        assertEquals(0x2001, host.openSession().code)
    }

    @Test fun unknownOperationsAreNotSupported() {
        host.start()
        assertEquals(0x2005, host.ask(0x9999).code)
        assertEquals(0x2005, host.ask(0x1004).code)
        assertEquals(0x2001, host.ask(Operation.SONY_ALL_PROPERTIES).code)
    }

    @Test fun transactionsCountUpByOne() {
        host.start()
        val next = host.transaction
        assertEquals(0x2004, host.ask(Operation.SONY_ALL_PROPERTIES, transaction = next + 1).code)
        assertEquals(0x2004, host.ask(Operation.SONY_ALL_PROPERTIES, transaction = next - 1).code)
        assertEquals(0x2001, host.ask(Operation.SONY_ALL_PROPERTIES, transaction = next).code)
        assertEquals(0x2004, host.ask(Operation.SONY_ALL_PROPERTIES, transaction = next).code)
    }

    @Test fun closeSessionEndsItAndANewOneStartsOver() {
        host.start()
        assertEquals(0x2001, host.ask(Operation.CLOSE_SESSION).code)
        assertEquals(0x2003, host.ask(Operation.SONY_ALL_PROPERTIES).code)
        host.openSession()
        clock.advanceMillis(1000)
        assertEquals(0x2009, host.askPicture().code)
        host.ask(Operation.CLOSE_SESSION)
        host.start()
        clock.advanceMillis(34)
        assertEquals(1L, host.picture()!!.number)
    }

    @Test fun livePictureNeedsTheWholeStart() {
        host.openSession()
        clock.advanceMillis(1000)
        assertEquals(0x2009, host.askPicture().code)
        host.ask(Operation.SONY_CONNECT, 1, 0, 0)
        host.ask(Operation.SONY_CONNECT, 2, 0, 0)
        assertEquals("step 3 without the extension info", 0x2002, host.ask(Operation.SONY_CONNECT, 3, 0, 0).code)
        host.ask(Operation.SONY_EXTENSION_INFO, 0xc8)
        clock.advanceMillis(1000)
        assertEquals(0x2009, host.askPicture().code)
        assertEquals(0x2001, host.ask(Operation.SONY_CONNECT, 3, 0, 0).code)
        clock.advanceMillis(40)
        assertEquals(0x2001, host.askPicture().code)
    }

    @Test fun wrongParametersAreRefused() {
        host.start()
        assertEquals(0x201d, host.ask(Operation.SONY_CONNECT, 4, 0, 0).code)
        assertEquals(0x201d, host.ask(Operation.SONY_EXTENSION_INFO, 1).code)
        assertEquals(0x2009, host.ask(Operation.GET_OBJECT, LIVE_PICTURE_HANDLE - 1).code)
    }

    @Test fun deviceInfoIsValidWithAndWithoutSession() {
        val before = host.ask(Operation.GET_DEVICE_INFO, transaction = 0)
        assertEquals(0x2001, before.code)
        host.openSession()
        val data = host.ask(Operation.GET_DEVICE_INFO).data!!
        assertArrayEquals(before.data, data)

        var at = 0
        fun u8() = data[at++].toInt() and 0xff
        fun u16() = data.u16(at).also { at += 2 }
        fun u32() = data.u32(at).also { at += 4 }
        fun codes() = List(u32().toInt()) { u16() }
        fun text(): String {
            val length = u8()
            if (length == 0) return ""
            val chars = String(CharArray(length) { u16().toChar() })
            assertEquals('\u0000', chars.last())
            return chars.dropLast(1)
        }
        assertEquals(100, u16())
        assertEquals(0x11L, u32())
        u16()
        text()
        u16()
        assertTrue(codes().containsAll(listOf(0x1001, 0x1002, 0x1003, 0x1009, 0x9201, 0x9202, 0x9209)))
        repeat(4) { codes() }
        assertEquals("Sony Corporation", text())
        assertEquals("ILCE-6600", text())
        text()
        assertEquals("SIMULATED", text())
        assertEquals("all bytes used", data.size, at)
    }

    @Test fun malformedContainersStallUntilCleared() {
        val good = ByteArray(16).also {
            it.putHeader(16, 1, Operation.OPEN_SESSION, 0)
            it.putU32(12, 1)
        }
        val wrongLength = good.copyOf().also { it.putU32(0, 20) }
        val wrongType = good.copyOf().also { it.putU16(4, 2) }
        for ((bytes, length) in listOf(wrongLength to 16, wrongType to 16, good to 11, good to 14, good.copyOf(40) to 36)) {
            camera.write(bytes, length, 10)
            assertThrows(TransportException::class.java) { host.readTransfer() }
            assertThrows(TransportException::class.java) { camera.write(good, 16, 10) }
            camera.clearHalt()
        }
        assertEquals(0x2001, host.openSession().code)
    }

    @Test fun aCommandWaitsUntilTheLastAnswerIsRead() {
        host.start()
        host.send(Operation.SONY_ALL_PROPERTIES)
        assertThrows(TransportTimeout::class.java) { host.send(Operation.SONY_ALL_PROPERTIES) }
        assertEquals(12 + 1604, host.readTransfer().size)
        assertEquals(12, host.readTransfer().size)
        assertEquals(0x2001, host.ask(Operation.SONY_ALL_PROPERTIES).code)
    }

    @Test fun tooEarlyComesWithoutData() {
        host.start()
        val answer = host.askPicture()
        assertEquals(0x200f, answer.code)
        assertNull(answer.data)
    }
}
