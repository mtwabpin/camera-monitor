package dev.mtwabpin.cameramonitor.ptp

import java.io.IOException

/**
 * The cable: one bulk endpoint to the camera and one from it. Used by one thread at a time; only [close] may come from another thread, and it
 * makes a waiting call fail with [TransportDisconnected].
 */
interface PtpTransport : AutoCloseable {
    /** Sends [length] bytes of [data] as one bulk transfer. */
    @Throws(TransportException::class)
    fun write(data: ByteArray, length: Int, timeoutMillis: Int)

    /**
     * Reads at most [length] bytes to [offset] and returns the count. Like USB: it returns when the buffer part is full or when the camera ends
     * the transfer with a short packet; 0 is an empty packet. It may return fewer bytes than asked for although the transfer goes on.
     * [length] must be a multiple of [PACKET_SIZE], or a packet that doesn't fit is lost with an error.
     */
    @Throws(TransportException::class)
    fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int

    /** Clears both endpoints after an error. Does nothing when the transport can't. */
    fun clearHalt() {}

    override fun close()

    companion object {
        const val PACKET_SIZE = 512
    }
}

open class TransportException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Nothing arrived in time. The camera may still be there. */
class TransportTimeout(message: String = "timeout") : TransportException(message)

/** The cable is out, the camera is off or asleep, or the transport was closed. */
class TransportDisconnected(message: String = "disconnected", cause: Throwable? = null) : TransportException(message, cause)
