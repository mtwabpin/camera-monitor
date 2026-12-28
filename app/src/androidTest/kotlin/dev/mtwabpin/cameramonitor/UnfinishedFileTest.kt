package dev.mtwabpin.cameramonitor

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mtwabpin.cameramonitor.ptp.EventLog
import dev.mtwabpin.cameramonitor.record.Mp4File
import dev.mtwabpin.cameramonitor.record.RecordingProblem
import dev.mtwabpin.cameramonitor.record.mendMdat
import dev.mtwabpin.cameramonitor.record.openMuxer
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The recorder's muxer without encoders and without waiting. */
@RunWith(AndroidJUnit4::class)
class UnfinishedFileTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "unfinished.mp4")

    @After fun cleanUp() {
        file.delete()
    }

    @Test fun tenMinutesWithoutAnEnd() {
        val started = System.nanoTime()
        SyntheticVideo.write(openMuxer(FileOutputStream(file)), seconds = 600.0) // no close()
        checkUnfinished("10 minutes, written in ${(System.nanoTime() - started) / 1_000_000} ms")
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use(::mendMdat)
        checkUnfinished("10 minutes, mended")
    }

    private fun checkUnfinished(what: String) {
        val video = readTrack("video/") { it.setDataSource(file.path) }!!
        val sound = readTrack("audio/") { it.setDataSource(file.path) }!!
        report(
            "$what: ${file.length()} bytes, ${video.times.size} pictures to ${video.times.last()} us, " +
                "${sound.times.size} pieces of sound to ${sound.times.last()} us",
        )
        assertTrue(video.times.last() > 598_500_000)
        assertTrue(sound.times.last() > 598_500_000)
        assertTrue(video.times.size >= 598 * 30)
    }

    @Test fun moreThanTheRoomForTheIndexStillEndsWell() {
        val muxer = openMuxer(FileOutputStream(file), room = 100_000)
        SyntheticVideo.write(muxer, seconds = 180.0)
        muxer.close()
        val video = readTrack("video/") { it.setDataSource(file.path) }!!
        val sound = readTrack("audio/") { it.setDataSource(file.path) }!!
        assertEquals(180 * 30, video.times.size)
        assertTrue(sound.times.last() > 179_900_000)
    }

    @Test fun aFileThatCantBeWrittenIsReportedOnce() {
        file.writeBytes(ByteArray(0))
        val problems = CopyOnWriteArrayList<RecordingProblem>()
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { output ->
            val mp4 = Mp4File(output, EventLog { report(it) }, problems::add)
            mp4.addTrack(Mp4File.Track.PICTURE, SyntheticVideo.PICTURE_FORMAT)
            repeat(10) { mp4.write(Mp4File.Track.PICTURE, SyntheticVideo.picture(it.toLong()), it * 33_333L, isKey = true) }
            assertTrue(mp4.finish(330_000, 5_000))
            assertTrue(mp4.isBroken)
        }
        assertEquals(listOf(RecordingProblem.WRITE_FAILED), problems)
    }
}
