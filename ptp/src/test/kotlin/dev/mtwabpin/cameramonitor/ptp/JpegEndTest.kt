package dev.mtwabpin.cameramonitor.ptp

import org.junit.Assert.assertEquals
import org.junit.Test

class JpegEndTest {
    private val start = "ffd8"
    private val table = "ffdb 0005 001122"
    private val scan = "ffda 0008 0101 0000 3f00"
    private val data = "123456 ff00 789a"
    private val end = "ffd9"
    private val simple = bytesOf("$start $table $scan $data $end")

    private fun end(bytes: ByteArray) = endOfJpeg(bytes, 0, bytes.size)

    /** The end is found exactly there, whatever comes behind it. */
    private fun assertWhole(picture: ByteArray) {
        val fillings = listOf("", "00", "ff", "d9", "ffd9", "0000000000", "5566 ffd9 0000", "$start $table $scan $data $end")
        for (filling in fillings) assertEquals("filled with '$filling'", picture.size, end(picture + bytesOf(filling)))
        for (size in 2 until picture.size) assertEquals("cut off after $size bytes", -1, endOfJpeg(picture, 0, size))
    }

    @Test
    fun `finds the first proper end`() = assertWhole(simple)

    @Test
    fun `restart markers belong to the data`() =
        assertWhole(bytesOf("$start $table ffdd 0004 0010 $scan 1234 ffd0 5678 ffd1 9abc ffd7 def0 ffd0 12 $end"))

    @Test
    fun `a thumbnail in APP1 is jumped over`() {
        val thumbnail = "4578 6966 0000 $start $table $scan $data $end 0000"
        val length = "%04x".format(2 + bytesOf(thumbnail).size)
        assertWhole(bytesOf("$start ffe1 $length $thumbnail $table $scan $data $end"))
    }

    @Test
    fun `several scans with tables in between`() = assertWhole(bytesOf("$start $table $scan $data ffc4 0003 01 $scan $data $scan $data $end"))

    @Test
    fun `extra FF before a marker`() = assertWhole(bytesOf("$start ffff ffdb 0005 001122 $scan $data ffff ffd9"))

    @Test
    fun `nonsense has no end`() {
        val nonsense = mapOf(
            "no scan" to "$start $table $end",
            "no marker behind the table" to "$start $table 1234 $scan $data $end",
            "a length of 1" to "$start ffdb 0001 $scan $data $end",
            "a length far behind the end" to "$start ffdb ffff $scan $data $end",
            "a second beginning" to "$start $table $start $scan $data $end",
            "a zero for a marker" to "$start ff00 $scan $data $end",
            "a restart marker between the tables" to "$start $table ffd3 $scan $data $end",
            "only the beginning" to start,
        )
        for ((name, hex) in nonsense) assertEquals(name, -1, end(bytesOf(hex)))
    }

    @Test
    fun `begins where it is told to`() {
        val bytes = bytesOf("ffd9 00") + simple + bytesOf("00 ffd9")
        assertEquals(3 + simple.size, endOfJpeg(bytes, 3, bytes.size))
    }
}
