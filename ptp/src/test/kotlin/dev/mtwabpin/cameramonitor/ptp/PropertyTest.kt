package dev.mtwabpin.cameramonitor.ptp

import dev.mtwabpin.cameramonitor.ptp.SonyProperty.Allowed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PropertyTest {
    private val log = Lines()

    private fun parse(bytes: ByteArray) = PropertyParser(bytes, 0, bytes.size, log).parse()

    private val saved by lazy { parse(saved("props.bin")).associateBy { it.code } }

    /** One line of what gphoto2 printed in movie mode. */
    private class Line(val writable: Boolean, val type: Int, val allowed: Allowed)

    private val movieMode: Map<Int, Line> by lazy {
        val types = mapOf("i8" to 1, "u8" to 2, "i16" to 3, "u16" to 4, "i32" to 5, "u32" to 6)
        val pattern = Regex("""\((\w{4}) (r[ow]) ([iu]\d+) *\): (?:Enumeration \[(.*?)]|Range \[(-?\d+) - (-?\d+), step (\d+)]) value: """)
        File(System.getProperty("a6600"), "properties-movie-mode.txt").readLines().mapNotNull { pattern.find(it) }.associate { match ->
            val (code, access, type, choices, min, max, step) = match.destructured
            val allowed = if (min.isEmpty()) {
                Allowed.Choices(choices.split(",").filter { it.isNotEmpty() }.map { it.toLong() })
            } else {
                Allowed.Range(min.toLong(), max.toLong(), step.toLong())
            }
            code.toInt(16) to Line(access == "rw", types.getValue(type), allowed)
        }
    }

    @Test
    fun `finds all 62 properties and nothing is left over`() {
        assertEquals(62, saved.size)
        assertEquals("", log.toString())
    }

    private fun differing(isSame: (SonyProperty, Line) -> Boolean) =
        movieMode.filter { (code, line) -> !isSame(saved.getValue(code), line) }.keys.joinToString(" ") { "%04x".format(it) }

    @Test
    fun `codes and types are those that gphoto2 found`() {
        assertEquals(movieMode.keys, saved.keys)
        assertEquals("", differing { ours, line -> ours.dataType == line.type })
    }

    @Test
    fun `allowed values are those that gphoto2 found, except where the mode decides`() {
        // File formats, focus modes, drive modes, picture effects and focus areas that the Auto mode doesn't offer, or only it.
        assertEquals("5004 500a 5013 d21b d22c", differing { ours, line -> ours.allowed == line.allowed })
    }

    @Test
    fun `writable means what gphoto2 says, except where the mode decides`() {
        // The saved answer is from the Auto mode, where the camera chooses these itself: white balance, focus, metering, flash, exposure
        // compensation twice, DRO, ISO and picture effect.
        assertEquals("5005 500a 500b 500c 5010 d200 d201 d21e d21b", differing { ours, line -> ours.writable == line.writable })
    }

    @Test
    fun `single properties`() {
        assertEquals("f/2.8", SonyProperty(0x5007, 4, false, false, 280, Allowed.Range(0, 65535, 1)), saved.getValue(0x5007))
        assertEquals("shutter 1/60", (1L shl 16) or 60, saved.getValue(0xd20d).current)
        assertEquals("battery, with a sign", SonyProperty(0xd218, 1, false, false, 82, Allowed.Range(-1, 100, 1)), saved.getValue(0xd218))
        assertEquals("a button", SonyProperty(0xd2c1, 4, true, true, 1, Allowed.Choices(listOf(1, 2))), saved.getValue(0xd2c1))
        assertEquals("the last one", SonyProperty(0xd2d1, 3, true, true, 0, Allowed.Range(-7, 7, 1)), saved.getValue(0xd2d1))
        assertEquals("the biggest number stays positive", Allowed.Range(0, 0xffffffffL, 1), saved.getValue(0xd20d).allowed)
    }

    private val first = bytesOf("0450 0200 01 01 02 03 02 0200 02 03")
    private val middle = bytesOf("1050 0300 00 01 0000 d4fe 00")
    private val last = bytesOf("18d2 0100 00 02 ff 52 01 ff 64 01")

    private fun properties(count: Int, vararg parts: ByteArray) = parts.fold(ByteArray(8).also { it.put32(0, count) }) { all, part -> all + part }

    @Test
    fun `an unknown type doesn't hide the others`() {
        val unknown = bytesOf("99d2 3412 00 01 01020304 0506 00")
        assertEquals(listOf(0x5004, 0xd218), parse(properties(3, first, unknown, last)).map { it.code })
        assertEquals(listOf("properties: can't read d299 of type 1234, skipped 13 bytes"), log.all)
        assertEquals(listOf(0x5004, 0x5010, 0xd218), parse(properties(5, unknown, first, middle, unknown, last)).map { it.code })
        assertEquals(listOf(0x5004), parse(properties(2, first, unknown)).map { it.code })
    }

    @Test
    fun `texts, lists and very long numbers are passed over`() {
        val text = bytesOf("01d3 ffff 00 01 00 03 4100 4200 0000 00")
        val list = bytesOf("02d3 0440 00 01 00000000 02000000 0100 0200 00")
        val long = bytesOf("03d3 0a00 00 01") + ByteArray(33)
        assertEquals(listOf(0x5004, 0x5010, 0xd218), parse(properties(6, first, text, list, middle, long, last)).map { it.code })
        assertEquals("", log.toString())
    }

    @Test
    fun `numbers of all sizes keep their sign`() {
        fun one(type: Int, value: String) = parse(properties(1, bytesOf("00d2 0${type}00 00 01 $value $value 00"))).single().current
        assertEquals(listOf(-2L, 254L), listOf(one(1, "fe"), one(2, "fe")))
        assertEquals(listOf(-2L, 65534L), listOf(one(3, "feff"), one(4, "feff")))
        assertEquals(listOf(-2L, 4294967294L), listOf(one(5, "feffffff"), one(6, "feffffff")))
        assertEquals(listOf(-2L, 0x0102030405060708L), listOf(one(7, "feffffffffffffff"), one(8, "0807060504030201")))
    }

    @Test
    fun `cut off or damaged data never crashes`() {
        val whole = saved("props.bin")
        for (length in 8..whole.size) parse(whole.copyOf(length))
        for (at in whole.indices) parse(whole.copyOf().also { it[at] = 0xff.toByte() })
        assertEquals(emptyList<SonyProperty>(), parse(ByteArray(8)))
        assertThrows(CameraException.BadAnswer::class.java) { parse(ByteArray(7)) }
    }

    @Test
    fun `reads them from the camera`() {
        val usb = FakeUsb(camera = a6600 { null })
        val camera = SonyCamera(usb, log) { usb.clock.nanos }
        camera.connect()
        assertEquals(62, camera.properties().size)
        usb.camera = { answer(it, Response.OPERATION_NOT_SUPPORTED) }
        assertThrows(CameraException.Refused::class.java) { camera.properties() }
        usb.camera = { answer(it) }
        assertThrows(CameraException.BadAnswer::class.java) { camera.properties() }
    }
}
