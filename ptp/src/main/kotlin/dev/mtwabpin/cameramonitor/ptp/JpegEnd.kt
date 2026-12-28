package dev.mtwabpin.cameramonitor.ptp

/**
 * Where the JPEG that begins at [from] ends: the position behind its FFD9, or -1 when there is no proper end before [limit].
 *
 * It walks from marker to marker, because the camera sends blocks of a fixed size and nobody knows what is behind the JPEG in them: it could be
 * the rest of an older, longer picture with its own FFD9. A thumbnail inside a segment is jumped over with the segment.
 */
internal fun endOfJpeg(bytes: ByteArray, from: Int, limit: Int): Int {
    var at = from + 2
    var hasScan = false
    while (at + 1 < limit) {
        if (bytes[at] != FF) return -1
        when (val marker = bytes[at + 1].toInt() and 0xff) {
            // Any number of FF may stand before a marker.
            0xff -> at++
            END_OF_IMAGE -> return if (hasScan) at + 2 else -1
            // These have no place between segments.
            0x00, START_OF_IMAGE, in RESTART_0..RESTART_7 -> return -1
            else -> {
                if (at + 4 > limit) return -1
                // Big-endian, and it counts itself.
                val length = ((bytes[at + 2].toInt() and 0xff) shl 8) or (bytes[at + 3].toInt() and 0xff)
                if (length < 2) return -1
                at += 2 + length
                if (marker == START_OF_SCAN) {
                    hasScan = true
                    at = endOfScan(bytes, at, limit)
                }
            }
        }
    }
    return -1
}

/** The first marker behind the compressed data at [from]. An FF in the data itself is followed by 00, and restart marks belong to the data. */
private fun endOfScan(bytes: ByteArray, from: Int, limit: Int): Int {
    var at = from
    while (at + 1 < limit) {
        if (bytes[at] == FF) {
            val next = bytes[at + 1].toInt() and 0xff
            if (next != 0x00 && next != 0xff && next !in RESTART_0..RESTART_7) return at
        }
        at++
    }
    return limit
}

private const val FF = 0xff.toByte()
private const val RESTART_0 = 0xd0
private const val RESTART_7 = 0xd7
private const val START_OF_IMAGE = 0xd8
private const val END_OF_IMAGE = 0xd9
private const val START_OF_SCAN = 0xda
