package dev.mtwabpin.cameramonitor.record

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import dev.mtwabpin.cameramonitor.ptp.EventLog
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * The muxer with the settings of the recorder. Without sample batching (the default) it writes every sample at once and the index (moov)
 * again after each second of samples, at the start of the file. That only goes on while the index fits into the room reserved there; after
 * that Mp4Writer puts it at the end and renews it only when the file has grown by a fifth, so a killed app could lose minutes. The
 * library reserves 400 kB, which is 6 minutes at 30 pictures/s with sound; [RoomyOutput] makes that [INDEX_ROOM], about an hour.
 */
@OptIn(UnstableApi::class)
internal fun openMuxer(file: FileOutputStream, room: Int = INDEX_ROOM): Mp4Muxer = Mp4Muxer.Builder(RoomyOutput(file, room)).build()

/** About 1.2 kB of index per second: 20 bytes for a picture, 12 for each of the 47 pieces of sound. */
internal const val INDEX_ROOM = 4 shl 20

/** Passes everything on to [file], but turns the first "free" box, which is where the index will be, into one of [room] bytes. */
@OptIn(UnstableApi::class)
private class RoomyOutput(private val file: FileOutputStream, private val room: Int) : SeekableMuxerOutput {
    private val channel = file.channel
    private var roomEnd = -1L

    override fun write(source: ByteBuffer): Int {
        val size = source.remaining()
        val start = channel.position()
        val isFree = size >= 8 && source.getInt(source.position()) == size && source.getInt(source.position() + 4) == FREE
        when {
            isFree && roomEnd < 0 -> {
                writeAll(freeHeader(room))
                // Really written, not a hole: the index must still fit when the storage is full.
                val zeros = ByteArray(64 * 1024)
                var left = room - 8
                while (left > 0) left -= minOf(left, zeros.size).also { writeAll(ByteBuffer.wrap(zeros, 0, it)) }
                roomEnd = start + room
            }

            // What is left of the room comes with every index; its zeros needn't be written each second.
            isFree && start + size == roomEnd -> {
                writeAll(freeHeader(size))
                channel.position(roomEnd)
            }

            else -> writeAll(source)
        }
        source.position(source.limit())
        return size
    }

    private fun freeHeader(size: Int) = ByteBuffer.allocate(8).putInt(size).putInt(FREE).apply { flip() }

    private fun writeAll(source: ByteBuffer) {
        while (source.hasRemaining()) channel.write(source)
    }

    override fun getPosition() = channel.position()
    override fun setPosition(position: Long) { channel.position(position) }
    override fun getSize() = channel.size()
    override fun truncate(size: Long) { channel.truncate(size) }
    override fun isOpen() = channel.isOpen
    override fun close() = file.close()

    private companion object {
        const val FREE = 0x66726565
    }
}

/**
 * A file whose writer was stopped in the middle has samples after the end that its mdat box names. Makes the box reach to the end of the
 * file, so that no reader takes them for boxes. Does nothing when the index isn't at the start.
 */
internal fun mendMdat(file: ParcelFileDescriptor) {
    val input = FileInputStream(file.fileDescriptor).channel
    val fileSize = input.size()
    val header = ByteBuffer.allocate(16)
    var sawIndex = false
    var at = 0L
    while (at + 16 <= fileSize) {
        header.clear()
        if (input.read(header, at) < 16) return
        val short = header.getInt(0).toLong() and 0xffffffffL
        val size = if (short == 1L) header.getLong(8) else short
        when (header.getInt(4)) {
            0x6d6f6f76 -> sawIndex = true // moov
            0x6d646174 -> { // mdat
                if (!sawIndex || short != 1L || at + size >= fileSize) return
                header.putLong(8, fileSize - at)
                header.position(8)
                FileOutputStream(file.fileDescriptor).channel.write(header, at + 8)
                return
            }
        }
        if (size < 8) return
        at += size
    }
}

internal fun isNoSpace(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
    (it is ErrnoException && (it.errno == OsConstants.ENOSPC || it.errno == OsConstants.EDQUOT)) ||
        (it is IOException && (it.message?.contains("ENOSPC") == true || it.message?.contains("No space left") == true))
}

/** What can still be written to the storage of this file. */
internal fun ParcelFileDescriptor.spaceLeft(): Long = Os.fstatvfs(fileDescriptor).let { it.f_bavail * it.f_frsize }

/**
 * Writes the encoders' samples to an MP4 on its own thread, so that slow storage doesn't hold up the encoders and with them the live picture.
 * [onFailure] comes at most once and from that thread; the caller then ends the recording with [finish] as usual.
 */
@OptIn(UnstableApi::class)
internal class Mp4File(private val file: ParcelFileDescriptor, private val log: EventLog, private val onFailure: (RecordingProblem) -> Unit) {
    enum class Track { PICTURE, SOUND }

    private sealed interface Item
    private class NewTrack(val track: Track, val format: Format) : Item
    private class Sample(val track: Track, val bytes: ByteArray, val micros: Long, val isKey: Boolean) : Item
    private class End(val micros: Long) : Item

    private val queue = LinkedBlockingQueue<Item>()
    private val waitingBytes = AtomicLong()

    /** Samples in the file. */
    @Volatile var pictures = 0L
        private set
    @Volatile var soundPieces = 0L
        private set

    /** The muxer couldn't go on; the file has what the last index names, if there was one. */
    @Volatile var isBroken = false
        private set
    private var failed = false
    private val ids = IntArray(Track.entries.size) { -1 }
    private val writer = Thread(::run, "Recording file").apply { start() }

    fun addTrack(track: Track, format: Format) {
        queue.add(NewTrack(track, format))
    }

    /** Copies [data]. Only waits when the storage is far behind. */
    fun write(track: Track, data: ByteBuffer, micros: Long, isKey: Boolean) {
        val bytes = ByteArray(data.remaining()).also { data.get(it) }
        while (waitingBytes.get() > MAX_WAITING && !isBroken) Thread.sleep(5)
        waitingBytes.addAndGet(bytes.size.toLong())
        queue.add(Sample(track, bytes, micros, isKey))
    }

    /** The last picture is shown until [endMicros]. False when the storage didn't get ready in time. */
    fun finish(endMicros: Long, timeoutMillis: Long): Boolean {
        queue.add(End(endMicros))
        writer.join(timeoutMillis)
        return !writer.isAlive
    }

    private fun run() {
        val stream = FileOutputStream(file.fileDescriptor)
        val muxer = openMuxer(stream)
        var spaceCheckedAt = 0L
        while (true) {
            val item = queue.take()
            try {
                when (item) {
                    is NewTrack -> if (!isBroken && ids[item.track.ordinal] < 0) { // an encoder may name its format again
                        ids[item.track.ordinal] = muxer.addTrack(item.track.ordinal, item.format)
                    }
                    is Sample -> {
                        waitingBytes.addAndGet(-item.bytes.size.toLong())
                        if (isBroken) continue
                        write(muxer, item)
                        if (item.micros - spaceCheckedAt > 2_000_000) {
                            spaceCheckedAt = item.micros
                            // Stop while there is room to end the file properly.
                            if (file.spaceLeft() < MIN_SPACE) fail(RecordingProblem.NO_SPACE, "the storage is full")
                        }
                    }

                    is End -> {
                        // After a failure the muxer's lists don't fit the file any more; the last index in the file does.
                        if (!isBroken && pictures > 0) {
                            muxer.writeSampleData(
                                ids[Track.PICTURE.ordinal], ByteBuffer.allocate(0), BufferInfo(item.micros, 0, C.BUFFER_FLAG_END_OF_STREAM),
                            )
                            muxer.close()
                        }
                        return
                    }
                }
            } catch (e: Exception) { // MuxerException, IOException, ErrnoException and the muxer's own checks
                isBroken = true
                fail(if (isNoSpace(e)) RecordingProblem.NO_SPACE else RecordingProblem.WRITE_FAILED, "writing: $e, ${e.cause}")
                if (item is End) return
            }
        }
    }

    private fun write(muxer: Mp4Muxer, sample: Sample) {
        val id = ids[sample.track.ordinal]
        // Every picture before the first key frame would be dropped by the muxer without a word.
        if (id < 0 || (sample.track == Track.PICTURE && pictures == 0L && !sample.isKey)) return
        val flags = if (sample.isKey) C.BUFFER_FLAG_KEY_FRAME else 0
        muxer.writeSampleData(id, ByteBuffer.wrap(sample.bytes), BufferInfo(sample.micros, sample.bytes.size, flags))
        if (sample.track == Track.PICTURE) pictures++ else soundPieces++
    }

    private fun fail(problem: RecordingProblem, text: String) {
        if (failed) return
        failed = true
        log.line("recording: $text")
        onFailure(problem)
    }

    private companion object {
        const val MAX_WAITING = 32L shl 20
        const val MIN_SPACE = 32L shl 20
    }
}
