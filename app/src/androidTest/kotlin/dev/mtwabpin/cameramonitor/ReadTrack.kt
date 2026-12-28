package dev.mtwabpin.cameramonitor

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log

/** One track of a file, read without decoding. */
class ReadTrack(val format: MediaFormat, val times: List<Long>, val keys: Int) {
    val durationMicros = format.getLong(MediaFormat.KEY_DURATION)
}

fun readTrack(kind: String, open: (MediaExtractor) -> Unit): ReadTrack? {
    val extractor = MediaExtractor()
    try {
        open(extractor)
        val index = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(kind) }
            ?: return null
        extractor.selectTrack(index)
        val times = mutableListOf<Long>()
        var keys = 0
        while (extractor.sampleTime >= 0) {
            times += extractor.sampleTime
            if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) keys++
            extractor.advance()
        }
        return ReadTrack(extractor.getTrackFormat(index), times, keys)
    } finally {
        extractor.release()
    }
}

/** Measured numbers, for `adb logcat -s RecorderTest`. */
fun report(text: String) {
    Log.i("RecorderTest", "RESULT $text")
}
