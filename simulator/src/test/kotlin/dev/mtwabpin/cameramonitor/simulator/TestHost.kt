package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.ContainerType
import dev.mtwabpin.cameramonitor.ptp.LIVE_PICTURE_HANDLE
import dev.mtwabpin.cameramonitor.ptp.Operation
import dev.mtwabpin.cameramonitor.ptp.PtpTransport
import org.junit.Assert.assertEquals

class FakeClock(@Volatile var nanos: Long = 5_000_000_000L) : () -> Long {
    override fun invoke() = nanos
    fun advanceMillis(millis: Long) {
        nanos += millis * 1_000_000
    }
}

/** No real picture: FFD8, a comment with number, size and time, filling, FFD9. [size] decides how many bytes there are in all. */
class MarkedPictures(private val size: (Long) -> Int = { 20_000 + (it % 7).toInt() * 333 }) : PictureSource {
    override fun jpeg(width: Int, height: Int, number: Long, elapsedMillis: Long): ByteArray {
        val bytes = ByteArray(size(number)) { (it % 100).toByte() }
        bytes[0] = 0xff.toByte()
        bytes[1] = 0xd8.toByte()
        bytes[2] = 0xff.toByte()
        bytes[3] = 0xfe.toByte()
        bytes.putU32(4, number)
        bytes.putU16(8, width)
        bytes.putU16(10, height)
        bytes.putU32(12, elapsedMillis)
        bytes[bytes.size - 2] = 0xff.toByte()
        bytes[bytes.size - 1] = 0xd9.toByte()
        return bytes
    }
}

class Answer(val code: Int, val data: ByteArray?)

class Picture(val jpeg: ByteArray) {
    val number get() = jpeg.u32(4)
    val width get() = jpeg.u16(8)
    val height get() = jpeg.u16(10)
    val elapsedMillis get() = jpeg.u32(12)
    val startsRight get() = jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte()
    val endsRight get() = jpeg[jpeg.size - 2] == 0xff.toByte() && jpeg[jpeg.size - 1] == 0xd9.toByte()
}

/** The computer's side of the cable, as in tools/lv.c. Reads [part] bytes at a time. */
class TestHost(val transport: PtpTransport, private val part: Int = 1 shl 20) {
    var transaction = 0L
    private val buffer = ByteArray((1 shl 20) + part)

    fun send(operation: Int, vararg parameters: Long, transaction: Long = this.transaction) {
        val bytes = ByteArray(12 + 4 * parameters.size)
        bytes.putHeader(bytes.size, ContainerType.COMMAND, operation, transaction)
        parameters.forEachIndexed { i, value -> bytes.putU32(12 + 4 * i, value) }
        transport.write(bytes, bytes.size, WAIT)
        this.transaction = transaction + 1
    }

    /** Reads until a short packet ends the transfer. */
    fun readTransfer(): ByteArray {
        var have = 0
        while (true) {
            val count = transport.read(buffer, have, part, WAIT)
            have += count
            if (count < part) return buffer.copyOf(have)
        }
    }

    fun ask(operation: Int, vararg parameters: Long, transaction: Long = this.transaction): Answer {
        send(operation, *parameters, transaction = transaction)
        var data: ByteArray? = null
        var container = readTransfer()
        if (container.u16(4) == ContainerType.DATA) {
            assertEquals("length of the data", container.size.toLong(), container.u32(0))
            assertEquals("operation in the data", operation, container.u16(6))
            assertEquals("transaction of the data", transaction, container.u32(8))
            data = container.copyOfRange(12, container.size)
            container = readTransfer()
        }
        assertEquals("type of the response", ContainerType.RESPONSE, container.u16(4))
        assertEquals("length of the response", container.size.toLong(), container.u32(0))
        assertEquals("transaction of the response", transaction, container.u32(8))
        return Answer(container.u16(6), data)
    }

    fun openSession() = ask(Operation.OPEN_SESSION, 1, transaction = 0)

    fun start() {
        val codes = listOf(
            openSession(),
            ask(Operation.SONY_CONNECT, 1, 0, 0),
            ask(Operation.SONY_CONNECT, 2, 0, 0),
            ask(Operation.SONY_EXTENSION_INFO, 0xc8),
            ask(Operation.SONY_CONNECT, 3, 0, 0),
        ).map { it.code }
        assertEquals(List(5) { 0x2001 }, codes)
    }

    fun askPicture() = ask(Operation.GET_OBJECT, LIVE_PICTURE_HANDLE)

    /** The newest picture, or null when it is too early. */
    fun picture(): Picture? {
        val answer = askPicture()
        if (answer.code == 0x200f) {
            assertEquals("data with a too early answer", null, answer.data)
            return null
        }
        assertEquals(0x2001, answer.code)
        val data = answer.data!!
        assertEquals("offset of the JPEG", 1012L, data.u32(0))
        assertEquals("size of the JPEG", data.size - 1012L, data.u32(4))
        return Picture(data.copyOfRange(1012, data.size))
    }

    companion object {
        /** Real milliseconds; only faults use them up. */
        const val WAIT = 30
    }
}
