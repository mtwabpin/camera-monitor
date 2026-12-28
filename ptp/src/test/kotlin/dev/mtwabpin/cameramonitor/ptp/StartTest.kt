package dev.mtwabpin.cameramonitor.ptp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StartTest {
    private val log = Lines()
    private val start = listOf(0x1002, 0x9201, 0x9201, 0x9202, 0x9201)
    private val picture = livePicture(jpeg(5000))

    private fun FakeUsb.connected() = SonyCamera(this, log) { clock.nanos }.also { it.connect() }
    private fun FakeUsb.codes() = commands.map { it.code }

    @Test
    fun `sends the start of lv_c byte for byte`() {
        val usb = FakeUsb(camera = a6600 { null })
        usb.connected()
        val expected = listOf(
            "10000000 0100 0210 00000000 01000000",
            "18000000 0100 0192 01000000 01000000 00000000 00000000",
            "18000000 0100 0192 02000000 02000000 00000000 00000000",
            "10000000 0100 0292 03000000 c8000000",
            "18000000 0100 0192 04000000 03000000 00000000 00000000",
        ).map { bytesOf(it).hex() }
        assertEquals(expected, usb.commands.map { it.bytes.hex() })
        assertEquals(0, usb.timeouts.size)
        assertEquals(0, usb.haltsCleared)
    }

    @Test
    fun `asks for the picture byte for byte`() {
        val usb = FakeUsb(camera = a6600 { null })
        usb.connected().nextPicture(JpegFrame())
        assertEquals(bytesOf("10000000 0100 0910 05000000 02c0ffff").hex(), usb.commands.last().bytes.hex())
    }

    @Test
    fun `logs each step with its response`() {
        FakeUsb(camera = a6600 { null }).connected()
        val expected = listOf(
            "open session: 2001, 0 bytes", "connect 1: 2001, 8 bytes", "connect 2: 2001, 8 bytes", "extension info: 2001, 136 bytes",
            "connect 3: 2001, 8 bytes",
        )
        assertEquals(expected, log.all)
    }

    @Test
    fun `closes an old session and opens a new one`() {
        var isOpen = true
        val usb = FakeUsb(camera = { command ->
            when (command.code) {
                Operation.OPEN_SESSION -> answer(command, if (isOpen) Response.SESSION_ALREADY_OPEN else Response.OK)
                Operation.CLOSE_SESSION -> answer(command).also { isOpen = false }
                else -> answerLikeA6600(command, picture)
            }
        })
        assertEquals(LiveResult.NEW, usb.connected().nextPicture(JpegFrame()))
        assertEquals(listOf(0x1002, 0x1003) + start + 0x1009, usb.codes())
    }

    @Test
    fun `works on in an old session that can't be closed`() {
        val usb = FakeUsb(camera = { command ->
            when (command.code) {
                Operation.OPEN_SESSION -> answer(command, Response.SESSION_ALREADY_OPEN)
                Operation.CLOSE_SESSION -> answer(command, Response.SESSION_NOT_OPEN)
                else -> answerLikeA6600(command, picture)
            }
        })
        assertEquals(LiveResult.NEW, usb.connected().nextPicture(JpegFrame()))
    }

    @Test
    fun `works on in an old session when closing it isn't answered`() {
        val usb = FakeUsb(camera = { command ->
            when (command.code) {
                Operation.OPEN_SESSION -> answer(command, Response.SESSION_ALREADY_OPEN)
                Operation.CLOSE_SESSION -> {}
                else -> answerLikeA6600(command, picture)
            }
        })
        assertEquals(LiveResult.NEW, usb.connected().nextPicture(JpegFrame()))
    }

    @Test
    fun `reads away the rest of a picture that nobody finished`() {
        val usb = FakeUsb(camera = a6600 { picture })
        usb.send(jpeg(70_000).copyOfRange(20_000, 70_000))
        usb.send(container(ContainerType.RESPONSE, Response.OK, 812))
        assertEquals(LiveResult.NEW, usb.connected().nextPicture(JpegFrame()))
        assertEquals(1, usb.haltsCleared)
        assertTrue("$log", log.all.any { it.startsWith("threw away") })
    }

    @Test
    fun `skips whole answers to an app that was stopped`() {
        val usb = FakeUsb(camera = a6600 { null })
        usb.send(container(ContainerType.DATA, Operation.GET_OBJECT, 812, livePicture(jpeg(40_000))))
        usb.send(container(ContainerType.RESPONSE, Response.OK, 812))
        usb.connected()
        assertEquals(start, usb.codes())
        assertEquals("no time lost", 0, usb.timeouts.size)
    }

    @Test
    fun `tries the start once more after a silence`() {
        var isSilent = true
        val usb = FakeUsb(camera = { command ->
            if (command.code == 0x9202 && isSilent) isSilent = false else answerLikeA6600(command, null)
        })
        usb.connected()
        assertEquals(start.take(4) + start, usb.codes())
        assertEquals(1, usb.haltsCleared)
        assertEquals("transaction ids begin again", listOf(0, 1, 2, 3, 0, 1, 2, 3, 4), usb.commands.map { it.transaction })
    }

    @Test
    fun `a silent camera is reported after two tries`() {
        val usb = FakeUsb(camera = {})
        val e = assertThrows(CameraException.NoAnswer::class.java) { usb.connected() }
        assertEquals(Operation.OPEN_SESSION, e.operation)
        assertEquals(listOf(0x1002, 0x1002), usb.codes())
    }

    @Test
    fun `a camera that talks nonsense is reported after two tries`() {
        val usb = FakeUsb(camera = { send(ByteArray(300) { 0x55 }) })
        assertThrows(CameraException.BadAnswer::class.java) { usb.connected() }
        assertEquals(2, usb.commands.size)
    }

    @Test
    fun `a camera that sends only empty packets is reported`() {
        val usb = FakeUsb(camera = { repeat(200) { send(ByteArray(0)) } })
        assertThrows(CameraException.BadAnswer::class.java) { usb.connected() }
    }

    @Test
    fun `a refusal is reported at once with both codes`() {
        val usb = FakeUsb(camera = { answer(it, if (it.code == 0x9201) Response.OPERATION_NOT_SUPPORTED else Response.OK) })
        val e = assertThrows(CameraException.Refused::class.java) { usb.connected() }
        assertEquals(0x9201, e.operation)
        assertEquals(0x2005, e.response)
        assertEquals(2, usb.commands.size)
    }

    @Test
    fun `an unplugged camera is gone at once`() {
        val before = FakeUsb(camera = {}).apply { isUnplugged = true }
        assertThrows(CameraException.Gone::class.java) { before.connected() }
        val during = FakeUsb(camera = { command -> if (command.code == 0x9202) isUnplugged = true else answerLikeA6600(command, null) })
        assertThrows(CameraException.Gone::class.java) { during.connected() }
        assertEquals(0, during.haltsCleared)
    }

    @Test
    fun `closing ends the session and the transport`() {
        val usb = FakeUsb(camera = a6600 { null })
        val camera = usb.connected()
        camera.close()
        camera.close()
        assertEquals(start + 0x1003, usb.codes())
        assertTrue(usb.isClosed)
    }

    @Test
    fun `closing never throws and doesn't wait for a camera that is silent`() {
        val gone = FakeUsb(camera = a6600 { null })
        gone.connected().also { gone.isUnplugged = true }.close()
        assertTrue(gone.isClosed)

        val silent = FakeUsb(camera = a6600 { null })
        val camera = silent.connected()
        silent.camera = {}
        assertThrows(CameraException.NoAnswer::class.java) { camera.nextPicture(JpegFrame()) }
        val asked = silent.commands.size
        camera.close()
        assertEquals(asked, silent.commands.size)
        assertTrue(silent.isClosed)
    }
}
