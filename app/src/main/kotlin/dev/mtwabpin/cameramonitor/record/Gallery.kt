package dev.mtwabpin.cameramonitor.record

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import dev.mtwabpin.cameramonitor.ptp.EventLog
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The app's own videos in the phone's gallery. While one is being written it is "pending": other apps don't see it. */
internal class Gallery(context: Context, private val log: EventLog) {
    private val packageName = context.packageName
    private val resolver = context.contentResolver
    private val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** What a finished file holds. */
    class Content(val durationMillis: Long, val pictures: Long, val sound: Boolean)

    fun create(): Uri {
        val name = "CameraMonitor_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        synchronized(beingWritten) {
            val uri = resolver.insert(collection, values) ?: throw IOException("the gallery gave no entry")
            beingWritten += uri
            return uri
        }
    }

    fun open(uri: Uri): ParcelFileDescriptor = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("the gallery gave no file")

    /** Shows it to everybody and returns the name it got. */
    fun publish(uri: Uri): String {
        val changed = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        if (changed != 1) throw IOException("the gallery didn't publish the video")
        done(uri)
        return resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
    }

    fun delete(uri: Uri) {
        resolver.delete(uri, null, null)
        done(uri)
    }

    /** Not written any more. */
    fun done(uri: Uri) {
        synchronized(beingWritten) { beingWritten -= uri }
    }

    /** Null when no player could show it. */
    fun contentOf(file: ParcelFileDescriptor): Content? = try {
        MediaMetadataRetriever().use { reader ->
            reader.setDataSource(file.fileDescriptor)
            val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val pictures = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0
            if (pictures == 0L) null
            else Content(duration, pictures, reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
        }
    } catch (_: RuntimeException) { // IllegalArgumentException: not a video
        null
    }

    fun recover() {
        for (uri in unfinished()) {
            try {
                var isEmpty = false
                val content = open(uri).use { file ->
                    isEmpty = file.statSize == 0L
                    if (!isEmpty) mendMdat(file)
                    contentOf(file)
                }
                if (isEmpty) {
                    delete(uri)
                    log.line("recording: removed an empty unfinished entry")
                } else if (content != null) {
                    publish(uri)
                    log.line("recording: saved an unfinished one, ${content.durationMillis} ms, ${content.pictures} pictures")
                } else { // stopped in its first second, before the first index; the system removes it after some days
                    log.line("recording: an unfinished one can't be played, left as it is")
                }
            } catch (e: Exception) { // the entry is gone, or the gallery refuses
                log.line("recording: an unfinished one: $e")
            }
        }
    }

    /** Only entries of this app, in its folder, and not one that is being written. */
    private fun unfinished(): List<Uri> = synchronized(beingWritten) {
        val selection = "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=1 AND " +
            "${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        val arguments = arrayOf(packageName, "$FOLDER/")
        val columns = arrayOf(MediaStore.MediaColumns._ID)
        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val query = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arguments)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            }
            resolver.query(collection, columns, query, null)
        } else {
            @Suppress("DEPRECATION") // the only way on Android 10
            resolver.query(MediaStore.setIncludePending(collection), columns, selection, arguments, null)
        }
        cursor?.use { rows ->
            generateSequence { if (rows.moveToNext()) ContentUris.withAppendedId(collection, rows.getLong(0)) else null }
                .filter { it !in beingWritten }.toList()
        }.orEmpty()
    }

    private companion object {
        /** Of the whole process, because [recover] must leave them alone. */
        val beingWritten = mutableSetOf<Uri>()
        val FOLDER = "${Environment.DIRECTORY_MOVIES}/Camera Monitor"
    }
}
