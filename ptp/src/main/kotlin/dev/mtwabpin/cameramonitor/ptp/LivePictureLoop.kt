package dev.mtwabpin.cameramonitor.ptp

import java.util.Locale

/** Asks for pictures at the camera's pace and publishes each new one. In between, [photos] fetches what the camera's shutter leaves behind. */
class LivePictureLoop(
    private val camera: SonyCamera,
    private val mailbox: FrameMailbox,
    private val log: EventLog,
    private val photos: PhotoCollector? = null,
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
) {
    /** Runs until [isActive] says no or the thread is interrupted. Broken pictures are counted and skipped. */
    @Throws(CameraException::class)
    fun run(isActive: () -> Boolean) {
        val pace = Pace()
        val report = Report(camera.nanoTime())
        val trouble = Trouble()
        var frame = mailbox.frameToFill()
        var gotPicture = false
        try {
            while (isActive()) {
                var asked = 0L
                val result = try {
                    // Before the pause, because after it the next picture is nearly due.
                    photos?.look(afterPicture = gotPicture)
                    gotPicture = false
                    if (!isActive()) break
                    sleepMillis(pace.pauseMillis(camera.nanoTime()))
                    asked = camera.nanoTime()
                    camera.nextPicture(frame).also { trouble.over() }
                } catch (e: CameraException) {
                    if (trouble.isTooMuch(e, camera.nanoTime(), photos?.isComing == true)) throw e
                    log.line("live picture: ${e.message}; trying on")
                    sleepMillis(REFUSED_PAUSE)
                    continue
                }
                val answered = camera.nanoTime()
                when (result) {
                    LiveResult.NEW -> {
                        pace.picture(frame.arrivalNanos)
                        report.picture(frame.arrivalNanos, answered - asked)
                        mailbox.publish(frame)
                        gotPicture = true
                        frame = mailbox.frameToFill()
                    }
                    LiveResult.BROKEN -> {
                        // The camera did have a new one, so its clock goes on from here.
                        pace.picture(answered)
                        report.broken++
                    }
                    LiveResult.REPEATED -> {
                        pace.nothingYet()
                        report.repeated++
                    }
                    LiveResult.TOO_EARLY -> {
                        pace.nothingYet()
                        report.tooEarly++
                    }
                }
                if (report.isDue(answered)) log.line(report.finish(answered) + (photos?.let { "; " + it.report() } ?: ""))
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            mailbox.release(frame)
            log.line(report.finish(camera.nanoTime()))
        }
    }

    /** Which failures the loop lives with: one silence or senseless answer, and refusals for a short while, for example during a change of mode. */
    private class Trouble {
        private var failures = 0
        private var refusedSince = 0L
        private var refused = false

        fun over() {
            failures = 0
            refused = false
        }

        /** With [photoIsComing] the camera may be busy for as long as its longest exposure takes. */
        fun isTooMuch(e: CameraException, now: Long, photoIsComing: Boolean): Boolean = when (e) {
            is CameraException.Gone -> true
            is CameraException.NoAnswer, is CameraException.BadAnswer -> ++failures > 1
            is CameraException.Refused -> {
                if (!refused) refusedSince = now
                refused = true
                e.response == Response.SESSION_NOT_OPEN || now - refusedSince > (if (photoIsComing) PHOTO_PATIENCE else REFUSED_PATIENCE)
            }
        }
    }

    private class Report(private var since: Long) {
        var tooEarly = 0
        var repeated = 0
        var broken = 0
        private var pictures = 0
        private var answerNanos = 0L
        private var longestGap = 0L
        private var lastPicture = since

        fun picture(arrival: Long, answer: Long) {
            pictures++
            answerNanos += answer
            longestGap = maxOf(longestGap, arrival - lastPicture)
            lastPicture = arrival
        }

        fun isDue(now: Long) = now - since >= REPORT_EVERY

        /** The line for the log. The counting starts again. */
        fun finish(now: Long): String {
            val seconds = (now - since) / 1e9
            val line = "%.1f s: %d pictures (%.1f/s), %d too early, %d repeated, %d broken, longest gap %.0f ms, one answer %.1f ms".format(
                Locale.ROOT, seconds, pictures, if (seconds > 0) pictures / seconds else 0.0, tooEarly, repeated, broken,
                maxOf(longestGap, now - lastPicture) / 1e6, if (pictures > 0) answerNanos / 1e6 / pictures else 0.0,
            )
            since = now
            pictures = 0
            answerNanos = 0
            longestGap = 0
            tooEarly = 0
            repeated = 0
            broken = 0
            return line
        }
    }

    private companion object {
        const val REPORT_EVERY = 10_000_000_000L
        const val REFUSED_PAUSE = 50L
        const val REFUSED_PATIENCE = 3_000_000_000L
        const val PHOTO_PATIENCE = 40_000_000_000L
    }
}

/**
 * Decides when to ask next. Asking too early costs half a millisecond, asking too late delays the picture. So it sleeps for half of the usual
 * interval, then looks every 5 ms, and every 2 ms from shortly before the picture is due. The looks in between keep the delay small when the
 * camera suddenly gets up to twice as fast.
 */
internal class Pace {
    private var hasPicture = false
    private var lastPicture = 0L
    private var lastGap = 0L

    /** Whether the camera said "nothing yet" since the last picture. Only then is the arrival also the moment when the picture was ready. */
    private var sawItComing = false

    /** Nanoseconds from picture to picture, 0 while unknown. */
    var usual = 0L
        private set

    fun picture(arrival: Long) {
        if (hasPicture) learn(arrival - lastPicture)
        hasPicture = true
        lastPicture = arrival
        sawItComing = false
    }

    fun nothingYet() {
        sawItComing = true
    }

    private fun learn(gap: Long) {
        usual = when {
            // A pause, for example a menu. Whatever comes next can have another rate.
            gap > PAUSE -> 0
            !sawItComing -> minOf(usual, gap)
            usual == 0L -> gap
            gap < usual * 3 / 4 -> gap
            gap <= usual * 5 / 4 -> usual + (gap - usual) / 4
            // One long gap can be a hiccup, two are a slower rate.
            lastGap > usual * 5 / 4 -> minOf(gap, lastGap)
            else -> usual
        }
        lastGap = gap
    }

    fun pauseMillis(now: Long): Long {
        val waited = if (hasPicture) now - lastPicture else 0
        return when {
            waited > PAUSE * 4 -> 10
            !sawItComing && usual / 2 - waited >= 2 * MILLI -> (usual / 2 - waited) / MILLI
            waited + 5 * MILLI <= usual * 17 / 20 -> 5
            else -> 2
        }
    }

    private companion object {
        const val MILLI = 1_000_000L
        const val PAUSE = 250 * MILLI
    }
}
