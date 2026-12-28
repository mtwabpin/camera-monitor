package dev.mtwabpin.cameramonitor.simulator

/** One file of a photo. [fill] writes its content: the array, where the content starts, and how long it is. */
class SimulatedFile(val name: String, val format: Int, size: Int, fill: (ByteArray, Int, Int) -> Unit) {
    constructor(name: String, format: Int, content: ByteArray) :
        this(name, format, content.size, { bytes, at, _ -> content.copyInto(bytes, at) })

    /** With room for the header in front, so that a RAW file isn't copied for sending. */
    internal val container = ByteArray(HEADER + size).also { fill(it, HEADER, size) }
    val size: Long get() = (container.size - HEADER).toLong()
    val content: ByteArray get() = container.copyOfRange(HEADER, container.size)

    private companion object {
        const val HEADER = 12
    }
}

/**
 * The part of the camera's memory that holds photos until the computer has fetched them. It outlives the cable: give the same one to the next
 * [SimulatedCamera]. Can be used from any thread.
 *
 * [destination] is d222: 1 for the computer only, 17 for computer and card. For [oldNumberMillis] after a photo was fetched, d215 still tells
 * the number from before; nobody knows whether the real camera does that.
 */
class PhotoMemory(@Volatile var destination: Int = 17, private val oldNumberMillis: Long = 0) {
    private class Waiting(val file: SimulatedFile, val readyNanos: Long)

    private val waiting = ArrayDeque<Waiting>()
    private var oldNumber = 0
    private var oldUntilNanos = Long.MIN_VALUE

    /** The camera shows its progress bar and takes no other photo. */
    val isStuck: Boolean get() = synchronized(this) { waiting.isNotEmpty() }

    /**
     * Presses the shutter: all [files] go into the memory and can be fetched from [readyNanos] on. Returns false when the camera is stuck,
     * because an earlier photo was never fetched.
     */
    fun shoot(files: List<SimulatedFile>, readyNanos: Long): Boolean = synchronized(this) {
        if (waiting.isNotEmpty()) return false
        files.forEach { waiting.addLast(Waiting(it, readyNanos)) }
        true
    }

    internal fun d215(now: Long): Int = synchronized(this) { if (now < oldUntilNanos) oldNumber else number(now) }

    private fun number(now: Long) = if (ready(now) != null) READY + waiting.size else waiting.size

    /** Null when there is no photo, or when the camera is still working on it. */
    internal fun ready(now: Long): SimulatedFile? = synchronized(this) { waiting.firstOrNull()?.takeIf { it.readyNanos <= now }?.file }

    internal fun fetched(now: Long) {
        synchronized(this) {
            oldNumber = number(now)
            oldUntilNanos = now + oldNumberMillis * 1_000_000
            waiting.removeFirst()
        }
    }

    private companion object {
        const val READY = 0x8000
    }
}
