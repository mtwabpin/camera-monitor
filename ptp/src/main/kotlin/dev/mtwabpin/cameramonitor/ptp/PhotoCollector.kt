package dev.mtwabpin.cameramonitor.ptp

import java.io.IOException
import java.util.Locale

/** Counts what went wrong with photos on one cable, also over several attempts to connect, so that nothing is tried without end. */
class PhotoTries {
    internal var failures = 0

    /** The value of d215 at which the app has given up. A new photo changes it. */
    internal var givenUpAt = -1
}

/**
 * Fetches the photos that the camera wants to hand over. In PC Remote mode it keeps each one in its memory and shows a progress bar until the
 * computer has fetched it. Runs on the USB thread between two live pictures.
 */
class PhotoCollector(
    private val camera: SonyCamera,
    private val store: PhotoStore,
    private val log: EventLog,
    private val tries: PhotoTries = PhotoTries(),
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
) {
    /** True while photos are being fetched. The connection should not be closed then. */
    @Volatile var isCollecting = false
        private set

    /** The camera is working on a photo. */
    val isComing: Boolean get() = state?.isComing == true

    private var state: PhotoState? = null
    private var nextLook: Long? = null
    private var last: PhotoInfo? = null
    private var waitingAtLast = 0

    private var looks = 0
    private var lookNanos = 0L
    private var longestLook = 0L
    private var lastLook = 0L

    /**
     * Looks whether photos wait, when it is time to, and fetches all of them. Right after a live picture is the best moment, because the
     * camera has nothing else to send then; without live pictures it looks a little later all the same.
     */
    @Throws(CameraException::class)
    fun look(afterPicture: Boolean) {
        val now = camera.nanoTime()
        nextLook?.let { if (now < it || !afterPicture && now < it + LATE) return }
        var pause = PAUSE
        try {
            val found = ask()
            pause = when {
                found.isComing -> SHORT_PAUSE
                found.ready > 0 -> collect(found)
                else -> PAUSE
            }
        } catch (e: CameraException.Refused) {
            log.line("photos: ${e.message}")
            pause = LONG_PAUSE
        } finally {
            // Looking must stay cheap, however long the camera needs for it.
            nextLook = camera.nanoTime() + maxOf(pause, lastLook.coerceAtMost(LONG_PAUSE / 10) * 10)
        }
    }

    /**
     * Before the session ends: fetches what waits, and also a photo that the camera is still working on, if that takes less than
     * [patienceMillis]. Otherwise the camera would hang with it until the next connection.
     */
    @Throws(CameraException::class)
    fun finish(patienceMillis: Long) {
        isCollecting = true
        try {
            val end = camera.nanoTime() + patienceMillis * MILLI
            while (true) {
                val found = ask()
                if (found.ready > 0) collect(found)
                else if (!found.isComing || camera.nanoTime() > end) return
                else sleepMillis(CONFIRM_MILLIS)
                if (found.waiting == tries.givenUpAt || camera.nanoTime() > end) return
            }
        } finally {
            isCollecting = false
        }
    }

    private fun ask(): PhotoState {
        val asked = camera.nanoTime()
        val new = camera.photoState()
        val took = camera.nanoTime() - asked
        looks++
        lastLook = took
        lookNanos += took
        longestLook = maxOf(longestLook, took)
        if (new.waiting != (state?.waiting ?: 0)) log.line("photos: d215 is %04x, d222 is %s".format(new.waiting, new.destination))
        state = new
        return new
    }

    /** Fetches one after the other until none is left. Returns how long to wait before the next look. */
    private fun collect(first: PhotoState): Long {
        val wasCollecting = isCollecting
        isCollecting = true
        try {
            var now = first
            while (now.ready > 0) {
                if (now.waiting == tries.givenUpAt) {
                    store.notHandedOver()
                    return LONG_PAUSE
                }
                val pause = fetch(now)
                if (pause > 0) return pause
                val before = now.waiting
                now = ask()
                if (now.waiting == before) {
                    // RAW and JPEG may count as one photo. But it could also be an old number, and asking for a photo that isn't there can
                    // crash the camera. So the camera has to say it twice.
                    sleepMillis(CONFIRM_MILLIS)
                    now = ask()
                }
            }
            return PAUSE
        } finally {
            isCollecting = wasCollecting
        }
    }

    /** Returns 0 when the photo is out of the camera, otherwise how long to wait before trying again. */
    private fun fetch(offered: PhotoState): Long {
        val started = camera.nanoTime()
        val photo = try {
            camera.photoInfo()
        } catch (e: CameraException) {
            if (e is CameraException.Gone) throw e
            val pause = failed("${e.message}", offered)
            if (e is CameraException.Refused) return pause else throw e
        }
        val informed = camera.nanoTime()
        if (photo.size == 0L) return failed("the camera names no size", offered)
        if (last?.let { it.name == photo.name && it.size == photo.size } == true && offered.waiting == waitingAtLast) {
            // Otherwise it would fill the phone with copies.
            tries.failures = MOST_FAILURES
            return failed("the same one again, although it was fetched", offered)
        }
        val target = store.begin(photo, offered.isOnCard)
        var problem: IOException? = null
        var finished = false
        val result = try {
            camera.fetchPhoto { bytes, offset, length ->
                // When the phone can't write any more, the rest is still read, so that the camera isn't left in the middle of an answer.
                if (problem == null) try { target.write(bytes, offset, length) } catch (e: IOException) { problem = e }
            }.also { finished = true }
        } catch (e: CameraException) {
            if (e !is CameraException.Gone) failed("${e.message}", offered)
            throw e
        } finally {
            if (!finished) {
                target.incomplete()
                log.line("photo: ${describe(photo)} broke off after ${millis(camera.nanoTime() - informed)} ms")
            }
        }
        val took = camera.nanoTime() - informed
        log.line("photo: %s, info after %d ms, answer %04x, %d of %d bytes in %d ms, %.1f MB/s, d215 was %04x%s".format(
            Locale.ROOT, describe(photo), millis(informed - started), result.response, result.received, result.announced, millis(took),
            if (took > 0) result.received * 1e3 / took else 0.0, offered.waiting, problem?.let { "; not written: ${it.message}" } ?: ""))
        if (!result.isComplete || problem != null) {
            target.incomplete()
            if (result.response != Response.OK) return failed("not handed over", offered)
        } else {
            target.complete()
        }
        tries.failures = 0
        tries.givenUpAt = -1
        last = photo
        waitingAtLast = offered.waiting
        return 0
    }

    /** Returns how long to wait before trying again. */
    private fun failed(why: String, offered: PhotoState): Long {
        val attempt = ++tries.failures
        val isLast = attempt >= MOST_FAILURES
        log.line("photo: $why, attempt $attempt" + if (isLast) "; giving up until d215 changes" else "")
        if (isLast) {
            tries.failures = 0
            tries.givenUpAt = offered.waiting
            store.notHandedOver()
        }
        return attempt.coerceAtMost(5) * SECOND
    }

    private fun describe(photo: PhotoInfo) = "format %04x, %d bytes".format(photo.format, photo.size)

    private fun millis(nanos: Long) = nanos / 1_000_000

    /** For the log. The counting starts again. */
    fun report(): String {
        val line = "%d looks for photos, %.1f ms each, longest %.1f ms".format(
            Locale.ROOT, looks, if (looks > 0) lookNanos / 1e6 / looks else 0.0, longestLook / 1e6)
        looks = 0
        lookNanos = 0
        longestLook = 0
        return line
    }

    private companion object {
        const val MILLI = 1_000_000L
        const val SECOND = 1000 * MILLI
        const val PAUSE = 300 * MILLI

        /** While the camera works on a photo. */
        const val SHORT_PAUSE = 100 * MILLI
        const val LONG_PAUSE = 5 * SECOND
        const val LATE = 100 * MILLI
        const val CONFIRM_MILLIS = 100L
        const val MOST_FAILURES = 4
    }
}
