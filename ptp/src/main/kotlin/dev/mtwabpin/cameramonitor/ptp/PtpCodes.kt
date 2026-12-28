package dev.mtwabpin.cameramonitor.ptp

object ContainerType {
    const val COMMAND = 1
    const val DATA = 2
    const val RESPONSE = 3
    const val EVENT = 4
}

object Operation {
    const val GET_DEVICE_INFO = 0x1001
    const val OPEN_SESSION = 0x1002
    const val CLOSE_SESSION = 0x1003
    const val GET_OBJECT_INFO = 0x1008
    const val GET_OBJECT = 0x1009

    /** Parameter 1, 2 and 3: the three steps of the start. */
    const val SONY_CONNECT = 0x9201

    /** Parameter 0xc8: which Sony commands and properties the camera has. */
    const val SONY_EXTENSION_INFO = 0x9202
    const val SONY_ALL_PROPERTIES = 0x9209
}

object Response {
    const val OK = 0x2001
    const val SESSION_NOT_OPEN = 0x2003
    const val OPERATION_NOT_SUPPORTED = 0x2005

    /** Asked for the live picture before the camera had a new one. */
    const val ACCESS_DENIED = 0x200f
    const val SESSION_ALREADY_OPEN = 0x201e
}

/** The object handle that holds the newest live picture. */
const val LIVE_PICTURE_HANDLE = 0xffffc002L

/**
 * The object handle that holds the photo the camera wants to hand over. Asking for it while there is none can crash the camera, so only
 * [SonyCamera] uses it, and only after the camera has said that a photo is ready.
 */
const val PHOTO_HANDLE = 0xffffc001L

object Property {
    /** How many files wait in the camera's memory. The highest bit is set when they can be fetched. */
    const val PHOTOS_IN_MEMORY = 0xd215

    /** Where the camera puts photos: 1 only to the computer, 17 to the computer and the card. The a6600 has no other choice. */
    const val SAVE_DESTINATION = 0xd222
}

object PhotoFormat {
    const val JPEG = 0x3801
    const val SONY_RAW = 0xb101
}

/** One line for the log that the owner can share. Never a serial number, never picture data. */
fun interface EventLog {
    fun line(text: String)
}
