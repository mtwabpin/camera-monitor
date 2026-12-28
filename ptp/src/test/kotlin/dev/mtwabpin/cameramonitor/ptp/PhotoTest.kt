package dev.mtwabpin.cameramonitor.ptp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.random.Random

class PhotoTest {
    private val log = Lines()
    private val clock = FakeClock()
    private val store = Store()

    /** d215 for each look; the last one stays. */
    private var numbers = mutableListOf(0)
    private var destination = 17
    private var looks = 0
    private var infos = 0
    private var fetches = 0

    /** Any use of the photo handle while the last d215 didn't say "ready": that crashes a camera. */
    private var forbidden = 0
    private var lastNumber = 0
    private var name = "DSC00001.JPG"
    private var format = PhotoFormat.JPEG
    private var content = Random(1).nextBytes(100_000)
    private var info: FakeUsb.(Command) -> Unit = { answer(it, data = objectInfo()) }
    private var photo: FakeUsb.(Command) -> Unit = { answer(it, data = content) }

    private inner class Store : PhotoStore {
        val whole = ArrayList<ByteArray>()
        val parts = ArrayList<ByteArray>()
        val offered = ArrayList<PhotoInfo>()
        val onCard = ArrayList<Boolean>()
        var stuck = 0
        var stillInCamera = 0
        var failAt = Int.MAX_VALUE

        override fun begin(photo: PhotoInfo, isOnCard: Boolean): PhotoTarget {
            offered += photo
            onCard += isOnCard
            val out = ByteArrayOutputStream()
            return object : PhotoTarget {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    if (out.size() + length > failAt) throw IOException("disk full")
                    out.write(bytes, offset, length)
                }
                override fun complete() { whole += out.toByteArray() }
                override fun incomplete(isStillInCamera: Boolean) { parts += out.toByteArray(); if (isStillInCamera) stillInCamera++ }
            }
        }

        override fun notHandedOver() { stuck++ }
    }

    private fun objectInfo(size: Int = content.size) = ByteArray(56 + 2 * name.length + 2).also { bytes ->
        bytes.put16(4, format)
        bytes.put32(8, size)
        bytes[52] = (name.length + 1).toByte()
        name.forEachIndexed { i, character -> bytes.put16(53 + 2 * i, character.code) }
    }

    /** The saved properties with other values for d215 and d222. */
    private fun properties(number: Int) = saved("props.bin").also { bytes ->
        for ((code, value) in listOf(0xd215 to number, 0xd222 to destination)) {
            val at = (0 until bytes.size - 10).first { bytes.u16(it) == code && bytes.u16(it + 2) == 4 && bytes[it + 5].toInt() == 1 }
            bytes.put16(at + 8, value)
        }
    }

    private val usb = FakeUsb(clock) { command ->
        when {
            command.code == Operation.SONY_ALL_PROPERTIES -> {
                lastNumber = if (numbers.size > 1) numbers.removeFirst() else numbers[0]
                looks++
                answer(command, data = properties(lastNumber))
            }
            command.code == Operation.GET_OBJECT_INFO && command.parameter(0) == PHOTO_HANDLE -> {
                infos++
                if (lastNumber !in 0x8001..0x8100) forbidden++
                info(command)
            }
            command.code == Operation.GET_OBJECT && command.parameter(0) == PHOTO_HANDLE -> {
                fetches++
                if (lastNumber !in 0x8001..0x8100) forbidden++
                photo(command)
            }
            else -> answerLikeA6600(command, livePicture(jpeg(2_000)))
        }
    }
    private val camera = SonyCamera(usb, log) { clock.nanos }.also { it.connect() }
    private fun collector(tries: PhotoTries = PhotoTries()) = PhotoCollector(camera, store, log, tries) { clock.advance(it.toDouble()) }

    private fun PhotoCollector.lookFor(seconds: Int) = repeat(seconds * 100) {
        clock.advance(10.0)
        look(afterPicture = true)
    }

    @Test
    fun `reads what the camera says about photos`() {
        numbers = mutableListOf(0x8002)
        destination = 1
        val state = camera.photoState()
        assertEquals(0x8002, state.waiting)
        assertEquals(2, state.ready)
        assertEquals(1, state.destination)
        assertFalse(state.isComing || state.isOnCard)
    }

    @Test
    fun `only believable numbers mean that a photo is ready`() {
        for ((number, ready) in listOf(0 to 0, 1 to 0, 2 to 0, 0x7fff to 0, 0x8000 to 0, 0x8001 to 1, 0x8003 to 3, 0xffff to 0, 0xfffe to 0)) {
            assertEquals("%04x".format(number), ready, PhotoState(number, 17).ready)
        }
        assertTrue(PhotoState(1, 17).isComing)
        assertFalse(PhotoState(0x8001, 17).isComing || PhotoState(0, 17).isComing || PhotoState(0xffff, 17).isComing)
    }

    @Test
    fun `never asks for a photo unless the camera has one ready`() {
        assertThrows(IllegalStateException::class.java) { camera.photoInfo() }
        assertThrows(IllegalStateException::class.java) { camera.fetchPhoto { _, _, _ -> } }
        for (number in listOf(0, 1, 0x8000, 0xffff)) {
            numbers = mutableListOf(number)
            collector().lookFor(3)
        }
        assertEquals(0, infos + fetches)
        // One "ready" is good for one photo.
        numbers = mutableListOf(0x8001)
        camera.photoState()
        camera.photoInfo()
        camera.fetchPhoto { _, _, _ -> }
        assertThrows(IllegalStateException::class.java) { camera.photoInfo() }
    }

    @Test
    fun `fetches a photo that already waits at the first look`() {
        numbers = mutableListOf(0x8001, 0)
        collector().look(afterPicture = false)
        assertArrayEquals(content, store.whole.single())
        assertEquals("DSC00001.JPG", store.offered[0].name)
        assertEquals(PhotoFormat.JPEG, store.offered[0].format)
        assertEquals(content.size.toLong(), store.offered[0].size)
        assertTrue(store.onCard[0])
        assertEquals(0, forbidden)
        assertFalse("no names in the log", log.toString().contains("DSC"))
    }

    @Test
    fun `waits until the camera is done with the photo`() {
        numbers = (List(20) { 1 } + 0x8001 + 0).toMutableList()
        collector().lookFor(5)
        assertEquals(1, store.whole.size)
        assertEquals(0, forbidden)
    }

    @Test
    fun `photos of every size arrive unchanged however the cable cuts them up`() {
        val sizes = listOf(1, 499, 500, 501, 512, 1012, 16 * 1024 - 12, 16 * 1024, 64 * 1024 - 12, 64 * 1024 + 500, 1_000_000, 25_000_000)
        for (emptyPacket in listOf(false, true)) for (separateHeader in listOf(false, true)) for (size in sizes) {
            content = Random(size).nextBytes(size)
            val cable = FakeUsb(clock, emptyPacketAtEnd = emptyPacket) { command ->
                when {
                    command.code == Operation.GET_OBJECT && command.parameter(0) != PHOTO_HANDLE -> answer(command, Response.ACCESS_DENIED)
                    command.code == Operation.SONY_ALL_PROPERTIES -> answer(command, data = properties(0x8001))
                    command.code == Operation.GET_OBJECT && separateHeader -> {
                        send(container(ContainerType.DATA, command.code, command.transaction, length = 12 + size))
                        send(content)
                        send(container(ContainerType.RESPONSE, Response.OK, command.transaction))
                    }
                    command.code == Operation.GET_OBJECT -> answer(command, data = content)
                    else -> answerLikeA6600(command, null)
                }
            }
            val camera = SonyCamera(cable, log) { clock.nanos }.also { it.connect() }
            camera.photoState()
            val out = ByteArrayOutputStream(size)
            val result = camera.fetchPhoto { bytes, offset, length -> out.write(bytes, offset, length) }
            val case = "$size bytes, empty packet $emptyPacket, separate header $separateHeader"
            assertTrue(case, result.isComplete)
            assertArrayEquals(case, content, out.toByteArray())
            assertEquals(case, LiveResult.TOO_EARLY, camera.nextPicture(JpegFrame()))
            assertTrue(case, cable.timeouts.isEmpty())
        }
    }

    @Test
    fun `takes RAW and JPEG and several photos one after the other`() {
        val names = listOf("DSC1.ARW", "DSC1.JPG", "DSC2.ARW", "DSC2.JPG")
        // Each photo is preceded and followed by a look.
        numbers = mutableListOf(0x8002, 0x8001, 0x8001, 0x8002, 0x8002, 0x8001, 0x8001, 0)
        info = { name = names[infos - 1]; answer(it, data = objectInfo()) }
        collector().lookFor(2)
        assertEquals(names, store.offered.map { it.name })
        assertEquals(4, store.whole.size)
        assertEquals(0, forbidden)
    }

    @Test
    fun `RAW and JPEG that count as one photo are both fetched, but only when the camera says ready twice`() {
        val names = listOf("DSC1.ARW", "DSC1.JPG")
        info = { name = names[infos - 1]; answer(it, data = objectInfo()) }
        numbers = mutableListOf(0x8001, 0x8001, 0x8001, 0)
        collector().lookFor(2)
        assertEquals(names, store.offered.map { it.name })
    }

    @Test
    fun `an old number right after a photo doesn't make it ask again`() {
        numbers = mutableListOf(0x8001, 0x8001, 0)
        collector().lookFor(3)
        assertEquals(1, fetches)
        assertEquals(1, infos)
        assertEquals(0, forbidden)
    }

    @Test
    fun `the same photo again and again is taken once`() {
        numbers = mutableListOf(0x8001)
        collector().lookFor(60)
        assertEquals(1, fetches)
        assertTrue("told ${store.stuck} times", store.stuck in 2..15)
        // The next photo changes the number.
        numbers = mutableListOf(0x8002, 0)
        name = "DSC00002.JPG"
        collector().lookFor(10)
        assertEquals(2, store.whole.size)
    }

    @Test
    fun `gives up on a photo that the camera refuses, and goes on with the next one`() {
        numbers = mutableListOf(0x8001)
        info = { answer(it, 0x2009) }
        val collector = collector()
        collector.lookFor(30)
        assertEquals(4, infos)
        assertEquals(0, fetches)
        assertTrue("told ${store.stuck} times", store.stuck > 1)
        // A few late attempts, and then none.
        collector.lookFor(1200)
        assertEquals(14, infos)
        info = { answer(it, data = objectInfo()) }
        numbers = mutableListOf(0x8002, 0x8001, 0x8001, 0)
        info = { name = "DSC$infos.JPG"; answer(it, data = objectInfo()) }
        collector.lookFor(10)
        assertEquals(2, fetches)
        assertEquals(0, forbidden)
    }

    @Test
    fun `a photo without size or with a refused transfer isn't tried without end`() {
        numbers = mutableListOf(0x8001)
        info = { answer(it, data = objectInfo(size = 0)) }
        collector().lookFor(30)
        assertEquals(4 to 0, infos to fetches)
        infos = 0
        info = { answer(it, data = objectInfo()) }
        photo = { answer(it, 0x2002) }
        collector().lookFor(30)
        assertEquals(4 to 4, infos to fetches)
        assertTrue(store.whole.isEmpty() && store.parts.all { it.isEmpty() })
        assertEquals("the owner isn't told that they are lost", 4, store.stillInCamera)
    }

    @Test
    fun `a busy camera gets another chance, and a freed camera a fresh start`() {
        numbers = mutableListOf(0x8001)
        info = { answer(it, 0x2019) }
        val collector = collector()
        collector.lookFor(20)
        assertEquals(4, infos)
        info = { answer(it, data = objectInfo()) }
        collector.lookFor(30)
        assertEquals("a late attempt", 1, store.whole.size)

        numbers = mutableListOf(0x8001)
        name = "DSC2.JPG"
        info = { answer(it, 0x2019) }
        collector.lookFor(20)
        // The camera got free by itself; the next photo has the same number.
        numbers = mutableListOf(0)
        collector.lookFor(1)
        numbers = mutableListOf(0x8001, 0)
        info = { answer(it, data = objectInfo()) }
        collector.lookFor(2)
        assertEquals(2, store.whole.size)
    }

    @Test
    fun `photos with equal names and sizes are different photos when the camera was free in between`() {
        val collector = collector()
        name = ""
        repeat(5) {
            numbers = mutableListOf(0x8001, 0)
            collector.lookFor(2)
        }
        assertEquals(5, store.whole.size)
        assertEquals(0, store.stuck)
    }

    @Test
    fun `before the session ends it tries again with pauses, and stops when told to`() {
        numbers = mutableListOf(0x8001)
        val from = clock.millis
        info = { if (clock.millis - from < 2_500) answer(it, 0x2019) else { numbers = mutableListOf(0); answer(it, data = objectInfo()) } }
        collector().finish(20_000)
        assertEquals(1, store.whole.size)
        assertEquals(3, infos)

        numbers = mutableListOf(1)
        looks = 0
        lateinit var hurried: PhotoCollector
        hurried = PhotoCollector(camera, store, log) { clock.advance(it.toDouble()); if (looks == 5) hurried.stopSoon() }
        hurried.finish(20_000)
        assertEquals(5, looks)
    }

    @Test
    fun `a live picture gets through between two photos`() {
        numbers = mutableListOf(0x8003, 0x8002, 0x8002, 0x8001, 0x8001, 0)
        info = { name = "DSC$infos.JPG"; answer(it, data = objectInfo()) }
        val order = StringBuilder()
        val mailbox = FrameMailbox()
        val end = clock.nanos + 1_000_000_000
        var seen = 0
        LivePictureLoop(camera, mailbox, log, collector()) { clock.advance(maxOf(1, it).toDouble()) }.run {
            while (seen < store.whole.size) { order.append('F'); seen++ }
            order.append('.')
            clock.nanos < end
        }
        assertEquals(3, store.whole.size)
        assertTrue(order.toString(), Regex("F\\.+F\\.+F").containsMatchIn(order))
    }

    @Test
    fun `silence in the middle of a photo is told, and counts over several connections`() {
        numbers = mutableListOf(0x8001)
        photo = { send(container(ContainerType.DATA, it.code, it.transaction, content.copyOf(50_100), 12 + content.size)) }
        val tries = PhotoTries()
        repeat(4) {
            assertThrows(CameraException.NoAnswer::class.java) { collector(tries).look(afterPicture = false) }
        }
        assertEquals(4, store.parts.size)
        assertArrayEquals(content.copyOf(50_100), store.parts[0])
        collector(tries).lookFor(30)
        assertEquals("given up", 4, fetches)
        assertTrue(store.stuck > 1)
    }

    @Test
    fun `cable out in the middle keeps the part and ends the connection`() {
        numbers = mutableListOf(0x8001)
        photo = {
            send(container(ContainerType.DATA, it.code, it.transaction, content.copyOf(50_000), 12 + content.size))
        }
        var pieces = 0
        val store = object : PhotoStore by store {
            override fun begin(photo: PhotoInfo, isOnCard: Boolean): PhotoTarget {
                val inner = this@PhotoTest.store.begin(photo, isOnCard)
                return object : PhotoTarget by inner {
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        inner.write(bytes, offset, length)
                        if (++pieces == 2) usb.isUnplugged = true
                    }
                }
            }
        }
        assertThrows(CameraException.Gone::class.java) { PhotoCollector(camera, store, log).look(afterPicture = false) }
        assertTrue(this.store.parts.single().isNotEmpty())
        assertTrue(this.store.whole.isEmpty())
    }

    @Test
    fun `a photo that ends early is incomplete, and the connection goes on`() {
        numbers = mutableListOf(0x8001, 0)
        photo = {
            send(container(ContainerType.DATA, it.code, it.transaction, content.copyOf(50_000), 12 + content.size))
            send(container(ContainerType.RESPONSE, Response.OK, it.transaction))
        }
        collector().look(afterPicture = false)
        assertArrayEquals(content.copyOf(50_000), store.parts.single())
        assertEquals(LiveResult.NEW, camera.nextPicture(JpegFrame()))
    }

    @Test
    fun `reads the photo to the end when the phone can't write it, so that the camera gets free`() {
        numbers = mutableListOf(0x8001, 0)
        store.failAt = 40_000
        collector().lookFor(2)
        assertEquals(1, fetches)
        assertTrue(store.whole.isEmpty())
        assertEquals(1, store.parts.size)
        assertEquals(LiveResult.NEW, camera.nextPicture(JpegFrame()))
        assertTrue(log.toString().contains("not written: disk full"))
    }

    @Test
    fun `before the session ends it waits for a photo that is coming, but not for long`() {
        numbers = (List(10) { 1 } + 0x8001 + 0).toMutableList()
        collector().finish(5_000)
        assertEquals(1, store.whole.size)
        numbers = mutableListOf(1)
        val before = clock.millis
        collector().finish(5_000)
        assertTrue("${clock.millis - before} ms", clock.millis - before in 4_900.0..5_500.0)
        numbers = mutableListOf(0)
        looks = 0
        collector().finish(5_000)
        assertEquals(1, looks)
        assertEquals(0, forbidden)
    }

    @Test
    fun `looks about three times a second, and less often when the camera is slow to answer`() {
        collector().lookFor(30)
        assertTrue("$looks looks", looks in 80..100)
        looks = 0
        // 20 ms for each answer.
        val slow = FakeUsb(clock) { command ->
            if (command.code == Operation.SONY_ALL_PROPERTIES) { looks++; clock.advance(100.0); answer(command, data = properties(0)) }
            else answerLikeA6600(command, null)
        }
        val camera = SonyCamera(slow, log) { clock.nanos }.also { it.connect() }
        val from = clock.millis
        val collector = PhotoCollector(camera, store, log) { clock.advance(it.toDouble()) }
        while (clock.millis - from < 30_000) { clock.advance(10.0); collector.look(afterPicture = true) }
        assertTrue("$looks looks", looks in 25..30)
    }

    @Test
    fun `works between live pictures, and without any`() {
        numbers = mutableListOf(0, 0, 0x8001, 0)
        var pictures = 0
        val mailbox = FrameMailbox()
        val end = clock.nanos + 3_000_000_000
        LivePictureLoop(camera, mailbox, log, collector()) { clock.advance(maxOf(1, it).toDouble()) }.run { pictures++; clock.nanos < end }
        assertEquals(1, store.whole.size)
        assertTrue(mailbox.published > 0)
    }
}
