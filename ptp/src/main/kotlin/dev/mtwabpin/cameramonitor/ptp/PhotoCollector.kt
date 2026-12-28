package dev.mtwabpin.cameramonitor.ptp

import java.io.IOException
import java.util.Locale

/** Counts what went wrong with photos on one cable, also over several attempts to connect, so that nothing is tried without end. */
class PhotoTries {
    internal var failures = 0

    /** The value of d215 at which the app has given up, or -1. Another value is another chance. */
    internal var givenUpAt = -1

    /** After giving up there are a few late attempts: the camera may only have been busy. */
    internal var lateAttempts = 0
    internal var nextAttempt = 0L

    internal fun forget() {
        failures = 0
        givenUpAt = -1
        lateAttempts = 0
    }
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
    /** True while a photo is being fetched, and during [finish]. The connection should not be closed then. */
    @Volatile var isCollecting = false
        private set

    /** The camera is working on a photo. */
    val isComing: Boolean get() = state?.isComing == true

    @Volatile private var shouldStop = false
    private var state: PhotoState? = null
    private var nextLook: Long? = null

    /** The last photo that arrived whole, while the camera offers more, and d215 before it. */
    private var last: PhotoInfo? = null
    private var waitingAtLast = 0

    private var looks = 0
    private var lookNanos = 0L
    private var longestLook = 0L
    private var lastLook = 0L

    /**
     * Looks whether a photo waits, when it is time to, and fetches one. If more are waiting, it is time again at once, so that a live picture
     * gets through between two photos. Right after a live picture is the best moment, because the camera has nothing else to send then; without
     * live pictures it looks a little later all the same.
     */
    @Throws(CameraException::class)
    fun look(afterPicture: Boolean) {
        val now = camera.nanoTime()
        nextLook?.let { if (now < it || !afterPicture && now < it + LATE) return }
        var pause = PAUSE
        try {
            pause = step()
        } catch (e: CameraException.Refused) {
            log.line("photos: ${e.message}")
            pause = LONG_PAUSE
        } finally {
            // Looking must stay cheap, however long the camera needs for it.
            nextLook = camera.nanoTime() + maxOf(pause, lastLook.coerceAtMost(LONG_PAUSE / 10) * 10)
        }
    }

    /**
     * Before the session ends: fetches everything that waits, and also a photo that the camera is still working on, if that takes less than
     * [patienceMillis]. Otherwise the camera would hang with it until the next connection.
     */
    @Throws(CameraException::class)
    fun finish(patienceMillis: Long) {
        isCollecting = true
        try {
            val end = camera.nanoTime() + patienceMillis * MILLI
            while (!shouldStop) {
                val pause = step()
                val left = state ?: return
                if (left.ready == 0 && !left.isComing || left.waiting == tries.givenUpAt) return
                if (camera.nanoTime() + pause > end && (pause > 0 || left.isComing)) break
                if (pause > 0) sleepMillis(pause / MILLI)
            }
            state?.let { if (it.ready > 0 || it.isComing) log.line("photos: left the camera with d215 = %04x".format(it.waiting)) }
        } finally {
            isCollecting = false
        }
    }

    /** From another thread: [finish] ends after the photo that is being fetched. */
    fun stopSoon() {
        shouldStop = true
    }

    /** One look, and one photo if there is one. Returns how long to wait before the next. */
    private fun step(): Long {
        val found = ask()
        if (found.isComing) return SHORT_PAUSE
        if (found.ready == 0) return PAUSE
        if (found.waiting == tries.givenUpAt) {
            store.notHandedOver()
            if (tries.lateAttempts >= MOST_LATE_ATTEMPTS || camera.nanoTime() < tries.nextAttempt) return LONG_PAUSE
            tries.lateAttempts++
        }
        val wasCollecting = isCollecting
        isCollecting = true
        try {
            val pause = fetch(found)
            if (pause > 0) return pause
            // The same number again can be right: RAW and JPEG may count as one photo. But it could also be an old one, and asking for a photo
            // that isn't there can crash the camera. So the camera has to say it once more a moment later.
            return if (ask().waiting == found.waiting) CONFIRM else 0
        } finally {
            isCollecting = wasCollecting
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
        // The camera is free, so whatever comes next is a new photo.
        if (new.ready == 0) last = null
        if (new.ready == 0 || tries.givenUpAt >= 0 && new.waiting != tries.givenUpAt) tries.forget()
        state = new
        return new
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
            tries.lateAttempts = MOST_LATE_ATTEMPTS
            return failed("the same one again, although it was fetched", offered)
        }
        val target = store.begin(photo, offered.isOnCard)

        var problem: IOException? = null
        var received = 0L
        val result = try {
            camera.fetchPhoto { bytes, offset, length ->
                received += length
                // When the phone can't write any more, the rest is still read, so that the camera isn't left in the middle of an answer.
                if (problem == null) try { target.write(bytes, offset, length) } catch (e: IOException) { problem = e }
            }
        } catch (e: CameraException) {
            log.line("photo: ${describe(photo)} broke off after $received bytes and ${millis(camera.nanoTime() - informed)} ms")
            target.incomplete(isStillInCamera = received == 0L && e !is CameraException.Gone)
            if (e !is CameraException.Gone) failed("${e.message}", offered)
            throw e
        }
        val took = camera.nanoTime() - informed
        log.line("photo: %s, info after %d ms, answer %04x, %d of %d bytes in %d ms, %.1f MB/s, d215 was %04x%s".format(
            Locale.ROOT, describe(photo), millis(informed - started), result.response, result.received, result.announced, millis(took),
            if (took > 0) result.received * 1e3 / took else 0.0, offered.waiting, problem?.let { "; not written: ${it.message}" } ?: ""))
        if (result.response != Response.OK) {
            target.incomplete(isStillInCamera = true)
            return failed("not handed over", offered)
        }
        if (result.isComplete && problem == null) target.complete() else target.incomplete(isStillInCamera = false)
        tries.forget()
        last = photo.takeIf { result.isComplete }
        waitingAtLast = offered.waiting
        return 0
    }

    /** Returns how long to wait before trying again. */
    private fun failed(why: String, offered: PhotoState): Long {
        val attempt = ++tries.failures
        val givesUp = attempt >= MOST_FAILURES || tries.givenUpAt >= 0
        log.line("photo: $why, attempt $attempt" + if (givesUp) "; giving up for now" else "")
        if (givesUp) {
            tries.givenUpAt = offered.waiting
            tries.nextAttempt = camera.nanoTime() + LATE_ATTEMPT
            store.notHandedOver()
        }
        return attempt.coerceAtMost(5) * SECOND
    }

    private fun describe(photo: PhotoInfo) = "format %04x, %d bytes".format(photo.format, photo.size)

    private fun millis(nanos: Long) = nanos / MILLI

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
        const val CONFIRM = 250 * MILLI
        const val MOST_FAILURES = 4
        const val LATE_ATTEMPT = 30 * SECOND
        const val MOST_LATE_ATTEMPTS = 10
    }
}
