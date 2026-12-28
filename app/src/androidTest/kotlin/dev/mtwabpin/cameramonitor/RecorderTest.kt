package dev.mtwabpin.cameramonitor

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.ImageReader
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mtwabpin.cameramonitor.picture.LivePicture
import dev.mtwabpin.cameramonitor.ptp.EventLog
import dev.mtwabpin.cameramonitor.ptp.FrameMailbox
import dev.mtwabpin.cameramonitor.record.Recorder
import dev.mtwabpin.cameramonitor.record.RecordingOptions
import dev.mtwabpin.cameramonitor.record.RecordingProblem
import dev.mtwabpin.cameramonitor.record.RecordingState
import dev.mtwabpin.cameramonitor.record.SavedRecording
import dev.mtwabpin.cameramonitor.record.openMuxer
import java.io.FileOutputStream
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecorderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val log = EventLog { Log.i("RecorderTest", it) }
    private val mailbox = FrameMailbox()
    private val camera = TestCamera(mailbox)
    private val picture = LivePicture(mailbox, log)
    private val made = mutableListOf<Uri>()

    @Before fun prepare() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        // The app itself has started, too, and looks for unfinished recordings.
        Thread.getAllStackTraces().keys.filter { it.name == "recover" }.forEach { it.join() }
    }

    @After fun cleanUp() {
        camera.close()
        picture.close()
        made.forEach { context.contentResolver.delete(it, null, null) }
    }

    @Test fun pictureAndSoundWithTheRealTimes() {
        startCamera(1024, 576)
        val recorder = Recorder(context, picture, log)
        recorder.start(RecordingOptions(sound = true, soundShiftMillis = 0))
        assertTrue(waitForRecording(recorder).sound)
        Thread.sleep(2_500)
        recorder.recoverUnfinished() // must not touch the one that is being recorded
        Thread.sleep(2_500)
        val saved = stop(recorder)

        val video = read(saved.uri, "video/")!!
        assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, video.format.getString(MediaFormat.KEY_MIME))
        assertEquals(1024, video.format.getInteger(MediaFormat.KEY_WIDTH))
        assertEquals(576, video.format.getInteger(MediaFormat.KEY_HEIGHT))
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, video.format.getInteger(MediaFormat.KEY_COLOR_STANDARD))
        assertEquals(MediaFormat.COLOR_RANGE_LIMITED, video.format.getInteger(MediaFormat.KEY_COLOR_RANGE))
        val missing = checkTimes(video.times)
        val sound = read(saved.uri, "audio/")!!
        val soundEnd = sound.times.last() + 21_333
        report(
            "5 s: ${video.times.size} pictures, ${video.keys} key frames, $missing missing, ${mailbox.skipped} skipped, " +
                "picture ${video.durationMicros} us, sound ${sound.times.first()} to $soundEnd us, saved ${saved.durationMillis} ms",
        )
        assertEquals(saved.pictures, video.times.size.toLong())
        assertTrue("key frames: ${video.keys}", video.keys >= 3)
        assertTrue("$missing missing, ${mailbox.skipped} skipped", missing <= mailbox.skipped)
        assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC, sound.format.getString(MediaFormat.KEY_MIME))
        assertEquals(48_000, sound.format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
        assertEquals(1, sound.format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        assertTrue(saved.sound)
        assertTrue("sound starts at ${sound.times.first()}", sound.times.first() < 100_000)
        assertTrue("sound ends at $soundEnd, picture at ${video.durationMicros}", abs(soundEnd - video.durationMicros) < 100_000)
        assertTrue(abs(saved.durationMillis - video.durationMicros / 1000) <= 50)
        assertTrue(saved.durationMillis in 4_900..6_500)
    }

    @Test fun withoutMicrophoneAnotherSizeAndAScreenThatGoes() {
        startCamera(1024, 680)
        val screen = ImageReader.newInstance(800, 800, PixelFormat.RGBA_8888, 3)
        picture.setScreen(screen.surface, 800, 800)
        Thread.sleep(400)
        screen.acquireLatestImage()!!.use { image ->
            val plane = image.planes[0]
            fun at(x: Int, y: Int) = (0..2).map { plane.buffer.get(y * plane.rowStride + x * plane.pixelStride + it).toInt() and 0xff }
            assertNear(TestCamera.COLOUR, at(400, 400).let { Color.rgb(it[0], it[1], it[2]) }, 6)
            assertEquals(listOf(0, 0, 0), at(400, 100)) // the picture is 800x531
            assertEquals(listOf(0, 0, 0), at(400, 700))
            // The bar is at the lower edge: the picture isn't upside down.
            assertTrue((0 until 800).any { at(it, 650).min() > 200 })
        }
        val recorder = Recorder(NoMicrophone(context), picture, log)
        recorder.start(RecordingOptions(sound = true, soundShiftMillis = 0))
        assertFalse(waitForRecording(recorder).sound)
        Thread.sleep(1_000)
        val drawMillis = picture.stats.value.drawMillis
        picture.setScreen(null)
        screen.close()
        camera.damageNext = true
        Thread.sleep(1_000)
        camera.pictures = TestCamera.draw(1024, 576)
        Thread.sleep(1_500)
        val saved = stop(recorder)

        assertFalse(saved.sound)
        assertNull(read(saved.uri, "audio/"))
        val video = read(saved.uri, "video/")!!
        assertEquals(1024, video.format.getInteger(MediaFormat.KEY_WIDTH))
        assertEquals(680, video.format.getInteger(MediaFormat.KEY_HEIGHT))
        val missing = checkTimes(video.times)
        val stats = picture.stats.value
        report(
            "size change: ${video.times.size} pictures, $missing missing, ${stats.skipped} skipped, ${stats.broken} broken, " +
                "from arrival to the screen $drawMillis ms",
        )
        assertEquals(1, stats.broken)
        assertEquals(576, stats.height)
        assertTrue("$missing missing, ${stats.skipped} skipped", missing <= stats.skipped)
        val (first, last) = MediaMetadataRetriever().use { reader ->
            reader.setDataSource(context, saved.uri)
            reader.frame(200_000) to reader.frame(video.times.last() - 200_000)
        }
        report("colours in the file: %08x of %08x, above the picture %08x".format(first.getPixel(512, 340), TestCamera.COLOUR, last.getPixel(512, 20)))
        assertNear(TestCamera.COLOUR, first.getPixel(512, 340), 14)
        assertNear(TestCamera.COLOUR, first.getPixel(512, 20), 14)
        assertNear(TestCamera.COLOUR, last.getPixel(512, 340), 14)
        assertNear(Color.BLACK, last.getPixel(512, 20), 14) // letterboxed: 52 black lines above and below
        assertNear(Color.BLACK, last.getPixel(512, 660), 14)
    }

    @Test fun stopRightAfterStart() {
        startCamera(640, 480)
        val recorder = Recorder(context, picture, log)
        recorder.start(RecordingOptions(sound = true, soundShiftMillis = 0))
        recorder.stop()
        assertTrue(recorder.awaitIdle(10_000))
        val idle = recorder.state.value as RecordingState.Idle
        report("stop right after start: $idle")
        val saved = idle.lastSaved
        if (saved == null) {
            assertEquals(RecordingProblem.NO_PICTURE, idle.problem)
        } else {
            made += saved.uri
            assertNotNull(read(saved.uri, "video/"))
        }
        assertEquals(emptyList<Uri>(), pending())
    }

    @Test fun noPicturesLeaveNoFileAndAPauseKeepsTheSound() {
        startCamera(640, 480)
        val recorder = Recorder(context, picture, log)
        camera.paused = true
        Thread.sleep(200)
        recorder.start(RecordingOptions(sound = true, soundShiftMillis = 0))
        waitForRecording(recorder)
        Thread.sleep(300)
        recorder.stop()
        assertTrue(recorder.awaitIdle(10_000))
        assertEquals(RecordingState.Idle(null, RecordingProblem.NO_PICTURE), recorder.state.value)
        assertEquals(emptyList<Uri>(), pending())

        camera.paused = false
        recorder.start(RecordingOptions(sound = true, soundShiftMillis = -100))
        waitForRecording(recorder)
        Thread.sleep(700)
        camera.paused = true
        Thread.sleep(1_500)
        val saved = stop(recorder)
        val video = read(saved.uri, "video/")!!
        val sound = read(saved.uri, "audio/")!!
        report("pause: last picture ${video.times.last()} us, picture track ${video.durationMicros} us, sound to ${sound.times.last()} us")
        assertTrue(video.durationMicros - video.times.last() > 1_300_000)
        assertTrue(abs(sound.times.last() - video.durationMicros) < 100_000)
    }

    @Test fun recoversWhatAKilledAppLeft() {
        val unfinished = insert("Movies/Camera Monitor")
        val empty = insert("Movies/Camera Monitor")
        val elsewhere = insert("Movies/Something else")
        context.contentResolver.openFileDescriptor(unfinished, "rw")!!.use { file ->
            // No close(): that's what being killed looks like. The samples after the last index stay behind it.
            SyntheticVideo.write(openMuxer(FileOutputStream(file.fileDescriptor)), seconds = 10.7)
        }
        context.contentResolver.openFileDescriptor(empty, "rw")!!.close()
        Recorder(context, picture, log).recoverUnfinished()

        assertEquals(0, pendingFlag(unfinished))
        val video = read(unfinished, "video/")!!
        report("recovered: ${video.times.size} pictures to ${video.times.last()} us of 10700000")
        assertTrue(video.times.last() >= 9_600_000)
        assertNull(pendingFlag(empty))
        made -= empty // deleting it again is refused
        assertEquals(1, pendingFlag(elsewhere))
    }

    private fun startCamera(width: Int, height: Int) {
        camera.pictures = TestCamera.draw(width, height)
        camera.start()
        waitFor("picture") { picture.stats.value.width == width }
    }

    private fun waitForRecording(recorder: Recorder): RecordingState.Recording {
        waitFor("recording") { recorder.state.value !is RecordingState.Idle }
        return recorder.state.value as RecordingState.Recording
    }

    private fun waitFor(what: String, isThere: () -> Boolean) {
        val until = System.nanoTime() + 10_000_000_000
        while (!isThere()) {
            assertTrue("no $what", System.nanoTime() < until)
            Thread.sleep(10)
        }
    }

    private fun stop(recorder: Recorder): SavedRecording {
        recorder.stop()
        assertTrue(recorder.awaitIdle(20_000))
        val idle = recorder.state.value as RecordingState.Idle
        val saved = requireNotNull(idle.lastSaved) { "$idle" }
        made += saved.uri
        assertNull(idle.problem)
        assertEquals(0, pendingFlag(saved.uri))
        return saved
    }

    /** Every time in the file is an arrival time within 1 ms. Returns how many arrivals in between are missing. */
    private fun checkTimes(times: List<Long>): Int {
        val arrivals = camera.arrivals.map { it / 1_000 }
        assertEquals(0L, times.first())
        assertTrue(times.zipWithNext().all { (a, b) -> b > a })
        fun matches(zero: Long) = times.count { time -> arrivals.any { abs(it - zero - time) <= 1_000 } }
        val zero = arrivals.maxBy(::matches)
        assertEquals("times that are arrival times", times.size, matches(zero))
        return arrivals.count { it in zero..zero + times.last() + 1_000 } - times.size
    }

    private fun MediaMetadataRetriever.frame(micros: Long): Bitmap = getFrameAtTime(micros, MediaMetadataRetriever.OPTION_CLOSEST)!!

    private fun assertNear(expected: Int, actual: Int, tolerance: Int) {
        val off = maxOf(
            abs(Color.red(expected) - Color.red(actual)),
            abs(Color.green(expected) - Color.green(actual)),
            abs(Color.blue(expected) - Color.blue(actual)),
        )
        assertTrue("%08x instead of %08x".format(actual, expected), off <= tolerance)
    }

    private fun read(uri: Uri, kind: String) = context.contentResolver.openFileDescriptor(uri, "r")!!.use { file ->
        readTrack(kind) { it.setDataSource(file.fileDescriptor) }
    }

    private val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun insert(folder: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "test_${System.nanoTime()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return context.contentResolver.insert(collection, values)!!.also { made += it }
    }

    private fun pendingFlag(uri: Uri): Int? =
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)
            ?.use { if (it.moveToFirst()) it.getInt(0) else null }

    @Suppress("DEPRECATION")
    private fun pending(): List<Uri> = context.contentResolver.query(
        MediaStore.setIncludePending(collection), arrayOf(MediaStore.MediaColumns._ID), "is_pending=1 AND relative_path=?",
        arrayOf("Movies/Camera Monitor/"), null,
    )!!.use { rows -> generateSequence { if (rows.moveToNext()) ContentUris.withAppendedId(collection, rows.getLong(0)) else null }.toList() }

    /** As if the owner had said no. Really taking the permission away would end the test's process. */
    private class NoMicrophone(base: Context) : ContextWrapper(base) {
        override fun checkSelfPermission(permission: String) =
            if (permission == Manifest.permission.RECORD_AUDIO) PackageManager.PERMISSION_DENIED else super.checkSelfPermission(permission)
    }
}
