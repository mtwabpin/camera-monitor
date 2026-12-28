package dev.mtwabpin.cameramonitor.session

import dev.mtwabpin.cameramonitor.ptp.PhotoFormat
import dev.mtwabpin.cameramonitor.simulator.SimulatedFile
import java.util.concurrent.atomic.AtomicInteger

/** What one press of the simulated shutter leaves in the camera. */
enum class SimulatedShot(private val jpegs: Int, private val withRaw: Boolean) {
    JPEG(1, false),
    RAW_AND_JPEG(1, true),
    THREE_JPEGS(3, false);

    /** Takes a moment. The JPEGs show the test pattern; the RAW file has the size of a real one, but no picture in it. */
    fun files(): List<SimulatedFile> {
        val drawing = TestPictures()
        return List(jpegs) {
            val number = counter.incrementAndGet()
            val name = "SIM%05d".format(number)
            val raw = if (withRaw) SimulatedFile("$name.ARW", PhotoFormat.SONY_RAW, RAW_BYTES, ::fillRaw) else null
            listOfNotNull(raw, SimulatedFile("$name.JPG", PhotoFormat.JPEG, drawing.jpeg(3000, 2000, number.toLong(), 0)))
        }.flatten()
    }

    private companion object {
        const val RAW_BYTES = 25_000_000
        val counter = AtomicInteger()

        fun fillRaw(bytes: ByteArray, at: Int, size: Int) {
            for (i in 0 until size) bytes[at + i] = (i xor (i shr 8) xor (i shr 16)).toByte()
        }
    }
}
