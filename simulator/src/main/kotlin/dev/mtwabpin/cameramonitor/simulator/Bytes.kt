package dev.mtwabpin.cameramonitor.simulator

import dev.mtwabpin.cameramonitor.ptp.Operation
import java.io.ByteArrayOutputStream

internal fun ByteArray.u16(at: Int): Int = (this[at].toInt() and 0xff) or ((this[at + 1].toInt() and 0xff) shl 8)

internal fun ByteArray.u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)

internal fun ByteArray.putU16(at: Int, value: Int) {
    this[at] = value.toByte()
    this[at + 1] = (value shr 8).toByte()
}

internal fun ByteArray.putU32(at: Int, value: Long) {
    putU16(at, value.toInt())
    putU16(at + 2, (value shr 16).toInt())
}

/** The 12 bytes in front of every container; [length] includes them. */
internal fun ByteArray.putHeader(length: Int, type: Int, code: Int, transaction: Long) {
    putU32(0, length.toLong())
    putU16(4, type)
    putU16(6, code)
    putU32(8, transaction)
}

/** The ObjectInfo dataset of the PTP standard with name, format and size; everything else is empty. */
internal fun objectInfo(name: String, format: Int, size: Long): ByteArray {
    val text = if (name.isEmpty()) 1 else 1 + 2 * (name.length + 1)
    // Behind the name: date of capture, date of change and keywords, all empty.
    val bytes = ByteArray(52 + text + 3)
    bytes.putU16(4, format)
    bytes.putU32(8, size)
    if (name.isNotEmpty()) {
        bytes[52] = (name.length + 1).toByte()
        name.forEachIndexed { i, character -> bytes.putU16(53 + 2 * i, character.code) }
    }
    return bytes
}

/** The DeviceInfo dataset of the PTP standard, made up for the simulator: only names, vendor and operations are like the a6600's. */
internal fun deviceInfo(): ByteArray {
    val out = ByteArrayOutputStream()
    fun u8(value: Int) = out.write(value)
    fun u16(value: Int) {
        u8(value)
        u8(value shr 8)
    }
    fun u32(value: Int) {
        u16(value)
        u16(value shr 16)
    }
    fun text(value: String) {
        if (value.isEmpty()) return u8(0)
        u8(value.length + 1)
        value.forEach { u16(it.code) }
        u16(0)
    }
    fun codes(vararg values: Int) {
        u32(values.size)
        values.forEach { u16(it) }
    }
    u16(100) // PTP 1.00
    u32(0x11) // vendor extension: Sony
    u16(100)
    text("")
    u16(0) // functional mode: standard
    codes(
        Operation.GET_DEVICE_INFO, Operation.OPEN_SESSION, Operation.CLOSE_SESSION, Operation.GET_OBJECT_INFO, Operation.GET_OBJECT,
        Operation.SONY_CONNECT, Operation.SONY_EXTENSION_INFO, Operation.SONY_ALL_PROPERTIES,
    )
    codes() // events
    codes() // standard properties
    codes() // capture formats
    codes(0x3801) // picture formats: JPEG
    text("Sony Corporation")
    text("ILCE-6600")
    text("1.0")
    text("SIMULATED")
    return out.toByteArray()
}
