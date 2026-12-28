package dev.mtwabpin.cameramonitor

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import java.nio.ByteBuffer

/** Small made-up samples with real parameter sets (128x96). Players can open such a file and read its samples, not decode them. */
@OptIn(UnstableApi::class)
object SyntheticVideo {
    val PICTURE_FORMAT: Format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(128).setHeight(96).setInitializationData(
        listOf(
            byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x0a, 0xf8.toByte(), 0x41, 0xa2.toByte()),
            byteArrayOf(0, 0, 0, 1, 0x68, 0xce.toByte(), 0x38, 0x80.toByte()),
        ),
    ).build()

    private val SOUND_FORMAT: Format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setSampleRate(48_000).setChannelCount(1)
        .setInitializationData(listOf(byteArrayOf(0x11, 0x88.toByte()))).build()

    fun picture(number: Long): ByteBuffer =
        ByteBuffer.wrap(ByteArray(200) { 0x55 }.also { byteArrayOf(0, 0, 0, 1, if (number % 30 == 0L) 0x65 else 0x41).copyInto(it) })

    /** 30 pictures/s at uneven times and sound, in the order of time. Doesn't close the muxer. */
    fun write(muxer: Mp4Muxer, seconds: Double) {
        val video = muxer.addTrack(0, PICTURE_FORMAT)
        val sound = muxer.addTrack(1, SOUND_FORMAT)
        val end = (seconds * 1e6).toLong()
        var pictures = 0L
        var pieces = 0L
        while (true) {
            val pictureAt = pictures * 1_000_000 / 30 + pictures * 7919 % 9000
            val soundAt = pieces * 1024 * 1_000_000 / 48_000
            if (minOf(pictureAt, soundAt) >= end) return
            if (pictureAt <= soundAt) {
                val data = picture(pictures)
                muxer.writeSampleData(video, data, BufferInfo(pictureAt, data.remaining(), if (pictures % 30 == 0L) C.BUFFER_FLAG_KEY_FRAME else 0))
                pictures++
            } else {
                muxer.writeSampleData(sound, ByteBuffer.wrap(ByteArray(60) { 1 }), BufferInfo(soundAt, 60, C.BUFFER_FLAG_KEY_FRAME))
                pieces++
            }
        }
    }
}
