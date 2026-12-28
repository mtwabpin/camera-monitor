package dev.mtwabpin.cameramonitor.ptp

import java.io.IOException

/** What the camera says about the photos in its memory: [waiting] is d215, [destination] is d222 or null when the camera has no such setting. */
class PhotoState(val waiting: Int, val destination: Int?) {
    /**
     * How many files can be fetched now. 0 also for numbers that make no sense: some cameras count below zero after a mistake, and that looks
     * like "ready", too.
     */
    val ready: Int get() = if (waiting in READY + 1..READY + MOST) waiting - READY else 0

    /** The camera has a photo, but is still working on it. */
    val isComing: Boolean get() = waiting in 1..MOST

    /** The camera's card gets a copy, too. */
    val isOnCard: Boolean get() = destination == TO_COMPUTER_AND_CARD

    companion object {
        /** d222: the card gets nothing ("PC Only"). */
        const val TO_COMPUTER = 1

        /** d222: "PC+Camera". */
        const val TO_COMPUTER_AND_CARD = 17
        private const val READY = 0x8000

        /** More than the camera's memory can hold. */
        private const val MOST = 1000
    }
}

/** One file that the camera wants to hand over. [name] is the camera's own and can be empty. */
class PhotoInfo(val name: String, val format: Int, val size: Long) {
    internal companion object {
        /** From the answer to GetObjectInfo: format at 4, size at 8, and at 52 the name with its length in front. */
        fun parse(bytes: ByteArray, from: Int, length: Int): PhotoInfo {
            if (length < 53) throw CameraException.BadAnswer("$length bytes about a photo")
            val characters = minOf(bytes[from + 52].toInt() and 0xff, (length - 53) / 2)
            val name = String(CharArray(characters) { bytes.u16(from + 53 + 2 * it).toChar() }).substringBefore('\u0000')
            return PhotoInfo(name, bytes.u16(from + 4), bytes.u32(from + 8))
        }
    }
}

/** How fetching a photo ended. Complete when the camera said OK and sent as much as it had [announced]. */
class PhotoTransfer(val response: Int, val received: Long, val announced: Long) {
    val isComplete: Boolean get() = response == Response.OK && received == announced && received > 0
}

/** Where photos go. Called on the USB thread. */
interface PhotoStore {
    /**
     * Before the camera is asked for [photo]. It is fetched in any case, because the camera hangs until then, and that empties the camera's
     * memory. A store that can't or shouldn't keep it returns a target that drops it. [isOnCard]: the camera's card gets a copy, too.
     */
    fun begin(photo: PhotoInfo, isOnCard: Boolean): PhotoTarget

    /** The camera hangs with a photo that can't be fetched. Comes again every few seconds while that is so. */
    fun notHandedOver()
}

interface PhotoTarget {
    @Throws(IOException::class)
    fun write(bytes: ByteArray, offset: Int, length: Int)

    /** The whole photo was written. */
    fun complete()

    /** No more will come, and something is missing, perhaps everything. [isStillInCamera]: it will be tried again. */
    fun incomplete(isStillInCamera: Boolean)
}
