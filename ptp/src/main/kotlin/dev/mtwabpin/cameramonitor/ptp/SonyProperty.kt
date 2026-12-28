package dev.mtwabpin.cameramonitor.ptp

/** One property as the camera reports it. [current] and the values in [allowed] are the raw numbers, with their sign if the type has one. */
data class SonyProperty(
    val code: Int,
    val dataType: Int,
    /**
     * Can be changed now. The camera's own get/set byte says "read only" even for settings that can be set, so this follows [enabled], and is
     * always true for the buttons (d2c1 and others).
     */
    val writable: Boolean,
    /** False when the camera greys the setting out or only displays it. */
    val enabled: Boolean,
    val current: Long,
    val allowed: Allowed,
) {
    sealed interface Allowed {
        data object Anything : Allowed
        data class Range(val min: Long, val max: Long, val step: Long) : Allowed
        data class Choices(val values: List<Long>) : Allowed
    }
}

/**
 * Reads the answer to 0x9209: the number of properties (4 bytes), 4 bytes of zeros, then the properties one after the other. Each has code (2),
 * type (2), get/set (1), enabled (1), factory value, current value, form (1), and then for form 1 minimum, maximum and step, for form 2 a count
 * (2) and the values. Only the types say how long a value is.
 */
internal class PropertyParser(private val bytes: ByteArray, private val from: Int, private val until: Int, private val log: EventLog) {
    private var at = 0

    /** Everything that can be read. Properties that aren't a number, such as texts, are left out. */
    fun parse(): List<SonyProperty> {
        if (until - from < 8) throw CameraException.BadAnswer("${until - from} bytes of properties")
        val announced = bytes.u32(from)
        val found = ArrayList<SonyProperty>()
        var passed = 0
        var next = from + 8
        while (next < until) {
            when (val one = one(next)) {
                Unreadable -> {
                    // A type of unknown length, so nobody knows where the next property starts: look for a place
                    // from which two properties in a row, or all the rest, can be read.
                    val resume = (next + 6 until until).firstOrNull { looksRight(it) } ?: until
                    val code = if (until - next >= 4) "%04x of type %04x".format(bytes.u16(next), bytes.u16(next + 2)) else "the end"
                    log.line("properties: can't read $code, skipped ${resume - next} bytes")
                    at = resume
                }
                NotANumber -> {}
                is SonyProperty -> found += one
            }
            passed++
            next = at
        }
        if (passed.toLong() != announced) log.line("properties: $announced announced, $passed found")
        return found
    }

    private fun looksRight(position: Int): Boolean {
        var next = position
        repeat(2) {
            if (next == until) return true
            if (one(next) == Unreadable) return false
            next = at
        }
        return true
    }

    /** The property at [position]: a [SonyProperty], [NotANumber] or [Unreadable]. Afterwards [at] is behind it. */
    private fun one(position: Int): Any {
        if (until - position < 6) return Unreadable
        val code = bytes.u16(position)
        val type = bytes.u16(position + 2)
        val getSet = bytes[position + 4].toInt() and 0xff
        val enabled = bytes[position + 5].toInt() and 0xff
        if (code shr 12 != 0x5 && code shr 12 != 0xd || enabled > 2) return Unreadable
        at = position + 6
        if (!skip(type)) return Unreadable
        val currentAt = at
        if (!skip(type) || at >= until) return Unreadable
        val isNumber = type in INT8..UINT64
        val allowed = when (bytes[at++].toInt()) {
            0 -> SonyProperty.Allowed.Anything
            1 -> {
                val first = at
                if (!skip(type) || !skip(type) || !skip(type)) return Unreadable
                if (!isNumber) return NotANumber
                val size = sizeOf(type)
                SonyProperty.Allowed.Range(number(first, type), number(first + size, type), number(first + 2 * size, type))
            }
            2 -> {
                if (until - at < 2) return Unreadable
                val count = bytes.u16(at)
                at += 2
                val first = at
                repeat(count) { if (!skip(type)) return Unreadable }
                if (!isNumber) return NotANumber
                SonyProperty.Allowed.Choices(List(count) { number(first + it * sizeOf(type), type) })
            }
            else -> return Unreadable
        }
        if (!isNumber) return NotANumber
        return SonyProperty(code, type, enabled == 1 || getSet and 0x80 != 0, enabled == 1, number(currentAt, type), allowed)
    }

    /** Moves [at] behind a value of [type]. False when the type is unknown or the data ends before. */
    private fun skip(type: Int): Boolean {
        val length: Long = when {
            type in INT8..UINT128 -> sizeOf(type).toLong()
            type in ARRAY + INT8..ARRAY + UINT128 -> if (until - at < 4) return false else 4 + bytes.u32(at) * sizeOf(type - ARRAY)
            type == TEXT -> if (until - at < 1) return false else 1L + 2 * (bytes[at].toInt() and 0xff)
            else -> return false
        }
        if (length > until - at) return false
        at += length.toInt()
        return true
    }

    /** 1 and 2 are one byte, 3 and 4 two, and so on until 16. The odd types have a sign. */
    private fun sizeOf(type: Int) = 1 shl (type - 1) / 2

    private fun number(position: Int, type: Int): Long {
        val size = sizeOf(type)
        var value = 0L
        for (i in size - 1 downTo 0) value = (value shl 8) or (bytes[position + i].toLong() and 0xff)
        val unused = 64 - 8 * size
        return if (type % 2 == 1) value shl unused shr unused else value
    }

    private data object Unreadable
    private data object NotANumber

    private companion object {
        const val INT8 = 1
        const val UINT64 = 8
        const val UINT128 = 10
        const val ARRAY = 0x4000
        const val TEXT = 0xffff
    }
}
