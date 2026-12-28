package dev.mtwabpin.cameramonitor.ptp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class FrameMailboxTest {
    private val mailbox = FrameMailbox()

    private fun publish(number: Long) = mailbox.frameToFill().also { it.number = number; mailbox.publish(it) }

    @Test
    fun `the newest picture wins`() {
        for (i in 1L..5) publish(i)
        assertEquals(5L, mailbox.take(0)?.number)
        assertNull(mailbox.take(0))
        assertEquals(5, mailbox.published)
        assertEquals(4, mailbox.skipped)
    }

    @Test
    fun `three buffers go around while one is being drawn`() {
        val seen = Collections.newSetFromMap(IdentityHashMap<JpegFrame, Boolean>())
        publish(1)
        var drawn = mailbox.take(0)!!
        for (i in 2L..100) {
            seen += publish(i).also { assertNotSame(drawn, it) }
            if (i % 3 == 0L) {
                mailbox.release(drawn)
                drawn = mailbox.take(0)!!
                assertEquals(i, drawn.number)
            }
        }
        assertEquals(3, seen.size)
    }

    @Test
    fun `clear forgets the waiting picture and keeps its buffer`() {
        val frame = publish(1)
        mailbox.clear()
        assertNull(mailbox.take(0))
        assertTrue(List(3) { mailbox.frameToFill() }.any { it === frame })
    }

    @Test
    fun `a waiting reader gets the picture`() {
        val got = AtomicReference<JpegFrame>()
        val reader = thread { got.set(mailbox.take(10_000)) }
        val frame = publish(7)
        reader.join(10_000)
        assertSame(frame, got.get())
    }

    @Test
    fun `no picture is changed while it is being read`() {
        val count = 50_000L
        val writer = thread {
            for (i in 1..count) {
                val frame = mailbox.frameToFill()
                frame.number = i
                frame.bytes.fill(i.toByte(), 0, 64)
                mailbox.publish(frame)
            }
        }
        var last = 0L
        var taken = 0L
        while (last < count) {
            val frame = mailbox.take(10_000)
            assertNotNull("nothing after picture $last", frame)
            val number = frame!!.number
            assertTrue("$number after $last", number > last)
            for (i in 0 until 64) assertEquals("picture $number", number.toByte(), frame.bytes[i])
            last = number
            taken++
            mailbox.release(frame)
        }
        writer.join()
        assertEquals(count, mailbox.published)
        assertEquals(count, mailbox.skipped + taken)
    }

    @Test
    fun `more room keeps the beginning`() {
        val frame = JpegFrame()
        val before = frame.bytes
        before[0] = 1
        before[99] = 2
        before[100] = 3
        frame.ensureCapacity(before.size, keep = 100)
        assertSame(before, frame.bytes)
        frame.ensureCapacity(before.size + 1, keep = 100)
        assertEquals(2 * before.size, frame.bytes.size)
        assertEquals(listOf<Byte>(1, 2, 0), listOf(frame.bytes[0], frame.bytes[99], frame.bytes[100]))
    }
}
