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

/**
 * No real pictures, but built like a JPEG: start, a comment with number, size, time and an end mark that doesn't count, frame and scan headers,
 * made-up scan data with escaped FFs and restart marks, end. [size] decides how many bytes there are in all, at least 60.
 */
class MarkedPictures(val size: (Long) -> Int = { 20_000 + (it % 7).toInt() * 333 }) : PictureSource {
    override fun jpeg(width: Int, height: Int, number: Long, elapsedMillis: Long): ByteArray {
        val bytes = ByteArray(size(number)) { ((it + number) % 100).toByte() }
        var at = 0
        fun put(vararg values: Int) = values.forEach { bytes[at++] = it.toByte() }
        put(0xff, 0xd8, 0xff, 0xfe, 0, 16)
        bytes.putU32(at, number)
        bytes.putU16(at + 4, width)
        bytes.putU16(at + 6, height)
        bytes.putU32(at + 8, elapsedMillis)
        at += 12
        put(0xff, 0xd9)
        put(0xff, 0xc0, 0, 17, 8, height shr 8, height, width shr 8, width, 3, 1, 0x21, 0, 2, 0x11, 1, 3, 0x11, 1)
        put(0xff, 0xda, 0, 12, 3, 1, 0, 2, 0x11, 3, 0x11, 0, 63, 0)
        for (i in at + 100 until bytes.size - 4 step 1000) {
            bytes[i] = 0xff.toByte()
            bytes[i + 1] = if (i % 2000 < 1000) 0 else 0xd3.toByte()
        }
        at = bytes.size - 2
        put(0xff, 0xd9)
        return bytes
    }
}

class Answer(val code: Int, val data: ByteArray?)

/** What the camera sent from the JPEG's start on. */
class Picture(private val content: ByteArray) {
    private val length = jpegLength()

    /** Up to the picture's own end mark; everything when it has none. */
    val jpeg: ByteArray = content.copyOf(length ?: content.size)
    val filling: ByteArray get() = content.copyOfRange(jpeg.size, content.size)
    val number get() = jpeg.u32(6)
    val width get() = jpeg.u16(10)
    val height get() = jpeg.u16(12)
    val elapsedMillis get() = jpeg.u32(14)
    val startsRight get() = isMark(0, 0xd8)
    val endsRight get() = length != null

    private fun isMark(at: Int, mark: Int) = content[at] == 0xff.toByte() && content[at + 1] == mark.toByte()

    /** Goes from mark to mark, so that an FFD9 inside a comment or behind the end doesn't count. */
    private fun jpegLength(): Int? {
        var at = 2
        while (at + 2 <= content.size) {
            if (isMark(at, 0xd9)) return at + 2
            if (at + 4 > content.size || content[at] != 0xff.toByte()) return null
            val isScan = isMark(at, 0xda)
            at += 2 + (content[at + 2].toInt() and 0xff) * 256 + (content[at + 3].toInt() and 0xff)
            if (!isScan) continue
            while (at + 1 < content.size && !(content[at] == 0xff.toByte() && !isMark(at, 0) && (0xd0..0xd7).none { isMark(at, it) })) at++
        }
        return null
    }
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

    /** The newest picture, or null when it is too early. Checks that offset and size in the header fit the data. */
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
