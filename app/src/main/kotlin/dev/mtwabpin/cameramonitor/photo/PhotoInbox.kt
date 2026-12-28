package dev.mtwabpin.cameramonitor.photo

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import dev.mtwabpin.cameramonitor.ptp.EventLog
import dev.mtwabpin.cameramonitor.ptp.PhotoFormat
import dev.mtwabpin.cameramonitor.ptp.PhotoInfo
import dev.mtwabpin.cameramonitor.ptp.PhotoStore
import dev.mtwabpin.cameramonitor.ptp.PhotoTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** A photo on its way from the camera, in bytes. */
class PhotoProgress(val received: Long, val size: Long)

/** What became of a photo. */
class PhotoNews(val kind: Kind, val isOnCard: Boolean) {
    val isGood: Boolean get() = kind == Kind.SAVED || kind == Kind.SAVED_ONLY_COPY || kind == Kind.LEFT_ON_CARD

    enum class Kind {
        SAVED,

        /** Saved against the owner's wish, because the card doesn't get it. */
        SAVED_ONLY_COPY,

        /** The owner doesn't want photos on the phone. */
        LEFT_ON_CARD,

        /** The phone's storage is full. The camera doesn't have it any more, except on its card. */
        NO_ROOM,

        /** Only a part arrived; that part is in the gallery. */
        INCOMPLETE,

        /** Nothing arrived, although the camera had begun to hand it over. */
        LOST,

        /** The gallery refused it; the app has it. */
        KEPT_IN_APP,

        /** The camera hangs, because the app can't fetch it. */
        NOT_HANDED_OVER,
    }
}

/**
 * Takes photos from the camera and puts them into the phone's gallery, Pictures/Camera Monitor. The camera forgets a photo as soon as it was
 * read, so as little as possible may go wrong here: the room is reserved before, the photo goes into the app's own folder first, where nothing
 * else can interfere, and leaves it only when the gallery has a complete copy. What is left there after a problem is brought in at the next
 * start.
 *
 * Without [isWanted] photos are dropped, but only when the camera's card gets them, too.
 */
class PhotoInbox(context: Context, private val log: EventLog, private val isWanted: () -> Boolean) : PhotoStore {
    private val resolver = context.contentResolver
    private val storage = context.getSystemService(StorageManager::class.java)
    private val folder = File(context.filesDir, "photos")

    /** Files that are only saved because there is no other copy. */
    private val onlyCopies = ConcurrentHashMap.newKeySet<String>()
    private val publisher = Executors.newSingleThreadExecutor { work -> Thread(work, "photos").apply { priority = Thread.MIN_PRIORITY } }

    private val mutableProgress = MutableStateFlow<PhotoProgress?>(null)
    val progress: StateFlow<PhotoProgress?> = mutableProgress
    private val mutableNews = MutableStateFlow(emptyList<PhotoNews>())

    /** What the owner hasn't seen yet, the oldest first. */
    val news: StateFlow<List<PhotoNews>> = mutableNews

    init {
        val unfinished = files().filter { it.name.endsWith(PART) }
        if (unfinished.isNotEmpty()) log.line("photo: ${unfinished.size} from an interrupted transfer")
        unfinished.forEach(::keepAsIncomplete)
        bringIn()
    }

    override fun begin(photo: PhotoInfo, isOnCard: Boolean): PhotoTarget {
        mutableProgress.value = PhotoProgress(0, photo.size)
        if (isOnCard && !isWanted()) return Dropping(photo.size, PhotoNews.Kind.LEFT_ON_CARD, isOnCard)
        return try {
            Arriving(photo.size, isOnCard, galleryName(photo))
        } catch (e: Exception) { // no room, or the storage has a problem
            log.line("photo: can't be saved: $e")
            Dropping(photo.size, PhotoNews.Kind.NO_ROOM, isOnCard)
        }
    }

    override fun notHandedOver() = tell(PhotoNews.Kind.NOT_HANDED_OVER)

    /** Only shows the progress. */
    private open inner class Dropping(private val size: Long, private val reason: PhotoNews.Kind, protected val isOnCard: Boolean) : PhotoTarget {
        protected var received = 0L
        private var shownNanos = 0L

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            received += length
            val now = System.nanoTime()
            if (now - shownNanos > 100_000_000) {
                shownNanos = now
                mutableProgress.value = PhotoProgress(received, size)
            }
        }

        override fun complete() {
            mutableProgress.value = null
            log.line("photo: dropped, $reason, ${if (isOnCard) "the card has it" else "there is no other copy"}")
            tell(reason, isOnCard)
        }

        override fun incomplete(isStillInCamera: Boolean) {
            if (isStillInCamera) mutableProgress.value = null else complete()
        }
    }

    private inner class Arriving(size: Long, isOnCard: Boolean, name: String) : Dropping(size, PhotoNews.Kind.SAVED, isOnCard) {
        private val file = File(folder, "${System.currentTimeMillis()}_$name$PART")
        private val output: FileOutputStream

        init {
            folder.mkdirs()
            // Twice, because the gallery's copy is made while this one is still there. For the only copy it is enough if this one fits, and
            // Android may clear caches for it.
            val needed = size * 2 + SPARE
            val free = folder.usableSpace
            if (isOnCard && free < needed) throw IOException("${free / MB} MB free, ${needed / MB} MB needed")
            output = FileOutputStream(file)
            try {
                storage.allocateBytes(output.fd, size)
            } catch (e: Exception) {
                output.close()
                file.delete()
                throw e
            }
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            output.write(bytes, offset, length)
            super.write(bytes, offset, length)
        }

        override fun complete() = end {
            val name = file.name.removeSuffix(PART)
            if (!isOnCard && !isWanted()) onlyCopies += name
            rename(file, name)
            bringIn()
        }

        override fun incomplete(isStillInCamera: Boolean) = end {
            if (received == 0L) {
                file.delete()
                if (!isStillInCamera) tell(PhotoNews.Kind.LOST, isOnCard)
            } else {
                keepAsIncomplete(file)
                bringIn()
            }
        }

        private fun end(then: () -> Unit) {
            mutableProgress.value = null
            try {
                output.use { it.channel.truncate(received) }
            } catch (e: IOException) {
                log.line("photo: closing the file: ${e.message}")
            }
            then()
        }
    }

    private fun keepAsIncomplete(file: File) {
        val name = file.name.removeSuffix(PART)
        rename(file, name.substringBeforeLast('.') + INCOMPLETE + "." + name.substringAfterLast('.'))
    }

    private fun rename(file: File, name: String) {
        // Then it stays unfinished, and the next start finds it.
        if (!file.renameTo(File(folder, name))) log.line("photo: the file couldn't be renamed")
    }

    private fun files(): List<File> = folder.listFiles().orEmpty().sortedBy { it.name }

    /** Brings everything that has arrived into the gallery. */
    fun bringIn() = publisher.execute {
        for (file in files()) {
            if (file.name.endsWith(PART)) continue
            try {
                val started = System.nanoTime()
                publish(file)
                if (!file.delete()) log.line("photo: the app's own copy couldn't be deleted")
                log.line("photo: in the gallery after ${(System.nanoTime() - started) / 1_000_000} ms")
                tell(when {
                    INCOMPLETE in file.name -> PhotoNews.Kind.INCOMPLETE
                    onlyCopies.remove(file.name) -> PhotoNews.Kind.SAVED_ONLY_COPY
                    else -> PhotoNews.Kind.SAVED
                })
            } catch (e: Exception) { // the gallery throws many kinds
                log.line("photo: not in the gallery, the app keeps it: $e")
                tell(PhotoNews.Kind.KEPT_IN_APP)
            }
        }
    }

    private fun publish(file: File) {
        val name = file.name.substringAfter('_')
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (name.endsWith(".JPG", ignoreCase = true)) "image/jpeg" else "image/x-sony-arw")
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri: Uri = try {
            resolver.insert(images, values)
        } catch (_: IllegalStateException) {
            // It has dozens of files with this name. The time makes it a new one.
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name.substringBeforeLast('.') +
                "_" + file.name.substringBefore('_') + "." + name.substringAfterLast('.'))
            resolver.insert(images, values)
        } ?: throw IOException("the gallery gave no entry")
        try {
            val copied = (resolver.openOutputStream(uri) ?: throw IOException("the gallery gave no file")).use { output ->
                file.inputStream().use { it.copyTo(output, 256 * 1024) }
            }
            if (copied != file.length()) throw IOException("only $copied of ${file.length()} bytes")
            val shown = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            if (shown != 1) throw IOException("the gallery didn't publish it")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** Was on the screen long enough. */
    fun seen(news: PhotoNews) {
        mutableNews.update { it - news }
    }

    private fun tell(kind: PhotoNews.Kind, isOnCard: Boolean = true) {
        val new = PhotoNews(kind, isOnCard)
        mutableNews.update { old ->
            when {
                new.isGood -> old.filterNot { it.isGood } + new
                old.any { it.kind == kind && it.isOnCard == isOnCard } -> old
                else -> old + new
            }
        }
    }

    private companion object {
        const val PART = ".part"
        const val INCOMPLETE = "_incomplete"
        const val MB = 1_000_000

        /** For a recording that runs at the same time, and for the phone itself. */
        const val SPARE = 100L * MB
        val FOLDER = "${Environment.DIRECTORY_PICTURES}/Camera Monitor"

        /** The camera's own name, as far as it is a harmless one, with the ending that fits the format. */
        fun galleryName(photo: PhotoInfo): String {
            val ending = if (photo.format == PhotoFormat.JPEG) ".JPG" else ".ARW"
            val base = photo.name.substringBeforeLast('.').filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "_-" }
            return base.take(60).ifEmpty { "Photo" } + ending
        }
    }
}
