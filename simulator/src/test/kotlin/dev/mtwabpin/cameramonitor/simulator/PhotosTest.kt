package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.CameraException
import dev.mtwabpin.cameramonitor.ptp.FrameMailbox
import dev.mtwabpin.cameramonitor.ptp.LivePictureLoop
import dev.mtwabpin.cameramonitor.ptp.Operation
import dev.mtwabpin.cameramonitor.ptp.PHOTO_HANDLE
import dev.mtwabpin.cameramonitor.ptp.PhotoCollector
import dev.mtwabpin.cameramonitor.ptp.PhotoFormat
import dev.mtwabpin.cameramonitor.ptp.PhotoInfo
import dev.mtwabpin.cameramonitor.ptp.PhotoStore
import dev.mtwabpin.cameramonitor.ptp.PhotoTarget
import dev.mtwabpin.cameramonitor.ptp.SonyCamera
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app's photo collector against the simulated camera, which hangs with a photo and crashes when it is asked too early. */
class PhotosTest {
    private val clock = FakeClock()
    private val log = StringBuilder()
    private val mailbox = FrameMailbox()
    private val saved = LinkedHashMap<String, ByteArray>()
    private val parts = ArrayList<ByteArray>()
    private var onPiece: (Int) -> Unit = {}

    private val store = object : PhotoStore {
        override fun begin(photo: PhotoInfo, isOnCard: Boolean): PhotoTarget {
            val out = ByteArrayOutputStream()
            return object : PhotoTarget {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    out.write(bytes, offset, length)
                    onPiece(out.size())
                }
                override fun complete() { check(saved.put(photo.name, out.toByteArray()) == null) { "twice" } }
                override fun incomplete(isStillInCamera: Boolean) { parts += out.toByteArray() }
            }
        }

        override fun notHandedOver() = Unit
    }

    private fun camera(memory: PhotoMemory, mode: SimulatedMode = SimulatedMode.PHOTO) =
        SimulatedCamera(MarkedPictures(), mode, clock, memory)

    private fun file(name: String, size: Int) = SimulatedFile(
        name, if (name.endsWith("JPG")) PhotoFormat.JPEG else PhotoFormat.SONY_RAW, ByteArray(size) { (it * 31 + size).toByte() })

    /** Connects and runs the live picture for [seconds] of the fake clock; [each] is called between the pictures with the time so far. */
    private fun run(simulated: SimulatedCamera, seconds: Double, each: (Double) -> Unit = {}): Long {
        val camera = SonyCamera(simulated, { log.appendLine(it) }, clock)
        camera.connect()
        val sleep = { millis: Long -> clock.advanceMillis(maxOf(1, millis)) }
        val before = mailbox.published
        val begin = clock.nanos
        LivePictureLoop(camera, mailbox, { log.appendLine(it) }, PhotoCollector(camera, store, { log.appendLine(it) }, sleepMillis = sleep), sleep).run {
            clock.nanos += 100_000
            val now = (clock.nanos - begin) / 1e9
            each(now)
            now < seconds
        }
        camera.close()
        return mailbox.published - before
    }

    private fun assertFetched(vararg files: SimulatedFile) {
        assertEquals(files.map { it.name }, saved.keys.toList())
        files.forEach { assertArrayEquals(it.name, it.content, saved[it.name]) }
        assertTrue(parts.isEmpty())
    }

    @Test fun hangsUntilThePhotoIsFetched() {
        val memory = PhotoMemory()
        assertTrue(memory.shoot(listOf(file("A.JPG", 5000)), clock.nanos))
        assertTrue(memory.isStuck)
        assertFalse("a camera that hangs takes no photo", memory.shoot(listOf(file("B.JPG", 5000)), clock.nanos))
        run(camera(memory), 1.0)
        assertFalse(memory.isStuck)
        assertTrue(memory.shoot(listOf(file("B.JPG", 5000)), clock.nanos))
    }

    @Test fun crashesWhenAskedTooEarly() {
        for (operation in listOf(Operation.GET_OBJECT_INFO, Operation.GET_OBJECT)) for (hasPhoto in listOf(false, true)) {
            val memory = PhotoMemory()
            if (hasPhoto) memory.shoot(listOf(file("A.JPG", 5000)), clock.nanos + 1_000_000)
            val simulated = camera(memory)
            val host = TestHost(simulated)
            host.start()
            assertThrows(Exception::class.java) { host.ask(operation, PHOTO_HANDLE) }
            assertTrue(simulated.hasCrashed)
            assertThrows(Exception::class.java) { host.openSession() }
        }
    }

    @Test fun photoTakenWhileTheLivePictureRuns() {
        for (mode in SimulatedMode.entries) {
            saved.clear()
            val memory = PhotoMemory()
            val simulated = camera(memory, mode)
            val files = arrayOf(file("A.ARW", 3_000_000), file("A.JPG", 700_000))
            var freeAfter = 0.0
            val pictures = run(simulated, 5.0) { now ->
                if (now > 1 && saved.isEmpty() && !memory.isStuck) memory.shoot(files.asList(), clock.nanos + 500_000_000)
                if (freeAfter == 0.0 && saved.size == 2) freeAfter = now
            }
            assertFetched(*files)
            assertFalse(simulated.hasCrashed)
            assertTrue("free after $freeAfter s", freeAfter in 1.5..2.1)
            val expected = 5L * mode.picturesPerSecond
            assertTrue("$pictures of $expected pictures", pictures >= expected - 5)
        }
    }

    @Test fun photosThatWaitAtTheStart() {
        val memory = PhotoMemory()
        val files = Array(12) { file("P$it.${if (it % 2 == 0) "ARW" else "JPG"}", 100_000 + it * 512) }
        memory.shoot(files.asList(), clock.nanos)
        run(camera(memory), 1.0)
        assertFetched(*files)
    }

    @Test fun rawOf25Megabytes() {
        val memory = PhotoMemory()
        val raw = file("R.ARW", 25_000_000)
        memory.shoot(listOf(raw), clock.nanos)
        run(camera(memory), 1.0)
        assertFetched(raw)
    }

    @Test fun longExposure() {
        val memory = PhotoMemory()
        val simulated = camera(memory)
        val photo = file("L.JPG", 100_000)
        memory.shoot(listOf(photo), clock.nanos + 35_000_000_000)
        run(simulated, 36.0)
        assertFetched(photo)
        assertFalse(simulated.hasCrashed)
    }

    @Test fun oldNumberAfterAPhoto() {
        val memory = PhotoMemory(oldNumberMillis = 60)
        val simulated = camera(memory)
        val photo = file("A.JPG", 100_000)
        memory.shoot(listOf(photo), clock.nanos)
        run(simulated, 2.0)
        assertFetched(photo)
        assertFalse(simulated.hasCrashed)
    }

    @Test fun cableOutInTheMiddleAndInAgain() {
        val memory = PhotoMemory()
        val simulated = camera(memory)
        val photo = file("A.ARW", 5_000_000)
        memory.shoot(listOf(photo), clock.nanos)
        onPiece = { if (it > 2_000_000) simulated.fault = Fault.UNPLUGGED }
        assertThrows(CameraException.Gone::class.java) { run(simulated, 1.0) }
        assertTrue(saved.isEmpty())
        assertTrue(parts.single().size in 2_000_000..2_100_000)
        parts.clear()
        onPiece = {}
        run(camera(memory), 1.0)
        assertFetched(photo)
    }
}
