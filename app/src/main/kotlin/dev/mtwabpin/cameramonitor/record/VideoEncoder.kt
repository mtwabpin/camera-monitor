package dev.mtwabpin.cameramonitor.record

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import dev.mtwabpin.cameramonitor.ptp.EventLog

/**
 * H.264 from what is drawn on [surface], to [file]. The constructor throws when no encoder can do it. [onFailure] comes from the encoder's
 * thread, at most once.
 */
@OptIn(UnstableApi::class)
internal class VideoEncoder(
    wantedWidth: Int,
    wantedHeight: Int,
    picturesPerSecond: Int,
    private val file: Mp4File,
    private val log: EventLog,
    private val onFailure: () -> Unit,
) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MIME)
    val width: Int
    val height: Int
    val surface: Surface
    @Volatile private var released = false
    private val drain: Thread

    init {
        try {
            val can = requireNotNull(codec.codecInfo.getCapabilitiesForType(MIME).videoCapabilities)
            width = roundDown(wantedWidth, can.widthAlignment)
            height = roundDown(wantedHeight, can.heightAlignment)
            val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, can.bitrateRange.clamp(BIT_RATE))
                setInteger(MediaFormat.KEY_FRAME_RATE, picturesPerSecond)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
            log.line("recording: ${codec.name}, ${width}x$height, $picturesPerSecond/s")
        } catch (e: Exception) {
            codec.release()
            throw e
        }
        drain = Thread(::run, "Video encoder").apply { start() }
    }

    /** Waits for the last picture. Nothing may be drawn on [surface] any more. */
    fun finish(timeoutMillis: Long) {
        try {
            codec.signalEndOfInputStream()
        } catch (e: IllegalStateException) { // broken already; the drain thread has said so
            log.line("recording: end of the pictures: $e")
        }
        drain.join(timeoutMillis)
        if (drain.isAlive) log.line("recording: the video encoder didn't finish in time")
    }

    fun release() {
        released = true
        try {
            codec.stop()
        } catch (_: IllegalStateException) { // broken already
        }
        codec.release()
        surface.release()
        drain.join(1_000)
    }

    private fun run() {
        val info = MediaCodec.BufferInfo()
        try {
            while (!released) {
                val index = codec.dequeueOutputBuffer(info, 100_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val format = MediaFormatUtil.createFormatFromMediaFormat(codec.outputFormat).buildUpon().setColorInfo(COLOURS).build()
                    file.addTrack(Mp4File.Track.PICTURE, format)
                }
                if (index < 0) continue
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val data = codec.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset + info.size) }
                    file.write(Mp4File.Track.PICTURE, data, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        } catch (e: IllegalStateException) { // MediaCodec.CodecException is one, too
            if (released) return
            log.line("recording: video encoder: $e")
            onFailure()
        }
    }

    private fun roundDown(size: Int, alignment: Int) = maxOf(2, alignment).let { maxOf(it, size / it * it) }

    private companion object {
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        const val BIT_RATE = 10_000_000
        val COLOURS: ColorInfo = ColorInfo.Builder()
            .setColorSpace(C.COLOR_SPACE_BT709).setColorRange(C.COLOR_RANGE_LIMITED).setColorTransfer(C.COLOR_TRANSFER_SDR).build()
    }
}
