package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.ContainerType
import dev.mtwabpin.cameramonitor.ptp.LIVE_PICTURE_HANDLE
import dev.mtwabpin.cameramonitor.ptp.Operation
import dev.mtwabpin.cameramonitor.ptp.PHOTO_HANDLE
import dev.mtwabpin.cameramonitor.ptp.Property
import dev.mtwabpin.cameramonitor.ptp.PtpTransport
import dev.mtwabpin.cameramonitor.ptp.Response
import dev.mtwabpin.cameramonitor.ptp.TransportDisconnected
import dev.mtwabpin.cameramonitor.ptp.TransportException
import dev.mtwabpin.cameramonitor.ptp.TransportTimeout
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Draws the test pictures. On Android with Canvas, in tests with ImageIO. */
fun interface PictureSource {
    /** A JPEG of the test pattern for picture [number], [elapsedMillis] after the start. */
    fun jpeg(width: Int, height: Int, number: Long, elapsedMillis: Long): ByteArray
}

/** Sizes and rates measured on the a6600. */
enum class SimulatedMode(val width: Int, val height: Int, val picturesPerSecond: Int) {
    MOVIE_30P(1024, 576, 15),
    MOVIE_60P(1024, 576, 20),
    PHOTO(1024, 680, 30),
}

enum class Fault {
    NONE,

    /** The cable is out: every call fails as disconnected. */
    UNPLUGGED,

    /** The camera takes commands and never answers. */
    SILENT,

    /** The next live picture stops in the middle; afterwards the camera is silent. */
    HALF_ANSWER,

    /** Live pictures arrive complete, but the JPEG inside is damaged. */
    BROKEN_JPEG,
}

/**
 * What stands behind the JPEG. The a6600 very likely sends a block of the same size for every live picture: the one saved header names 152,064
 * bytes (297 x 512), while the JPEGs measured in movie mode have about 28 KB. That is likely, but not proven, and what fills the rest is unknown.
 */
enum class Filling {
    /** Nothing: the size in the header is the JPEG's own. */
    NONE,

    /** The size in the header is the block's; zeros up to its end. */
    ZEROS,

    /** The size in the header is the block's; behind the JPEG is what longer pictures before it left there, with their end marks. */
    OLD_PICTURE,
}

/**
 * Answers like the owner's a6600, at the transport level. [mode] and [fault] can change at any time from any thread.
 *
 * Measured on the real camera: the start sequence, the saved answers, "too early" (0x200f), sizes and rates. Assumed, because nobody tried it on
 * the camera: the codes for wrong commands (from the PTP standard), the 8 zero bytes that 0x9201 sends, and that a container with a wrong
 * length or type stalls the endpoints until [clearHalt].
 *
 * After [Fault.UNPLUGGED] or [close] it stays disconnected, as an open USB device does: plugging in again means a new object. After
 * [Fault.SILENT] and [Fault.HALF_ANSWER] it goes back to work with [Fault.NONE] and a new OpenSession.
 *
 * [photos] is what the shutter left in the camera's memory. How it behaves comes from the comments in libgphoto2 and AlphaWire, not from this
 * camera: d215 counts the files, its highest bit says that they can be fetched, and asking for a photo before that crashes the camera.
 */
class SimulatedCamera(
    private val pictures: PictureSource,
    mode: SimulatedMode = SimulatedMode.MOVIE_30P,
    private val nanoTime: () -> Long = System::nanoTime,
    val photos: PhotoMemory = PhotoMemory(),
) : PtpTransport {
    /** Guards everything below. Pictures are drawn without it, so that [mode], [fault] and [close] never wait for a drawing. */
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private val toHost = ArrayDeque<Transfer>()
    private var gone = false

    /** Commands are taken and thrown away until the next OpenSession without a fault. */
    private var stuck = false
    private var stalled: String? = null

    private var sessionOpen = false
    private var nextTransaction = 1L

    /** How many steps of the start sequence were done; the live picture works after [LIVE]. */
    private var startStep = 0
    private var schedule = Schedule(nanoTime(), mode.picturesPerSecond)
    private var sentNumber = 0L

    /** Asked for a photo that wasn't there or wasn't ready. It stays dead, like a camera that needs its battery taken out. */
    var hasCrashed = false
        get() = lock.withLock { field }
        private set

    /** The cable is in and [close] wasn't called. */
    val isConnected: Boolean get() = lock.withLock { !gone }

    /** How fast photos go over the cable, 0 for as fast as possible. */
     var photoBytesPerSecond = 0

    private val extensionInfo = saved("extinfo.bin")
    private val properties = saved("props.bin")
    private val pictureHeader = saved("header.bin")

    /**
     * The answer with the live picture. Used again for each one, because the next is made only after this one is read; so what a longer
     * picture leaves behind stays until something is written over it.
     */
    private var pictureAnswer = ByteArray(HEADER + pictureHeader.size + BLOCK)

    var mode: SimulatedMode = mode
        get() = lock.withLock { field }
        set(value) = lock.withLock {
            schedule.changeRate(value.picturesPerSecond, nanoTime())
            field = value
        }

    var fault: Fault = Fault.NONE
        get() = lock.withLock { field }
        set(value) = lock.withLock {
            field = value
            if (value == Fault.SILENT) {
                stuck = true
                toHost.clear()
            }
            if (value == Fault.UNPLUGGED) gone = true
            changed.signalAll()
        }

    var filling: Filling = Filling.OLD_PICTURE
        get() = lock.withLock { field }
        set(value) = lock.withLock { field = value }

    /** Takes one command container. While an answer is still unread, the camera takes nothing and this times out. */
    override fun write(data: ByteArray, length: Int, timeoutMillis: Int) {
        require(length in 0..data.size)
        val due = lock.withLock {
            await(timeoutMillis) { if (toHost.isEmpty() || stuck) Unit else null }
                ?: throw TransportTimeout("the camera takes no command before its last answer is read")
            val problem = containerProblem(data, length)
            if (stuck) {
                if (fault == Fault.SILENT || fault == Fault.HALF_ANSWER || problem != null) return
                if (data.u16(6) != Operation.OPEN_SESSION) return
                restart()
            }
            if (problem != null) {
                stalled = problem
                return
            }
            val parameters = LongArray((length - HEADER) / 4) { data.u32(HEADER + 4 * it) }
            answer(Command(data.u16(6), data.u32(8), parameters)) ?: return
        }
        val jpeg = pictures.jpeg(due.mode.width, due.mode.height, due.number, due.elapsedMillis)
        lock.withLock {
            checkConnected()
            if (!stuck) sendPicture(due.command, jpeg)
        }
    }

    /** [timeoutMillis] 0 waits without end, like UsbDeviceConnection.bulkTransfer. */
    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
        require(length > 0 && offset >= 0 && offset + length <= buffer.size)
        lock.withLock {
            val transfer = await(timeoutMillis) { toHost.firstOrNull() } ?: throw TransportTimeout()
            if (transfer.isPhoto && photoBytesPerSecond > 0) keepPace(transfer)
            val count = transfer.read(buffer, offset, length)
            if (transfer.finished) {
                toHost.removeFirst()
                if (transfer.isPhoto) photos.fetched(nanoTime())
            }
            if (count < 0) throw TransportException("overflow: a packet didn't fit into a read of $length bytes and is lost")
            return count
        }
    }

    /** Waits when the photo is ahead of [photoBytesPerSecond]; [close] and [fault] end the wait. */
    private fun keepPace(transfer: Transfer) {
        if (transfer.startedNanos == 0L) transfer.startedNanos = nanoTime()
        while (true) {
            checkConnected()
            val ahead = transfer.position * 1_000_000_000L / photoBytesPerSecond - (nanoTime() - transfer.startedNanos)
            if (ahead < 2_000_000) return
            try {
                changed.awaitNanos(ahead)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw TransportDisconnected("interrupted", e)
            }
        }
    }

    override fun clearHalt() = lock.withLock { stalled = null }

    override fun close() = lock.withLock {
        gone = true
        changed.signalAll()
    }

    /** Waits until [ready] returns something; null after the timeout. Everything that ends the connection wakes it. */
    private inline fun <T : Any> await(timeoutMillis: Int, ready: () -> T?): T? {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())
        while (true) {
            checkConnected()
            stalled?.let { throw TransportException("stalled: $it") }
            ready()?.let { return it }
            if (timeoutMillis != 0 && left <= 0) return null
            try {
                if (timeoutMillis == 0) changed.await() else left = changed.awaitNanos(left)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw TransportDisconnected("interrupted", e)
            }
        }
    }

    private fun checkConnected() {
        if (gone) throw TransportDisconnected()
    }

    private fun restart() {
        stuck = false
        toHost.clear()
        sessionOpen = false
        startStep = 0
    }

    /** Null when [data] is a well-formed command container. */
    private fun containerProblem(data: ByteArray, length: Int): String? = when {
        length !in HEADER..HEADER + 5 * 4 || length % 4 != 0 -> "$length bytes are no command container"
        data.u32(0) != length.toLong() -> "the container says ${data.u32(0)} bytes, but $length arrived"
        data.u16(4) != ContainerType.COMMAND -> "container type ${data.u16(4)} instead of a command"
        else -> null
    }

    /** Puts the answer into [toHost], or returns the picture that has to be drawn for it. */
    private fun answer(command: Command): DuePicture? {
        when {
            command.operation == Operation.OPEN_SESSION -> openSession(command)
            !sessionOpen && command.operation == Operation.GET_DEVICE_INFO ->
                if (command.transaction == 0L) sendData(command, deviceInfo()) else respond(command, INVALID_TRANSACTION)
            !sessionOpen -> respond(command, Response.SESSION_NOT_OPEN)
            command.transaction != nextTransaction -> respond(command, INVALID_TRANSACTION)
            else -> {
                nextTransaction = if (nextTransaction == LAST_TRANSACTION) 1 else nextTransaction + 1
                return answerInSession(command)
            }
        }
        return null
    }

    private fun openSession(command: Command) = when {
        sessionOpen -> respond(command, Response.SESSION_ALREADY_OPEN)
        command.transaction != 0L -> respond(command, INVALID_TRANSACTION)
        command.parameter(0) == 0L -> respond(command, INVALID_PARAMETER)
        else -> {
            sessionOpen = true
            nextTransaction = 1
            startStep = 0
            respond(command, Response.OK)
        }
    }

    private fun answerInSession(command: Command): DuePicture? {
        when (command.operation) {
            Operation.GET_DEVICE_INFO -> sendData(command, deviceInfo())
            Operation.CLOSE_SESSION -> {
                sessionOpen = false
                respond(command, Response.OK)
            }
            Operation.SONY_CONNECT -> connectStep(command)
            Operation.SONY_EXTENSION_INFO -> if (command.parameter(0) == 0xc8L) {
                if (startStep == 2) startStep = 3
                sendData(command, extensionInfo)
            } else {
                respond(command, INVALID_PARAMETER)
            }
            Operation.SONY_ALL_PROPERTIES -> {
                properties.putU16(currentValueOf(Property.PHOTOS_IN_MEMORY), photos.d215(nanoTime()))
                properties.putU16(currentValueOf(Property.SAVE_DESTINATION), photos.destination)
                sendData(command, properties)
            }
            Operation.GET_OBJECT_INFO -> if (command.parameter(0) == PHOTO_HANDLE) {
                photo()?.let { sendData(command, objectInfo(it.name, it.format, it.size)) }
            } else {
                respond(command, INVALID_OBJECT_HANDLE)
            }
            Operation.GET_OBJECT -> {
                if (command.parameter(0) != PHOTO_HANDLE) return livePicture(command)
                photo()?.let { sendPhoto(command, it) }
            }
            else -> respond(command, Response.OPERATION_NOT_SUPPORTED)
        }
        return null
    }

    /** The saved properties hold each of these once: code, type 4 (two bytes), get/set, enabled, factory value, current value. */
    private fun currentValueOf(property: Int): Int = (0 until properties.size - 10).first {
        properties.u16(it) == property && properties.u16(it + 2) == 4 && properties[it + 5].toInt() == 1
    } + 8

    /** The first photo, or null after a crash. */
    private fun photo(): SimulatedFile? = photos.ready(nanoTime()) ?: run {
        hasCrashed = true
        gone = true
        changed.signalAll()
        null
    }

    private fun sendPhoto(command: Command, file: SimulatedFile) {
        file.container.putHeader(file.container.size, ContainerType.DATA, command.operation, command.transaction)
        toHost.addLast(Transfer(file.container, file.container.size, isPhoto = true))
        respond(command, Response.OK)
    }

    /** 0x9201: step 1 starts over; step 2 needs step 1; step 3 needs step 2 and the extension info, and starts the live picture. */
    private fun connectStep(command: Command) {
        val step = command.parameter(0)
        when {
            step !in 1L..3L -> return respond(command, INVALID_PARAMETER)
            step == 1L -> startStep = 1
            step == 2L && startStep == 1 -> startStep = 2
            step == 3L && startStep == 3 -> {
                startStep = LIVE
                sentNumber = 0
                schedule = Schedule(nanoTime(), mode.picturesPerSecond)
            }
            else -> return respond(command, GENERAL_ERROR)
        }
        sendData(command, ByteArray(8))
    }

    private fun livePicture(command: Command): DuePicture? {
        if (command.parameter(0) != LIVE_PICTURE_HANDLE || startStep != LIVE) {
            respond(command, INVALID_OBJECT_HANDLE)
            return null
        }
        val number = schedule.newestAt(nanoTime())
        if (number <= sentNumber) {
            respond(command, Response.ACCESS_DENIED)
            return null
        }
        sentNumber = number
        return DuePicture(command, mode, number, schedule.elapsedMillis(number))
    }

    private fun sendPicture(command: Command, jpeg: ByteArray) {
        val jpegAt = HEADER + pictureHeader.size
        val block = maxOf(BLOCK, (jpeg.size + PACKET - 1) / PACKET * PACKET)
        if (pictureAnswer.size < jpegAt + block) pictureAnswer = pictureAnswer.copyOf(jpegAt + block)
        val bytes = pictureAnswer
        val broken = fault == Fault.BROKEN_JPEG
        val written = if (broken) jpeg.size * 3 / 4 else jpeg.size
        jpeg.copyInto(bytes, jpegAt, 0, written)
        if (filling == Filling.ZEROS) bytes.fill(0, jpegAt + written, jpegAt + block)
        if (broken) damage(bytes, jpegAt, written, block)

        val size = if (filling == Filling.NONE) written else block
        val length = jpegAt + size
        pictureHeader.copyInto(bytes, HEADER)
        bytes.putU32(HEADER, pictureHeader.size.toLong())
        bytes.putU32(HEADER + 4, size.toLong())
        bytes.putHeader(length, ContainerType.DATA, command.operation, command.transaction)
        if (fault == Fault.HALF_ANSWER) {
            stuck = true
            toHost.addLast(Transfer(bytes, length / 2 / PACKET * PACKET, ends = false))
        } else {
            toHost.addLast(Transfer(bytes, length))
            respond(command, Response.OK)
        }
    }

    /**
     * Overwrites the middle of a JPEG of which only the first [written] bytes are there. An old picture behind it loses its end marks: otherwise
     * its end would pass for this one's, and nobody could tell without decoding that the picture is damaged.
     */
    private fun damage(bytes: ByteArray, offset: Int, written: Int, block: Int) {
        for (i in maxOf(2, written / 2) until written) bytes[offset + i] = (i * 73).toByte()
        if (written > 2) bytes[offset + written - 1] = 0
        for (i in offset + written until offset + block - 1) {
            if (bytes[i] == 0xff.toByte() && bytes[i + 1] == 0xd9.toByte()) bytes[i + 1] = 0
        }
    }

    private fun sendData(command: Command, data: ByteArray) {
        val bytes = ByteArray(HEADER + data.size)
        bytes.putHeader(bytes.size, ContainerType.DATA, command.operation, command.transaction)
        data.copyInto(bytes, HEADER)
        toHost.addLast(Transfer(bytes, bytes.size))
        respond(command, Response.OK)
    }

    private fun respond(command: Command, code: Int) {
        val bytes = ByteArray(HEADER)
        bytes.putHeader(HEADER, ContainerType.RESPONSE, code, command.transaction)
        toHost.addLast(Transfer(bytes, HEADER))
    }

    private class Command(val operation: Int, val transaction: Long, val parameters: LongArray) {
        fun parameter(index: Int) = parameters.getOrElse(index) { 0L }
    }

    private class DuePicture(val command: Command, val mode: SimulatedMode, val number: Long, val elapsedMillis: Long)

    private companion object {
        const val HEADER = 12
        const val PACKET = PtpTransport.PACKET_SIZE
        const val LIVE = 4

        /** 297 packets, from the saved header. */
        const val BLOCK = 297 * PACKET
        const val LAST_TRANSACTION = 0xfffffffeL

        const val GENERAL_ERROR = 0x2002
        const val INVALID_TRANSACTION = 0x2004
        const val INVALID_OBJECT_HANDLE = 0x2009
        const val INVALID_PARAMETER = 0x201d

        fun saved(name: String): ByteArray =
            checkNotNull(SimulatedCamera::class.java.getResourceAsStream("/a6600/$name")) { "$name is missing" }.use { it.readBytes() }
    }
}

/** One bulk transfer to the host. With [ends] false the camera stops after [length] bytes, without the short packet that ends a transfer. */
private class Transfer(private val bytes: ByteArray, private val length: Int, private val ends: Boolean = true, val isPhoto: Boolean = false) {
    var position = 0
        private set
    var startedNanos = 0L
    var finished = false
        private set

    /** What a bulk read of [asked] bytes gets, 0 for an empty packet, or -1 when a packet was too long for the rest of the buffer. */
    fun read(buffer: ByteArray, offset: Int, asked: Int): Int {
        val left = length - position
        if (left > asked && asked % PACKET != 0) {
            val whole = asked / PACKET * PACKET
            val lost = minOf(PACKET, left - whole)
            position += whole + lost
            finished = lost < PACKET
            return -1
        }
        val count = minOf(left, asked)
        bytes.copyInto(buffer, offset, position, position + count)
        position += count
        // A full buffer ends the read before the host sees an empty packet; the next read gets it.
        finished = if (ends) left < asked || (left == asked && left % PACKET != 0) else position == length
        return count
    }

    private companion object {
        const val PACKET = PtpTransport.PACKET_SIZE
    }
}

/** Which picture is due when: number n at n / rate after the start, without drift. A new rate goes on from the newest picture. */
private class Schedule(private val startNanos: Long, private var rate: Int) {
    private var baseNanos = startNanos
    private var baseNumber = 0L

    /** 0 before the first picture. */
    fun newestAt(nanos: Long): Long = baseNumber + maxOf(0L, ((nanos - baseNanos + 1) * rate - 1) / SECOND)

    /** When picture [number] was due, as the time since the start. Only for the newest picture. */
    fun elapsedMillis(number: Long): Long = (dueNanos(number) - startNanos) / 1_000_000

    fun changeRate(newRate: Int, nanos: Long) {
        val newest = newestAt(nanos)
        baseNanos = dueNanos(newest)
        baseNumber = newest
        rate = newRate
    }

    private fun dueNanos(number: Long) = baseNanos + (number - baseNumber) * SECOND / rate

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
