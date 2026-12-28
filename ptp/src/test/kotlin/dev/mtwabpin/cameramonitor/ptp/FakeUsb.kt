package dev.mtwabpin.cameramonitor.ptp

import java.io.File
import kotlin.random.Random

/** The clock of the tests. Nothing here really sleeps. */
class FakeClock {
    var nanos = 5_000_000_000L
    val millis get() = nanos / 1e6

    fun advance(millis: Double) {
        nanos += (millis * 1e6).toLong()
    }
}

/** One command as it arrived at the camera. */
class Command(val bytes: ByteArray) {
    val code = bytes.u16(6)
    val transaction = bytes.u32(8).toInt()
    fun parameter(index: Int) = bytes.u32(12 + 4 * index)
}

/**
 * The cable with a scripted camera at its end. It works in packets of 512 bytes like USB: a read ends when it is full or after a short packet,
 * what a read had already received is lost when the rest doesn't come, and a transfer of whole packets has no end mark unless [emptyPacketAtEnd].
 */
class FakeUsb(
    val clock: FakeClock = FakeClock(),
    private val mostPerRead: Int = 16 * 1024,
    private val emptyPacketAtEnd: Boolean = false,
    var camera: FakeUsb.(Command) -> Unit,
) : PtpTransport {
    val commands = ArrayList<Command>()

    /** The waits, in milliseconds, that ended without an answer. */
    val timeouts = ArrayList<Int>()
    var isUnplugged = false
    var isClosed = false
    var haltsCleared = 0
    private val packets = ArrayDeque<ByteArray>()

    /** One bulk transfer from the camera. */
    fun send(transfer: ByteArray) {
        for (at in transfer.indices step 512) packets += transfer.copyOfRange(at, minOf(at + 512, transfer.size))
        if (transfer.isEmpty() || transfer.size % 512 == 0 && emptyPacketAtEnd) packets += ByteArray(0)
    }

    fun answer(command: Command, response: Int = Response.OK, data: ByteArray? = null) {
        if (data != null) send(container(ContainerType.DATA, command.code, command.transaction, data))
        send(container(ContainerType.RESPONSE, response, command.transaction))
    }

    /** Starts like the a6600 and sends [picture]; null is "too early". */
    fun answerLikeA6600(command: Command, picture: ByteArray?) = when (command.code) {
        Operation.SONY_CONNECT -> answer(command, data = ByteArray(8))
        Operation.SONY_EXTENSION_INFO -> answer(command, data = saved("extinfo.bin"))
        Operation.SONY_ALL_PROPERTIES -> answer(command, data = saved("props.bin"))
        Operation.GET_OBJECT -> if (picture == null) answer(command, Response.ACCESS_DENIED) else answer(command, data = picture)
        else -> answer(command)
    }

    override fun write(data: ByteArray, length: Int, timeoutMillis: Int) {
        if (isUnplugged || isClosed) throw TransportDisconnected()
        val command = Command(data.copyOf(length))
        commands += command
        camera(command)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
        require(length > 0 && length % 512 == 0) { "read of $length bytes" }
        require(offset + length <= buffer.size) { "no room for $length bytes at $offset of ${buffer.size}" }
        if (isUnplugged || isClosed) throw TransportDisconnected()
        clock.advance(MILLIS_PER_READ)
        var count = 0
        while (count < minOf(length, mostPerRead)) {
            val packet = packets.removeFirstOrNull()
            if (packet == null) {
                clock.advance(timeoutMillis.toDouble())
                timeouts += timeoutMillis
                throw TransportTimeout()
            }
            packet.copyInto(buffer, offset + count)
            count += packet.size
            if (packet.size < 512) break
        }
        return count
    }

    override fun clearHalt() {
        haltsCleared++
    }

    override fun close() {
        isClosed = true
    }

    companion object {
        const val MILLIS_PER_READ = 0.1
    }
}

fun a6600(picture: () -> ByteArray?): FakeUsb.(Command) -> Unit = { command ->
    answerLikeA6600(command, if (command.code == Operation.GET_OBJECT) picture() else null)
}

fun container(type: Int, code: Int, transaction: Int, data: ByteArray = ByteArray(0), length: Int = 12 + data.size): ByteArray {
    val header = ByteArray(12)
    header.put32(0, length)
    header.put16(4, type)
    header.put16(6, code)
    header.put32(8, transaction)
    return header + data
}

/** Not a picture that could be drawn, but built like a JPEG of [size] bytes: a table, the head of a scan, random data, the end mark. */
fun jpeg(size: Int, seed: Int = 1): ByteArray {
    val head = bytesOf("ffd8 ffdb 0004 0000 ffda 0008 0101 0000 3f00")
    val data = Random(seed).nextBytes(size - head.size - 2)
    for (i in data.indices) if (data[i] == 0xff.toByte()) data[i] = 0x7f
    // An FF in the data has a 00 behind it.
    for (i in 0 until data.size - 1 step 50) bytesOf("ff00").copyInto(data, i)
    return head + data + bytesOf("ffd9")
}

/** The data of GetObject 0xffffc002: 1012 bytes that the a6600 really sent, with other numbers at the start, then the JPEG. */
fun livePicture(jpeg: ByteArray, offset: Int = 1012, size: Int = jpeg.size): ByteArray {
    val header = saved("header.bin")
    header.put32(0, offset)
    header.put32(4, size)
    return header + jpeg
}

fun saved(name: String): ByteArray = File(System.getProperty("a6600"), name).readBytes()

class Lines : EventLog {
    val all = ArrayList<String>()

    override fun line(text: String) {
        all += text
    }

    override fun toString() = all.joinToString("\n")
}

fun bytesOf(hex: String): ByteArray = hex.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
