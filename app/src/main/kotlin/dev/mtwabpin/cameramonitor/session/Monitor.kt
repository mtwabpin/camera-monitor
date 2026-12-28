package dev.mtwabpin.cameramonitor.session

import android.content.Context
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import dev.mtwabpin.cameramonitor.log.AppLog
import dev.mtwabpin.cameramonitor.photo.PhotoInbox
import dev.mtwabpin.cameramonitor.picture.LivePicture
import dev.mtwabpin.cameramonitor.ptp.CameraException
import dev.mtwabpin.cameramonitor.ptp.FrameMailbox
import dev.mtwabpin.cameramonitor.ptp.LivePictureLoop
import dev.mtwabpin.cameramonitor.ptp.PhotoCollector
import dev.mtwabpin.cameramonitor.ptp.PhotoState
import dev.mtwabpin.cameramonitor.ptp.PhotoTries
import dev.mtwabpin.cameramonitor.ptp.Property
import dev.mtwabpin.cameramonitor.ptp.PtpTransport
import dev.mtwabpin.cameramonitor.ptp.SonyCamera
import dev.mtwabpin.cameramonitor.ptp.TransportDisconnected
import dev.mtwabpin.cameramonitor.ptp.TransportException
import dev.mtwabpin.cameramonitor.record.Recorder
import dev.mtwabpin.cameramonitor.record.RecordingOptions
import dev.mtwabpin.cameramonitor.simulator.Fault
import dev.mtwabpin.cameramonitor.simulator.PhotoMemory
import dev.mtwabpin.cameramonitor.simulator.SimulatedCamera
import dev.mtwabpin.cameramonitor.simulator.SimulatedMode
import dev.mtwabpin.cameramonitor.usb.CameraInUse
import dev.mtwabpin.cameramonitor.usb.CameraMode
import dev.mtwabpin.cameramonitor.usb.UsbCameras
import dev.mtwabpin.cameramonitor.usb.UsbTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import kotlin.concurrent.thread

/** Where the connection stands, in terms of what the owner sees and can do. */
sealed interface Connection {
    data object NoUsbHost : Connection
    data object NoCamera : Connection
    data object Charging : Connection
    data object FilesMode : Connection
    data object AskingAccess : Connection
    data object AccessRefused : Connection
    data object Connecting : Connection
    data object Live : Connection

    /** The camera takes no commands or gives no answers; the app keeps trying. */
    data object NoAnswer : Connection
    data object InUse : Connection

    /** The camera answers, but refuses the start. */
    data class Refused(val response: Int) : Connection
}

data class Simulation(val mode: SimulatedMode, val fault: Fault, val onlyToComputer: Boolean = false)

/**
 * Holds the app together: looks for the camera while the app is visible, runs the connection on its own thread, and ends a recording cleanly
 * when the connection or the app goes away. Functions belong on the main thread.
 */
class Monitor(context: Context, private val log: AppLog, val settings: SettingsStore) : UsbCameras.Listener {
    private val main = Handler(Looper.getMainLooper())
    private val mailbox = FrameMailbox()
    val picture = LivePicture(mailbox, log)
    val recorder = Recorder(context, picture, log)
    val photos = PhotoInbox(context, log) { settings.settings.value.savePhotos }
    private val usb = UsbCameras(context, log, this)

    private val mutableConnection = MutableStateFlow<Connection>(Connection.NoCamera)
    val connection: StateFlow<Connection> = mutableConnection
    private val mutableSimulation = MutableStateFlow<Simulation?>(null)

    /** Null while the app works with real cameras. */
    val simulation: StateFlow<Simulation?> = mutableSimulation

    private val mutableOnlyToComputer = MutableStateFlow(false)

    /** The camera doesn't write photos to its card, and the owner hasn't closed the caution about it during this connection. */
    val onlyToComputer: StateFlow<Boolean> = mutableOnlyToComputer

    private var visible = false
    private var link: Link? = null

    /** The last connection that was told to end. It may still be fetching a photo, and only one can use the camera. */
    private var ending: Link? = null
    private var usbDevice: UsbDevice? = null
    private var askedFor: String? = null
    @Volatile private var simulated: SimulatedCamera? = null

    /** Outlives the simulated cable: a photo taken while it is out waits until it is in again. */
    private var simulatedPhotos = PhotoMemory()

    /** For the shared log: how the phone keeps up, next to the lines of the USB side. */
    private val logPicture = object : Runnable {
        private var skippedBefore = 0L

        override fun run() {
            val now = picture.stats.value
            log.line("screen: %dx%d, %.1f/s, %d skipped, %d broken, %.0f ms from the cable to the screen".format(
                Locale.ROOT, now.width, now.height, now.picturesPerSecond, now.skipped - skippedBefore, now.broken, now.drawMillis))
            skippedBefore = now.skipped
            main.postDelayed(this, 10_000)
        }
    }

    init {
        thread(name = "recover", priority = Thread.MIN_PRIORITY) { recorder.recoverUnfinished() }
    }

    /** The app is on the screen. */
    fun onVisible() {
        if (visible) return
        visible = true
        log.line("app visible")
        photos.bringIn()
        usb.register()
        simulation.value?.let { startSimulated(it.mode) } ?: look()
    }

    /** The app is off the screen: end the recording, let go of the camera. A photo that is on its way still arrives. */
    fun onHidden() {
        if (!visible) return
        visible = false
        log.line("app hidden")
        usb.unregister()
        disconnect()
        mutableConnection.value = Connection.NoCamera
    }

    /** Looks at the USB port and goes on from what is there. */
    fun look() {
        if (!visible || simulation.value != null) return
        if (!usb.supported) { mutableConnection.value = Connection.NoUsbHost; return }
        val (device, mode) = usb.find() ?: run { disconnect(); mutableConnection.value = Connection.NoCamera; return }
        if (link != null && device.deviceName == usbDevice?.deviceName) return
        disconnect()
        when {
            mode == CameraMode.CHARGING -> mutableConnection.value = Connection.Charging
            mode == CameraMode.FILES -> mutableConnection.value = Connection.FilesMode
            !usb.hasAccess(device) -> {
                // Android tells about one camera in several ways; one question is enough.
                if (connection.value == Connection.AskingAccess && askedFor == device.deviceName) return
                askedFor = device.deviceName
                mutableConnection.value = Connection.AskingAccess
                usb.askForAccess(device)
            }
            else -> {
                usbDevice = device
                log.line("camera: ${UsbCameras.describe(device)}")
                connect { UsbTransport.open(checkNotNull(usb.manager), device, log) }
            }
        }
    }

    override fun onPlugged() = look()

    override fun onUnplugged(device: UsbDevice) {
        if (simulation.value == null) look()
    }

    override fun onAccess(device: UsbDevice, granted: Boolean) {
        if (granted) look()
        else if (simulation.value == null && link == null) mutableConnection.value = Connection.AccessRefused
    }

    fun simulate(mode: SimulatedMode = SimulatedMode.MOVIE_30P) {
        log.line("SIMULATED camera")
        disconnect()
        simulatedPhotos = PhotoMemory()
        startSimulated(mode)
    }

    private fun startSimulated(mode: SimulatedMode) {
        mutableSimulation.value = Simulation(mode, Fault.NONE, simulatedPhotos.destination == PhotoState.TO_COMPUTER)
        // The simulated cable stays "out" until the owner puts it back, like a real one.
        connect {
            if (simulation.value?.fault == Fault.UNPLUGGED) throw TransportDisconnected()
            if (simulated?.isConnected == true) throw CameraInUse()
            SimulatedCamera(TestPictures(), mode = simulation.value?.mode ?: mode, photos = simulatedPhotos).also {
                it.photoBytesPerSecond = 20_000_000
                it.fault = simulation.value?.fault ?: Fault.NONE
                simulated = it
            }
        }
    }

    fun changeSimulation(mode: SimulatedMode? = null, fault: Fault? = null) {
        val new = simulation.value?.let { it.copy(mode = mode ?: it.mode, fault = fault ?: it.fault) } ?: return
        log.line("simulation: ${new.mode}, ${new.fault}")
        mutableSimulation.value = new
        simulated?.let { it.mode = new.mode; it.fault = new.fault }
    }

    fun closeCaution() {
        mutableOnlyToComputer.value = false
    }

    /** Counts from the next connection, as on the real camera, which can't change this in PC Remote mode. */
    fun simulateDestination(onlyToComputer: Boolean) {
        simulatedPhotos.destination = if (onlyToComputer) PhotoState.TO_COMPUTER else PhotoState.TO_COMPUTER_AND_CARD
        log.line("simulation: d222 is ${simulatedPhotos.destination}")
        disconnect()
        startSimulated(simulation.value?.mode ?: SimulatedMode.MOVIE_30P)
    }

    /** Presses the simulated camera's shutter. */
    fun simulateShot(shot: SimulatedShot) {
        val memory = simulatedPhotos
        thread(name = "shutter") {
            val taken = memory.shoot(shot.files(), System.nanoTime() + 700_000_000)
            log.line(if (taken) "simulation: shutter, $shot" else "simulation: the camera is stuck and takes no photo")
        }
    }

    fun endSimulation() {
        disconnect()
        mutableSimulation.value = null
        simulated = null
        mutableConnection.value = Connection.NoCamera
        look()
    }

    fun startRecording(sound: Boolean) {
        if (connection.value == Connection.Live) recorder.start(RecordingOptions(sound, settings.settings.value.soundShiftMillis))
    }

    private fun connect(open: () -> PtpTransport) {
        mutableConnection.value = Connection.Connecting
        // What waits in the camera goes on with the new connection.
        ending?.hurry()
        link = Link(open, ending).also { it.start() }
        ending = null
    }

    private fun disconnect() {
        main.removeCallbacks(logPicture)
        recorder.stop()
        link?.let {
            it.end()
            ending = it
        }
        link = null
        usbDevice = null
    }

    /** One camera from plugging in to unplugging: starts it, reads pictures, and tries again when it falls silent. */
    private inner class Link(private val open: () -> PtpTransport, private var before: Link?) : Thread("camera") {
        @Volatile private var active = true
        @Volatile private var transport: PtpTransport? = null
        @Volatile private var collector: PhotoCollector? = null
        private var lastFailure = ""
        private val photoTries = PhotoTries()

        /** Ends soon, without waiting for it. Photos that are being fetched still arrive: the camera may have no other copy. */
        fun end() {
            active = false
            if (collector?.isCollecting != true) interrupt()
            closeWhenDone(waited = 0, FIRST_CLOSE_MILLIS)
        }

        /** Ends after the photo that is being fetched, if there is one. */
        fun hurry() {
            collector?.stopSoon()
            before?.hurry()
        }

        /** An answer that is already on its way arrives within milliseconds; only a silent camera keeps the thread waiting. */
        private fun closeWhenDone(waited: Long, delay: Long) {
            main.postDelayed({
                val now = waited + delay
                if (now > LONGEST_SERIES_MILLIS) collector?.stopSoon()
                if (collector?.isCollecting == true && now < LONGEST_SERIES_MILLIS + LONGEST_PHOTO_MILLIS) closeWhenDone(now, CLOSE_MILLIS)
                else transport?.close()
            }, delay)
        }

        /** Not even an interrupt ends this early: two connections would take the camera away from each other. */
        private fun waitFor(other: Thread) {
            val end = SystemClock.elapsedRealtime() + LONGEST_SERIES_MILLIS + 2 * LONGEST_PHOTO_MILLIS
            while (other.isAlive) {
                val left = end - SystemClock.elapsedRealtime()
                if (left <= 0) return log.line("the connection before this one doesn't end")
                try { other.join(left) } catch (_: InterruptedException) { }
            }
        }

        override fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            before?.let(::waitFor)
            before = null
            while (active) {
                val outcome = once()
                mailbox.clear()
                if (!active) break
                main.post {
                    if (!active) return@post
                    main.removeCallbacks(logPicture)
                    recorder.stop()
                    picture.clear()
                    mutableConnection.value = outcome
                }
                pause(if (outcome == Connection.NoCamera) 500 else 1500)
            }
            transport?.close()
        }

        /** One attempt from opening to the first failure; returns what to show. */
        private fun once(): Connection {
            var camera: SonyCamera? = null
            return try {
                val opened = open()
                transport = opened
                camera = SonyCamera(opened, log)
                camera.connect()
                val onlyToComputer = logProperties(camera) == PhotoState.TO_COMPUTER
                main.post {
                    if (!active) return@post
                    mutableOnlyToComputer.value = onlyToComputer
                    mutableConnection.value = Connection.Live
                    main.removeCallbacks(logPicture)
                    main.postDelayed(logPicture, 5_000)
                }
                lastFailure = ""
                val collector = PhotoCollector(camera, photos, log, photoTries).also { collector = it }
                LivePictureLoop(camera, mailbox, log, collector).run { active }
                uninterrupted { collector.finish(LAST_PHOTO_MILLIS) }
                Connection.NoCamera
            } catch (e: Exception) {
                report(e)
                when (e) {
                    is InterruptedException -> Connection.NoCamera
                    is CameraInUse -> Connection.InUse
                    is CameraException.Gone, is TransportDisconnected -> Connection.NoCamera
                    is CameraException.Refused -> Connection.Refused(e.response)
                    is CameraException, is TransportException, is SecurityException -> Connection.NoAnswer
                    else -> throw e
                }
            } finally {
                collector = null
                uninterrupted { camera?.close() ?: transport?.close() }
                transport = null
            }
        }

        /** A camera that refuses this can still show pictures. Returns where photos go, if the camera says so. */
        private fun logProperties(camera: SonyCamera): Int? = try {
            val values = camera.properties().associate { it.code to it.current }
            log.line("properties: ${values.size}, exposure program ${values[0x500e]?.toString(16)}, battery ${values[0xd218]} %, " +
                "movie recording ${values[0xd21d]}, live view ${values[0xd221]}, " +
                "photos waiting ${values[Property.PHOTOS_IN_MEMORY]?.toString(16)}, photos go to ${values[Property.SAVE_DESTINATION]}")
            values[Property.SAVE_DESTINATION]?.toInt()
        } catch (e: CameraException) {
            if (e is CameraException.Gone) throw e
            log.line("properties: ${e.message}")
            null
        }

        /** The same failure again and again is one line. */
        private fun report(e: Exception) {
            val text = "connection ended: ${e.message ?: e}" + (e.cause?.message?.let { " ($it)" } ?: "")
            if (active && text != lastFailure) log.line(text)
            lastFailure = text
        }

        private fun pause(millis: Long) = try { sleep(millis) } catch (_: InterruptedException) { }

        private fun uninterrupted(block: () -> Unit) {
            val was = interrupted()
            try { block() } catch (_: InterruptedException) { }
            if (was) interrupt()
        }
    }

    private companion object {
        const val FIRST_CLOSE_MILLIS = 1500L
        const val CLOSE_MILLIS = 300L

        /** After this only the photo that is being fetched still arrives. A camera that falls silent ends it earlier. */
        const val LONGEST_SERIES_MILLIS = 60_000L
        const val LONGEST_PHOTO_MILLIS = 15_000L

        /** How long to wait for a photo that the camera is still working on when the app is left. */
        const val LAST_PHOTO_MILLIS = 20_000L
    }
}
