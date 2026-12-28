package dev.mtwabpin.cameramonitor.ptp

/** Little-endian numbers, as everywhere in PTP. */
internal fun ByteArray.u16(at: Int): Int = (this[at].toInt() and 0xff) or ((this[at + 1].toInt() and 0xff) shl 8)

internal fun ByteArray.u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)

internal fun ByteArray.put16(at: Int, value: Int) {
    this[at] = value.toByte()
    this[at + 1] = (value shr 8).toByte()
}

internal fun ByteArray.put32(at: Int, value: Int) {
    put16(at, value)
    put16(at + 2, value shr 16)
}

/** Takes data in pieces. The array is reused, so read it only during the call. */
fun interface PieceSink {
    fun take(bytes: ByteArray, offset: Int, length: Int)
}

/**
 * One command at a time over the cable: sends it, collects the data however it is cut up, and returns the response code. Allocates nothing per
 * command, except when the buffer has to grow.
 */
internal class PtpConnection(
    private val transport: PtpTransport,
    private val log: EventLog,
    private val nanoTime: () -> Long,
) {
    private val command = ByteArray(HEADER + 4 * 5)
    private val waste = ByteArray(16 * 1024)
    private var transaction = 0

    /** False after a failed command: the rest of its answer may still arrive. The next command first reads that away. */
    var inStep = true
        private set

    /** The data of the last command: [dataLength] bytes at [dataOffset] of the buffer. Shorter than announced when the camera stopped early. */
    var dataOffset = 0
        private set
    var dataLength = 0
        private set

    /** How much data the camera said it would send. */
    var announcedLength = 0L
        private set

    /** When the last byte of the data arrived. */
    var dataArrivalNanos = 0L
        private set

    // The answer that is being received: the bytes from start until end of the buffer have arrived, but nobody has looked at them.
    private var start = 0
    private var end = 0
    private var lastReadNanos = 0L
    private var lastReadWasShort = false
    private var fruitless = 0

    /** Sends one command and returns the response code. Data goes straight into [into]. */
    fun transact(operation: Int, parameters: IntArray, into: JpegFrame, timeoutMillis: Int): Int =
        send(operation, parameters, into, timeoutMillis, null)

    /** Like [transact], but the data goes to [sink] piece by piece, because it can be large. Only [dataLength] stays. */
    fun stream(operation: Int, parameters: IntArray, buffer: JpegFrame, timeoutMillis: Int, sink: PieceSink): Int =
        send(operation, parameters, buffer, timeoutMillis, sink)

    private fun send(operation: Int, parameters: IntArray, into: JpegFrame, timeoutMillis: Int, sink: PieceSink?): Int = mapErrors(operation) {
        if (!inStep) drain()
        inStep = false
        transaction = if (operation == Operation.OPEN_SESSION) 0 else transaction + 1
        val length = HEADER + 4 * parameters.size
        command.put32(0, length)
        command.put16(4, ContainerType.COMMAND)
        command.put16(6, operation)
        command.put32(8, transaction)
        for (i in parameters.indices) command.put32(HEADER + 4 * i, parameters[i])
        transport.write(command, length, timeoutMillis)
        receive(operation, into, timeoutMillis, sink).also { inStep = true }
    }

    /** After a start that failed: both endpoints cleared, and nothing left to read. */
    fun reset() = mapErrors(0) {
        try {
            transport.clearHalt()
        } catch (e: TransportDisconnected) {
            throw e
        } catch (e: TransportException) {
            log.line("clearing the endpoints: ${e.message}")
        }
        drain()
        inStep = true
    }

    private inline fun <T> mapErrors(operation: Int, block: () -> T): T = try {
        block()
    } catch (e: TransportDisconnected) {
        throw CameraException.Gone(e)
    } catch (e: TransportException) {
        // Android can't tell a timeout from other errors, so all of them count as one.
        throw CameraException.NoAnswer(operation, e)
    }

    /** Reads until the camera is quiet. */
    private fun drain() {
        var bytes = 0L
        try {
            repeat(MAX_DRAIN_READS) { bytes += transport.read(waste, 0, waste.size, DRAIN_MILLIS) }
        } catch (e: TransportDisconnected) {
            throw e
        } catch (_: TransportException) {
            // Quiet, as hoped.
        }
        if (bytes > 0) log.line("threw away $bytes bytes of an old answer")
    }

    private fun receive(operation: Int, into: JpegFrame, timeoutMillis: Int, sink: PieceSink?): Int {
        start = 0
        end = 0
        dataOffset = 0
        dataLength = 0
        announcedLength = 0
        fruitless = 0
        lastReadWasShort = false
        var holdsData = false
        var stale = 0
        while (true) {
            if (end - start < HEADER) {
                // Nothing, an empty packet or a scrap. The data that is already there must stay.
                if (!holdsData) end = 0
                start = end
                val room = if (holdsData) PACKET else (into.bytes.size - PACKET) / PACKET * PACKET
                read(into, maxOf(room, PACKET), timeoutMillis)
                continue
            }
            val total = into.bytes.u32(start)
            val type = into.bytes.u16(start + 4)
            val code = into.bytes.u16(start + 6)
            val isOurs = into.bytes.u32(start + 8) == transaction.toLong()
            val limit = if (type != ContainerType.DATA) PACKET else if (sink != null && isOurs) MAX_STREAM else MAX_CONTAINER
            if (type < ContainerType.DATA || type > ContainerType.EVENT || total < HEADER || total > limit) {
                throw CameraException.BadAnswer("%04x: container of type %d with %d bytes".format(operation, type, total))
            }
            if (type == ContainerType.RESPONSE && isOurs) return code
            val isAnswer = type == ContainerType.DATA && isOurs && code == operation && !holdsData
            if (isAnswer) announcedLength = total - HEADER
            if (isAnswer && sink != null) {
                holdsData = true
                pass(into, total, timeoutMillis, sink)
                dataArrivalNanos = lastReadNanos
                continue
            }
            val containerEnd = if (type == ContainerType.DATA) collect(into, total.toInt(), timeoutMillis) else minOf(start + total.toInt(), end)
            if (isAnswer) {
                holdsData = true
                dataOffset = start + HEADER
                dataLength = containerEnd - dataOffset
                dataArrivalNanos = lastReadNanos
            } else {
                // From an app that was stopped in the middle, or from a command that was given up.
                log.line("skipped an old answer: type %d, code %04x".format(type, code))
                if (++stale > MAX_STALE) throw CameraException.BadAnswer("%04x: only old answers".format(operation))
            }
            start = containerEnd
        }
    }

    /**
     * Reads on until the [total] bytes of the container at [start] are there. Returns where it ends: that is earlier when the camera sent less
     * than announced and then its response.
     */
    private fun collect(into: JpegFrame, total: Int, timeoutMillis: Int): Int {
        val wanted = start + total
        while (end < wanted) {
            val at = end
            val transferEnded = lastReadWasShort
            read(into, (wanted - at + PACKET - 1) / PACKET * PACKET, timeoutMillis)
            if (transferEnded && isResponse(into.bytes, at)) return at
        }
        return wanted
    }

    /**
     * Hands on the data of the container at [start] while it arrives. Afterwards [start] is behind it, or at the response when the camera sent
     * less than announced.
     */
    private fun pass(into: JpegFrame, total: Long, timeoutMillis: Int, sink: PieceSink) {
        var left = total - HEADER
        start += HEADER
        while (true) {
            val count = minOf(left, (end - start).toLong()).toInt()
            if (count > 0) sink.take(into.bytes, start, count)
            start += count
            dataLength += count
            left -= count
            if (left == 0L) return
            val transferEnded = lastReadWasShort
            start = 0
            end = 0
            read(into, minOf(PIECE.toLong(), (left + PACKET - 1) / PACKET * PACKET).toInt(), timeoutMillis)
            if (transferEnded && isResponse(into.bytes, 0)) return
        }
    }

    /** Whether the last read brought exactly the response to the current command. */
    private fun isResponse(bytes: ByteArray, at: Int): Boolean {
        val length = end - at
        return length in HEADER..HEADER + 4 * 5 && bytes.u32(at) == length.toLong() && bytes.u16(at + 4) == ContainerType.RESPONSE &&
            bytes.u32(at + 8) == transaction.toLong()
    }

    private fun read(into: JpegFrame, length: Int, timeoutMillis: Int) {
        // One packet more than needed, so that the response also fits without growing again.
        into.ensureCapacity(end + length + PACKET, keep = end)
        val count = transport.read(into.bytes, end, length, timeoutMillis)
        lastReadNanos = nanoTime()
        lastReadWasShort = count % PACKET != 0 || count == 0
        end += count
        if (count < HEADER && ++fruitless > MAX_FRUITLESS_READS) throw CameraException.BadAnswer("only empty packets")
    }

    private companion object {
        const val HEADER = 12
        const val PACKET = PtpTransport.PACKET_SIZE

        /** The biggest live pictures seen are about 150 KB. A length above this is nonsense. */
        const val MAX_CONTAINER = 8 * 1024 * 1024

        /** A photo of the a6600 has up to about 50 MB. */
        const val MAX_STREAM = 1024 * 1024 * 1024
        const val PIECE = 64 * 1024
        const val MAX_STALE = 64
        const val MAX_FRUITLESS_READS = 16
        const val DRAIN_MILLIS = 50

        /** 64 MB: more than a photo that broke off. */
        const val MAX_DRAIN_READS = 4096
    }
}
