package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.PtpTransport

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

/** Answers like the owner's a6600, at the transport level. [mode] and [fault] can change at any time from any thread. */
class SimulatedCamera(
    private val pictures: PictureSource,
    @Volatile var mode: SimulatedMode = SimulatedMode.MOVIE_30P,
    private val nanoTime: () -> Long = System::nanoTime,
) : PtpTransport {
    @Volatile var fault: Fault = Fault.NONE

    override fun write(data: ByteArray, length: Int, timeoutMillis: Int): Unit = TODO()
    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int = TODO()
    override fun close(): Unit = TODO()
}
