package dev.mtwabpin.cameramonitor.ptp

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One JPEG from the camera: [length] bytes at [offset] of [bytes]. The array is reused, so read it only between take and release. */
class JpegFrame {
    var bytes = ByteArray(256 * 1024)
    var offset = 0
    var length = 0

    /** System.nanoTime() when the last byte arrived. */
    var arrivalNanos = 0L

    /** Counts different pictures since the connection started, from 1. */
    var number = 0L

    /** Makes room for [size] bytes and keeps the first [keep]. */
    fun ensureCapacity(size: Int, keep: Int = 0) {
        if (bytes.size < size) bytes = bytes.copyOf(keep).copyOf(maxOf(size, bytes.size * 2))
    }
}

/**
 * Hands the newest picture from the USB thread to the drawing thread. A picture that wasn't taken in time is replaced, never queued. Three
 * buffers go around: one being filled, one waiting, one being drawn.
 */
class FrameMailbox {
    private val lock = ReentrantLock()
    private val arrived = lock.newCondition()
    private val free = ArrayDeque(listOf(JpegFrame(), JpegFrame(), JpegFrame()))
    private var waiting: JpegFrame? = null

    /** Pictures handed in. */
    var published = 0L
        get() = lock.withLock { field }
        private set

    /** Pictures replaced by a newer one before anybody took them. */
    var skipped = 0L
        get() = lock.withLock { field }
        private set

    /** For the USB thread. Never waits. Give it back with [publish] or [release]. */
    fun frameToFill(): JpegFrame = lock.withLock { free.removeFirstOrNull() ?: JpegFrame() }

    fun publish(frame: JpegFrame) = lock.withLock {
        waiting?.let { free.addLast(it); skipped++ }
        waiting = frame
        published++
        arrived.signal()
    }

    /** For the drawing thread: the newest picture, or null after [timeoutMillis]. Give it back with [release]. */
    fun take(timeoutMillis: Long): JpegFrame? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (waiting == null) {
            if (left <= 0) return null
            left = arrived.awaitNanos(left)
        }
        waiting.also { waiting = null }
    }

    fun release(frame: JpegFrame) = lock.withLock { if (free.size < 3) free.addLast(frame) }

    /** Forgets a waiting picture, for example when the camera is gone. */
    fun clear() = lock.withLock {
        waiting?.let { free.addLast(it) }
        waiting = null
    }
}
