package dev.mtwabpin.cameramonitor.ptp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureTest {
    private val log = Lines()
    private val frame = JpegFrame()
    private lateinit var camera: SonyCamera

    private fun connect(usb: FakeUsb): FakeUsb {
        camera = SonyCamera(usb, log) { usb.clock.nanos }
        camera.connect()
        usb.timeouts.clear()
        return usb
    }

    /** Connects like the a6600; from then on [answer] decides. */
    private fun connectThen(answer: FakeUsb.(Command) -> Unit) = connect(FakeUsb(camera = a6600 { null })).also { it.camera = answer }

    private fun JpegFrame.content() = bytes.copyOfRange(offset, offset + length)

    /** A JPEG for which the whole data phase, with its container header, has [bytes] bytes. */
    private fun jpegForTransfer(bytes: Int, seed: Int = 1) = jpeg(bytes - 12 - 1012, seed)

    @Test
    fun `reads a picture in parts of 16 KB`() {
        val picture = jpeg(152_064)
        val usb = connect(FakeUsb(camera = a6600 { livePicture(picture) }))
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertArrayEquals(picture, frame.content())
        assertEquals(12 + 1012, frame.offset)
        assertEquals(1, frame.number)
        assertEquals(0, usb.timeouts.size)
    }

    @Test
    fun `reads pictures of whole packets, with and without an empty packet, in reads of any size`() {
        // By its saved header the a6600 sends 299 packets: 12 and 1012 bytes, and 152,064 for the JPEG.
        for (size in listOf(2048, 16 * 1024, 32 * 1024, 299 * 512, 300 * 1024, 700 * 1024)) {
            for (perRead in listOf(512, 1024, 16 * 1024, 1024 * 1024)) {
                for (emptyPacket in listOf(false, true)) {
                    var picture = ByteArray(0)
                    val usb = connect(FakeUsb(mostPerRead = perRead, emptyPacketAtEnd = emptyPacket, camera = a6600 { livePicture(picture) }))
                    for (seed in 1..3) {
                        picture = jpegForTransfer(size, seed)
                        val name = "$size bytes, $perRead per read, empty packet $emptyPacket, picture $seed"
                        assertEquals(name, LiveResult.NEW, camera.nextPicture(frame))
                        assertArrayEquals(name, picture, frame.content())
                    }
                    assertEquals(0, usb.timeouts.size)
                }
            }
        }
    }

    @Test
    fun `reads sizes around a packet and around 16 KB`() {
        for (size in listOf(1100, 1535, 1536, 1537, 16383, 16385, 16384 + 511, 16384 + 512, 16384 + 513)) {
            connect(FakeUsb(camera = a6600 { livePicture(jpegForTransfer(size)) }))
            assertEquals("$size", LiveResult.NEW, camera.nextPicture(frame))
            assertArrayEquals("$size", jpegForTransfer(size), frame.content())
        }
    }

    @Test
    fun `the response can come in the same read as the end of the data`() {
        // Without an empty packet, and with a read that is bigger than the data, USB itself joins them.
        val picture = jpegForTransfer(4096)
        val usb = connect(FakeUsb(camera = a6600 { livePicture(picture) }))
        val before = usb.clock.nanos
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertArrayEquals(picture, frame.content())
        assertEquals("one read", 100_000, usb.clock.nanos - before)

        // Also when the data doesn't end with a packet.
        usb.camera = { send(container(2, it.code, it.transaction, livePicture(jpeg(3001, 2))) + container(3, 0x2001, it.transaction)) }
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertArrayEquals(jpeg(3001, 2), frame.content())
    }

    @Test
    fun `the container header can come alone`() {
        val data = livePicture(jpeg(30_000))
        connectThen {
            send(container(2, it.code, it.transaction, length = 12 + data.size))
            send(data)
            send(container(3, 0x2001, it.transaction))
        }
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertArrayEquals(jpeg(30_000), frame.content())
    }

    @Test
    fun `keeps the same buffer`() {
        connect(FakeUsb(camera = a6600 { livePicture(jpeg(150_000)) }))
        val bytes = frame.bytes
        repeat(5) { camera.nextPicture(frame) }
        assertSame(bytes, frame.bytes)
    }

    @Test
    fun `makes a bigger buffer only once`() {
        var seed = 0
        connect(FakeUsb(camera = a6600 { livePicture(jpeg(600_000, ++seed)) }))
        camera.nextPicture(frame)
        val bytes = frame.bytes
        repeat(5) { assertEquals(LiveResult.NEW, camera.nextPicture(frame)) }
        assertSame(bytes, frame.bytes)
    }

    @Test
    fun `the arrival is the moment of the last byte of the data`() {
        // 41 KB are three reads, the response is a fourth.
        val usb = connect(FakeUsb(camera = a6600 { livePicture(jpeg(40_000)) }))
        val before = usb.clock.nanos
        camera.nextPicture(frame)
        assertEquals(300_000, frame.arrivalNanos - before)
        assertEquals(400_000, usb.clock.nanos - before)
    }

    @Test
    fun `too early, new, repeated and new again`() {
        var data: ByteArray? = null
        connect(FakeUsb(camera = a6600 { data }))
        assertEquals(LiveResult.TOO_EARLY, camera.nextPicture(frame))
        assertEquals(0, frame.length)
        data = livePicture(jpeg(20_000, 1))
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertEquals(1, frame.number)
        assertEquals(LiveResult.REPEATED, camera.nextPicture(frame))
        assertEquals(1, frame.number)
        data = null
        assertEquals(LiveResult.TOO_EARLY, camera.nextPicture(frame))
        data = livePicture(jpeg(20_000, 2))
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertEquals(2, frame.number)
    }

    @Test
    fun `nonsense in the picture header is a broken picture and the next one works`() {
        val whole = jpeg(20_000)
        val broken = mapOf(
            "offset behind the end" to livePicture(whole, offset = 30_000),
            "size too big" to livePicture(whole, size = 20_001),
            "offset negative" to livePicture(whole, offset = -1),
            "size negative" to livePicture(whole, size = -5),
            "both overflow" to livePicture(whole, offset = Int.MAX_VALUE, size = Int.MAX_VALUE),
            "size zero" to livePicture(whole, size = 0),
            "offset zero" to livePicture(whole, offset = 0),
            "wrong place" to livePicture(whole, offset = 1000),
            "no start mark" to livePicture(whole.copyOf().also { it[0] = 1 }),
            "no end mark" to livePicture(whole.copyOf().also { it[19_999] = 1 }),
            "cut off and filled with zeros" to livePicture(whole.copyOf(9_000).copyOf(20_000)),
            "seven bytes" to ByteArray(7),
            "nothing" to ByteArray(0),
        )
        var data = ByteArray(0)
        val usb = connect(FakeUsb(camera = a6600 { data }))
        var number = 0
        for ((name, bytes) in broken) {
            data = bytes
            assertEquals(name, LiveResult.BROKEN, camera.nextPicture(frame))
            assertEquals(name, 0, frame.length)
            data = livePicture(jpeg(20_000, 100 + number))
            assertEquals(name, LiveResult.NEW, camera.nextPicture(frame))
            assertEquals(name, ++number, frame.number.toInt())
        }
        assertEquals(0, usb.timeouts.size)
    }

    @Test
    fun `an OK without any data is a broken picture`() {
        connectThen { answer(it) }
        assertEquals(LiveResult.BROKEN, camera.nextPicture(frame))
    }

    /** What the a6600 seems to do: a block of the same size every time, whatever the JPEG in it needs. */
    private fun block(jpeg: ByteArray, filling: ByteArray) = livePicture(jpeg + filling.copyOfRange(jpeg.size, filling.size))

    @Test
    fun `the filling behind the JPEG doesn't count`() {
        val longer = jpeg(152_064, 99)
        val fillings = mapOf(
            "zeros" to ByteArray(152_064),
            "something else than zeros" to longer,
        )
        for ((name, filling) in fillings) {
            var data = ByteArray(0)
            connect(FakeUsb(camera = a6600 { data }))
            log.all.clear()
            for ((i, size) in listOf(18_000, 31_000, 24_000).withIndex()) {
                val picture = jpeg(size, i)
                data = block(picture, filling)
                assertEquals(name, LiveResult.NEW, camera.nextPicture(frame))
                assertArrayEquals(name, picture, frame.content())
                // Only the picture decides whether it is the same again.
                data = block(picture, jpeg(152_064, 100 + i))
                assertEquals(name, LiveResult.REPEATED, camera.nextPicture(frame))
            }
            assertEquals("logged once", listOf("live picture: 152064 bytes, the JPEG has 18000 of them, behind it: $name"), log.all)
        }
    }

    @Test
    fun `a JPEG that fills its size`() {
        connect(FakeUsb(camera = a6600 { livePicture(jpeg(20_000)) }))
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertArrayEquals(jpeg(20_000), frame.content())
        assertEquals("live picture: 20000 bytes, the JPEG has 20000 of them, behind it: nothing", log.all.last())
    }

    @Test
    fun `without any proper end the pictures count with their full size`() {
        val pictures = List(3) { jpeg(20_480, it).also { bytes -> bytesOf("00112233445566778899aabbccddeeff").copyInto(bytes, 20_464) } }
        var data = livePicture(pictures[0])
        connect(FakeUsb(camera = a6600 { data }))
        log.all.clear()
        for ((i, picture) in pictures.withIndex()) {
            data = livePicture(picture)
            assertEquals(LiveResult.NEW, camera.nextPicture(frame))
            assertArrayEquals(picture, frame.content())
            assertEquals(i + 1L, frame.number)
            assertEquals(LiveResult.REPEATED, camera.nextPicture(frame))
        }
        val expected = "live picture: no proper end in 20480 bytes, the last are 00 11 22 33 44 55 66 77 88 99 aa bb cc dd ee ff"
        assertEquals("logged once", listOf(expected), log.all)
    }

    @Test
    fun `after the first proper end a picture without one is broken`() {
        val without = livePicture(jpeg(20_000, 1).copyOf(19_998) + ByteArray(2) { 1 })
        var data = without
        connect(FakeUsb(camera = a6600 { data }))
        assertEquals("none seen yet", LiveResult.NEW, camera.nextPicture(frame))
        data = livePicture(jpeg(20_000, 2))
        assertEquals("the first one", LiveResult.NEW, camera.nextPicture(frame))
        data = without
        assertEquals("missing now", LiveResult.BROKEN, camera.nextPicture(frame))
        assertEquals(0, frame.length)
        data = livePicture(jpeg(20_000, 3))
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertEquals(3, frame.number)
    }

    @Test
    fun `less data than announced`() {
        val usb = connectThen {
            send(container(2, it.code, it.transaction, livePicture(jpeg(9_000)), length = 5_000_000))
            send(container(3, 0x2001, it.transaction))
        }
        assertEquals("the whole JPEG is there", LiveResult.NEW, camera.nextPicture(frame))
        usb.camera = {
            send(container(2, it.code, it.transaction, livePicture(jpeg(30_000)).copyOf(20_000), length = 31_024))
            send(container(3, 0x2001, it.transaction))
        }
        assertEquals("a part is missing", LiveResult.BROKEN, camera.nextPicture(frame))
        usb.camera = a6600 { livePicture(jpeg(9_000, 3)) }
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertEquals(0, usb.timeouts.size)
    }

    @Test
    fun `a senseless container is thrown away and the picture asked for again`() {
        for (length in listOf(0, 11, 100_000_000, -1)) {
            var isFirst = true
            val usb = connectThen {
                if (isFirst) send(container(2, it.code, it.transaction, livePicture(jpeg(50_000)), length)) else answer(it, data = livePicture(jpeg(9_000)))
                isFirst = false
            }
            assertEquals("$length", LiveResult.NEW, camera.nextPicture(frame))
            assertArrayEquals("$length", jpeg(9_000), frame.content())
            assertTrue("the buffer stays small", frame.bytes.size < 1_000_000)
            assertEquals("only the short wait of the throwing away", listOf(50), usb.timeouts)
        }
    }

    @Test
    fun `senseless twice is an error`() {
        connectThen { send(ByteArray(3000) { 0x11 }) }
        assertThrows(CameraException.BadAnswer::class.java) { camera.nextPicture(frame) }
    }

    @Test
    fun `half an answer and then silence is no answer`() {
        var asked = 0
        connectThen { if (++asked == 1) send(container(2, it.code, it.transaction, livePicture(jpeg(50_000))).copyOf(20_000)) }
        val e = assertThrows(CameraException.NoAnswer::class.java) { camera.nextPicture(frame) }
        assertEquals(Operation.GET_OBJECT, e.operation)
        assertEquals("asked twice", 2, asked)
    }

    @Test
    fun `one lost answer is asked for again`() {
        var asked = 0
        val usb = connectThen { if (++asked == 2) answer(it, data = livePicture(jpeg(9_000))) }
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertEquals(0, usb.haltsCleared)
    }

    @Test
    fun `an answer that comes too late is not taken for the next one`() {
        var late: Command? = null
        connectThen { command ->
            val before = late
            if (before == null) {
                late = command
            } else {
                answer(before, data = livePicture(jpeg(30_000, 1)))
                answer(command, data = livePicture(jpeg(20_000, 2)))
            }
        }
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertArrayEquals(jpeg(20_000, 2), frame.content())
        assertTrue("$log", "skipped an old answer: type 2, code 1009" in log.all)
    }

    @Test
    fun `an event between the answers is skipped`() {
        connectThen {
            send(container(4, 0xc203, 0, ByteArray(4)))
            send(container(2, it.code, it.transaction, livePicture(jpeg(9_000))))
            send(container(4, 0xc203, 0, ByteArray(4)))
            send(container(3, 0x2001, it.transaction))
        }
        assertEquals(LiveResult.NEW, camera.nextPicture(frame))
        assertArrayEquals(jpeg(9_000), frame.content())
    }

    @Test
    fun `an unplugged cable is reported at once`() {
        val usb = connectThen { isUnplugged = true }
        assertThrows(CameraException.Gone::class.java) { camera.nextPicture(frame) }
        assertEquals(0, usb.timeouts.size)
    }

    @Test
    fun `other response codes are refusals`() {
        connectThen { answer(it, 0x2002) }
        val e = assertThrows(CameraException.Refused::class.java) { camera.nextPicture(frame) }
        assertEquals(0x2002, e.response)
    }
}
