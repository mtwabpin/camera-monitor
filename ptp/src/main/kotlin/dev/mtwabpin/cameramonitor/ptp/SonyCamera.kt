package dev.mtwabpin.cameramonitor.ptp

import java.io.IOException
import java.util.zip.CRC32

/** What went wrong with the camera, sorted by what the owner can do about it. */
sealed class CameraException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    /** Cable out, camera off or asleep. */
    class Gone(cause: Throwable? = null) : CameraException("the camera is gone", cause)

    /** Connected, but silent. */
    class NoAnswer(val operation: Int, cause: Throwable? = null) : CameraException("no answer to %04x".format(operation), cause)

    /** The camera answered with an error code, for example because it isn't in PC Remote mode. */
    class Refused(val operation: Int, val response: Int) : CameraException("%04x answered %04x".format(operation, response))

    /** The answer makes no sense. */
    class BadAnswer(message: String) : CameraException(message)
}

enum class LiveResult {
    /** The frame holds a picture that is different from the one before. */
    NEW,

    /** The camera sent the same picture again. */
    REPEATED,

    /** The camera has no new picture yet (0x200f). */
    TOO_EARLY,

    /** The answer held no usable JPEG. */
    BROKEN,
}

/** A Sony camera in PC Remote mode. All calls block and belong on one thread. */
class SonyCamera(
    private val transport: PtpTransport,
    private val log: EventLog,
    internal val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val connection = PtpConnection(transport, log, nanoTime)
    private val answer = JpegFrame()
    private val livePicture = intArrayOf(LIVE_PICTURE_HANDLE.toInt())
    private var hasSession = false
    private var isClosed = false

    private val crc = CRC32()
    private var pictures = 0L
    private var lastCrc = 0L
    private var lastLength = 0

    /** Whether this camera ends its JPEGs with FFD9. Not measured on the a6600, so it only counts after it was seen once. */
    private var sendsEndMark = false
    private var hasLoggedEnd = false

    /** The start sequence of tools/lv.c. Afterwards [nextPicture] works. */
    @Throws(CameraException::class)
    fun connect() {
        pictures = 0
        try {
            start(closeOldSession = true)
        } catch (e: CameraException) {
            if (e is CameraException.Gone || e is CameraException.Refused) throw e
            log.line("start failed: ${e.message}; trying once more")
            connection.reset()
            start(closeOldSession = false)
        }
    }

    private fun start(closeOldSession: Boolean) {
        var opened = step("open session", Operation.OPEN_SESSION, 1)
        if (opened == Response.SESSION_ALREADY_OPEN && closeOldSession) {
            // Left over from an app that was stopped. Begin afresh; if the camera doesn't want to, the old session works too.
            step("close the old session", Operation.CLOSE_SESSION)
            opened = step("open session", Operation.OPEN_SESSION, 1)
        }
        if (opened != Response.OK && opened != Response.SESSION_ALREADY_OPEN) throw CameraException.Refused(Operation.OPEN_SESSION, opened)
        hasSession = true
        mustWork("connect 1", Operation.SONY_CONNECT, 1, 0, 0)
        mustWork("connect 2", Operation.SONY_CONNECT, 2, 0, 0)
        mustWork("extension info", Operation.SONY_EXTENSION_INFO, 0xc8)
        mustWork("connect 3", Operation.SONY_CONNECT, 3, 0, 0)
    }

    private fun mustWork(name: String, operation: Int, vararg parameters: Int) {
        val response = step(name, operation, *parameters)
        if (response != Response.OK) throw CameraException.Refused(operation, response)
    }

    private fun step(name: String, operation: Int, vararg parameters: Int): Int {
        val response = connection.transact(operation, parameters, answer, ANSWER_MILLIS)
        log.line("$name: %04x, %d bytes".format(response, connection.dataLength))
        return response
    }

    /** All properties (0x9209) whose value is a number. */
    @Throws(CameraException::class)
    fun properties(): List<SonyProperty> {
        val response = connection.transact(Operation.SONY_ALL_PROPERTIES, NO_PARAMETERS, answer, ANSWER_MILLIS)
        if (response != Response.OK) throw CameraException.Refused(Operation.SONY_ALL_PROPERTIES, response)
        val from = connection.dataOffset
        return PropertyParser(answer.bytes, from, from + connection.dataLength, log).parse()
    }

    /**
     * Asks once for the live picture and puts it into [into]. After a silence or a senseless answer it asks a second time before it gives up.
     * Unless the result is NEW or REPEATED, the length in [into] is 0.
     */
    @Throws(CameraException::class)
    fun nextPicture(into: JpegFrame): LiveResult {
        into.length = 0
        val response = try {
            connection.transact(Operation.GET_OBJECT, livePicture, into, PICTURE_MILLIS)
        } catch (e: CameraException) {
            if (e is CameraException.Gone) throw e
            log.line("live picture: ${e.message}; asking again")
            connection.transact(Operation.GET_OBJECT, livePicture, into, PICTURE_MILLIS)
        }
        return when (response) {
            Response.OK -> check(into)
            Response.ACCESS_DENIED -> LiveResult.TOO_EARLY
            else -> throw CameraException.Refused(Operation.GET_OBJECT, response)
        }
    }

    /** The data: offset of the JPEG (4 bytes), its size (4), other things about the picture, the JPEG. */
    private fun check(into: JpegFrame): LiveResult {
        val bytes = into.bytes
        val data = connection.dataOffset
        if (connection.dataLength < 8) return LiveResult.BROKEN
        val offset = bytes.u32(data)
        val size = bytes.u32(data + 4)
        if (offset < 8 || size < 4 || offset + size > connection.dataLength) return LiveResult.BROKEN
        val first = data + offset.toInt()
        if (bytes[first] != 0xff.toByte() || bytes[first + 1] != 0xd8.toByte()) return LiveResult.BROKEN
        val until = first + size.toInt()
        val end = endOfJpeg(bytes, first + 2, until)
        if (end >= 0) {
            sendsEndMark = true
        } else if (sendsEndMark) {
            return LiveResult.BROKEN
        } else if (!hasLoggedEnd) {
            hasLoggedEnd = true
            val last = (maxOf(first, until - 16) until until).joinToString(" ") { "%02x".format(bytes[it]) }
            log.line("live picture: no end mark in $size bytes, the last are $last")
        }
        val length = (if (end >= 0) end else until) - first

        into.offset = first
        into.length = length
        into.arrivalNanos = connection.dataArrivalNanos
        crc.reset()
        crc.update(bytes, first, length)
        val isNew = pictures == 0L || crc.value != lastCrc || length != lastLength
        if (isNew) pictures++
        lastCrc = crc.value
        lastLength = length
        into.number = pictures
        return if (isNew) LiveResult.NEW else LiveResult.REPEATED
    }

    /** The position behind the end mark FFD9, or -1. The camera may fill up the size with zeros or a little of something else. */
    private fun endOfJpeg(bytes: ByteArray, from: Int, until: Int): Int {
        var end = until
        while (end > from && bytes[end - 1] == 0.toByte()) end--
        val stop = maxOf(from, end - MAX_JUNK)
        for (i in end - 2 downTo stop) if (bytes[i] == 0xff.toByte() && bytes[i + 1] == 0xd9.toByte()) return i + 2
        return -1
    }

    /** Closes the session when the camera still answers, and the transport. Never throws. */
    override fun close() {
        if (isClosed) return
        isClosed = true
        try {
            if (hasSession && connection.inStep) {
                val response = connection.transact(Operation.CLOSE_SESSION, NO_PARAMETERS, answer, CLOSE_MILLIS)
                log.line("close session: %04x".format(response))
            }
        } catch (e: Exception) {
            log.line("close session: ${e.message}")
        }
        try {
            transport.close()
        } catch (e: Exception) {
            log.line("close: ${e.message}")
        }
    }

    private companion object {
        val NO_PARAMETERS = IntArray(0)
        const val ANSWER_MILLIS = 3000

        /** The usual answer takes 4 ms. */
        const val PICTURE_MILLIS = 1000
        const val CLOSE_MILLIS = 500
        const val MAX_JUNK = 2048
    }
}
