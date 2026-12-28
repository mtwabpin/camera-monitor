package dev.mtwabpin.cameramonitor.log

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import dev.mtwabpin.cameramonitor.ptp.EventLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The log the owner can share from inside the app, because the phone's only USB port holds the camera. Survives a crash. Holds device ids,
 * response codes, rates and errors; no serial numbers and no pictures.
 */
class AppLog(private val context: Context) : EventLog {
    private val file = File(context.filesDir, "log.txt")
    private val older = File(context.filesDir, "log-older.txt")
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "log").apply { isDaemon = true } }
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)

    override fun line(text: String) {
        val now = System.currentTimeMillis()
        Log.i(TAG, text)
        writer.execute { append(now, text) }
    }

    @Synchronized
    private fun append(millis: Long, text: String) {
        runCatching {
            if (file.length() > MAX_FILE) { older.delete(); file.renameTo(older) }
            file.appendText("${time.format(Date(millis))}  $text\n")
        }
    }

    /** Puts a crash into the log before the app dies. */
    fun catchCrashes() {
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            append(System.currentTimeMillis(), "CRASH in ${thread.name}: ${Log.getStackTraceString(error).take(6000)}")
            next?.uncaughtException(thread, error)
        }
    }

    fun describeApp(): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val usbHost = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        return "Camera Monitor ${info.versionName}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} " +
            "(API ${Build.VERSION.SDK_INT}), USB host: ${if (usbHost) "yes" else "no"}"
    }

    @Synchronized
    private fun text(): String {
        val all = listOf(older, file).filter { it.exists() }.joinToString("") { it.readText() }
        return describeApp() + "\n\n" + all.takeLast(MAX_SHARED)
    }

    /** Blocks for reading the file: call it from a background thread. */
    fun shareIntent(): Intent {
        writer.submit {}.get()
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Camera Monitor log")
            .putExtra(Intent.EXTRA_TEXT, text())
        return Intent.createChooser(send, null)
    }

    private companion object {
        const val TAG = "CameraMonitor"
        const val MAX_FILE = 200_000L

        /** An intent carries at most about 1 MB for the whole process. */
        const val MAX_SHARED = 100_000
    }
}
