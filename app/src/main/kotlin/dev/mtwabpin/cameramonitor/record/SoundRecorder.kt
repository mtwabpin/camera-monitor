package dev.mtwabpin.cameramonitor.record

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import dev.mtwabpin.cameramonitor.ptp.EventLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * AAC from the phone's microphone, to [file], on the clock of System.nanoTime. [zeroNanos] is the time of the first picture, or null before it.
 * Whatever goes wrong here only ends the sound; [onLost] says so, once and from the thread of the sound.
 */
@OptIn(UnstableApi::class)
internal class SoundRecorder private constructor(
    private val microphone: AudioRecord,
    private val codec: MediaCodec,
    private val shiftMillis: Int,
    private val zeroNanos: () -> Long?,
    private val file: Mp4File,
    private val log: EventLog,
    private val onLost: () -> Unit,
) {
    /** One buffer from the microphone, as long as one AAC frame. */
    private class Piece(val samples: ByteArray, val nanos: Long)

    @Volatile private var endNanos = Long.MAX_VALUE
    @Volatile private var cancelled = false
    private val clock = SoundClock(RATE)

    /** Where each piece went that the encoder hasn't given back yet. It makes one frame of each, so its own times aren't needed. */
    private val positions = ArrayDeque<Long>()
    private var lastPosition = -FRAME.toLong()
    private val info = MediaCodec.BufferInfo()
    private val thread = Thread(::run, "Sound").apply { start() }

    /** The sound goes on until this time; doesn't wait. */
    fun endAt(nanos: Long) {
        endNanos = nanos
    }

    /** Waits for the rest and lets go of the microphone. */
    fun finish(timeoutMillis: Long) {
        thread.join(timeoutMillis)
        if (thread.isAlive) {
            log.line("recording: the microphone hangs")
            cancelled = true
            try {
                microphone.stop() // ends a waiting read
            } catch (_: IllegalStateException) {
            }
            thread.join(500)
        }
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var lost = false
        try {
            record()
        } catch (e: Exception) { // the encoder's IllegalStateException, or a dead microphone
            log.line("recording: sound: $e")
            lost = true
        }
        try {
            microphone.release()
            codec.release()
        } catch (e: RuntimeException) {
            log.line("recording: end of the sound: $e")
        }
        if (lost && !cancelled) onLost()
    }

    private fun record() {
        val buffer = ByteBuffer.allocateDirect(FRAME * 2).order(ByteOrder.nativeOrder())
        val timestamp = AudioTimestamp()
        val shiftNanos = shiftMillis * 1_000_000L
        // Before the first picture nobody knows where zero is. With a shift to later, sound from before it is needed.
        val early = ArrayDeque<Piece>()
        val keepEarly = 24 + maxOf(0, shiftMillis) * RATE / 1000 / FRAME
        var samplesRead = 0L
        while (!cancelled) {
            buffer.clear()
            val bytes = microphone.read(buffer, FRAME * 2, AudioRecord.READ_BLOCKING)
            if (bytes < 0) error("microphone: error $bytes")
            if (bytes < FRAME * 2) continue // only when it was stopped
            val now = System.nanoTime()
            val length = FRAME * SECOND / RATE
            var nanos = now - length
            if (microphone.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                val measured = timestamp.nanoTime + (samplesRead - timestamp.framePosition) * SECOND / RATE
                // Older than the buffer can hold: samples were lost, and the count is wrong.
                val lostNanos = now - length - measured - BUFFER_NANOS
                if (lostNanos > 0) samplesRead += lostNanos * RATE / SECOND
                if (measured < now) nanos = measured + maxOf(0, lostNanos)
            }
            samplesRead += FRAME

            early.addLast(Piece(ByteArray(FRAME * 2).also { buffer.position(0); buffer.get(it) }, nanos))
            val zero = zeroNanos()
            val end = endNanos
            if (zero == null) {
                if (end != Long.MAX_VALUE) return
                while (early.size > keepEarly) early.removeFirst()
                continue
            }
            while (true) {
                val piece = early.removeFirstOrNull() ?: break
                val inFile = piece.nanos - zero + shiftNanos
                val position = clock.place(inFile * RATE / SECOND, FRAME)
                if (position < 0) continue
                if (end != Long.MAX_VALUE && position * SECOND / RATE >= end - zero) return finishCodec()
                encode(piece, position)
            }
            // A shift to earlier needs sound from after the end; but not for ever.
            if (end != Long.MAX_VALUE && now - end > abs(shiftNanos) + SECOND) return finishCodec()
        }
    }

    private fun encode(piece: Piece, position: Long) {
        var index = codec.dequeueInputBuffer(0)
        while (index < 0) {
            drain(5_000)
            if (cancelled) return
            index = codec.dequeueInputBuffer(5_000)
        }
        codec.getInputBuffer(index)!!.apply { clear(); put(piece.samples) }
        codec.queueInputBuffer(index, 0, piece.samples.size, micros(position), 0)
        positions.addLast(position)
        drain(0)
    }

    private fun finishCodec() {
        val giveUp = System.nanoTime() + SECOND
        var index = -1
        while (index < 0) {
            index = codec.dequeueInputBuffer(5_000)
            drain(0)
            if (System.nanoTime() > giveUp) return
        }
        codec.queueInputBuffer(index, 0, 0, micros(lastPosition + FRAME), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        while (!drain(10_000)) if (System.nanoTime() > giveUp) return
    }

    /** True at the end of the stream. */
    private fun drain(timeoutMicros: Long): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, timeoutMicros)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                file.addTrack(Mp4File.Track.SOUND, MediaFormatUtil.createFormatFromMediaFormat(codec.outputFormat))
                continue
            }
            if (index < 0) return false
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val position = positions.removeFirstOrNull()
                if (position != null) { // else only what the encoder had kept back, after the end
                    val data = codec.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset + info.size) }
                    file.write(Mp4File.Track.SOUND, data, micros(position), isKey = true)
                    lastPosition = position
                }
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
        }
    }

    private fun micros(position: Long) = (position * 1_000_000 + RATE / 2) / RATE

    companion object {
        private const val SECOND = 1_000_000_000L
        private const val RATE = 48_000
        private const val FRAME = 1024
        private const val BUFFER_NANOS = SECOND

        /** Null, with a line in the log, when there is no microphone for us. */
        @SuppressLint("MissingPermission") // checked first; lint doesn't see it through the helper
        fun open(
            context: Context, shiftMillis: Int, zeroNanos: () -> Long?, file: Mp4File, log: EventLog, onLost: () -> Unit,
        ): SoundRecorder? {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                log.line("recording: no permission for the microphone")
                return null
            }
            val microphone = openMicrophone(MediaRecorder.AudioSource.CAMCORDER, log) ?: openMicrophone(MediaRecorder.AudioSource.MIC, log)
                ?: return null
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME * 2)
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                return SoundRecorder(microphone, codec, shiftMillis, zeroNanos, file, log, onLost)
            } catch (e: Exception) { // no encoder: IOException, IllegalArgumentException or IllegalStateException
                log.line("recording: sound encoder: $e")
                codec?.release()
                microphone.release()
                return null
            }
        }

        @SuppressLint("MissingPermission")
        private fun openMicrophone(source: Int, log: EventLog): AudioRecord? {
            var record: AudioRecord? = null
            try {
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
                val least = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val size = maxOf(least, (BUFFER_NANOS * RATE / SECOND * 2).toInt())
                record = AudioRecord.Builder().setAudioSource(source).setAudioFormat(format).setBufferSizeInBytes(size).build()
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "it doesn't record" }
                return record
            } catch (e: Exception) { // UnsupportedOperationException, SecurityException, IllegalStateException
                log.line("recording: microphone (source $source): $e")
                record?.release()
                return null
            }
        }
    }
}
