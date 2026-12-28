package dev.mtwabpin.cameramonitor.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import dev.mtwabpin.cameramonitor.ptp.EventLog

/** What a plugged-in Sony device can do for us, judged by its USB ids. */
enum class CameraMode {
    /** Can be connected, or at least looks like it. */
    PC_REMOTE,
    CHARGING,
    FILES,
}

/** Finds Sony cameras on the phone's USB port, asks for access and tells when one comes or goes. */
class UsbCameras(private val context: Context, private val log: EventLog, private val listener: Listener) {
    interface Listener {
        fun onPlugged()
        fun onUnplugged(device: UsbDevice)
        fun onAccess(device: UsbDevice, granted: Boolean)
    }

    val manager: UsbManager? = context.getSystemService(UsbManager::class.java)
    val supported = manager != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.device() ?: return
            if (device.vendorId != SONY) return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> { log.line("plugged in: ${describe(device)}"); listener.onPlugged() }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> { log.line("unplugged: ${ids(device)}"); listener.onUnplugged(device) }
                ACTION_ACCESS -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log.line("USB access ${if (granted) "allowed" else "refused"}")
                    listener.onAccess(device, granted)
                }
            }
        }
    }

    fun register() {
        val filter = IntentFilter(ACTION_ACCESS).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, filter)
    }

    fun unregister() = context.unregisterReceiver(receiver)

    /** The plugged-in camera, if there is one; one that can be connected comes first. */
    fun find(): Pair<UsbDevice, CameraMode>? = manager?.deviceList?.values.orEmpty()
        .mapNotNull { device -> modeOf(device)?.let { device to it } }
        .minByOrNull { it.second.ordinal }

    fun hasAccess(device: UsbDevice) = manager?.hasPermission(device) == true

    fun askForAccess(device: UsbDevice) {
        log.line("asking for USB access")
        // Android writes the answer into the intent, so it has to be mutable, and then it must name our package.
        val answer = PendingIntent.getBroadcast(context, 0, Intent(ACTION_ACCESS).setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        manager?.requestPermission(device, answer)
    }

    companion object {
        private const val ACTION_ACCESS = "dev.mtwabpin.cameramonitor.USB_ACCESS"
        private const val SONY = 0x054c
        private const val A6600_FILES = 0x0d0f
        private const val CHARGER = 0x0994

        private fun modeOf(device: UsbDevice): CameraMode? {
            if (device.vendorId != SONY) return null
            val classes = (0 until device.interfaceCount).map { device.getInterface(it).interfaceClass }
            return when {
                device.productId == CHARGER -> CameraMode.CHARGING
                device.productId == A6600_FILES -> CameraMode.FILES
                UsbConstants.USB_CLASS_STILL_IMAGE in classes -> CameraMode.PC_REMOTE
                UsbConstants.USB_CLASS_MASS_STORAGE in classes -> CameraMode.FILES
                else -> null
            }
        }

        fun ids(device: UsbDevice) = "%04x:%04x".format(device.vendorId, device.productId)

        /** Ids and classes; the serial number stays out. */
        fun describe(device: UsbDevice): String {
            val faces = (0 until device.interfaceCount).map(device::getInterface)
                .joinToString { "%d/%d/%d with %d endpoints".format(it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol, it.endpointCount) }
            return "${ids(device)} \"${device.productName}\" USB ${device.version}, interfaces: $faces"
        }

        private fun Intent.device(): UsbDevice? =
            if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            else @Suppress("DEPRECATION") getParcelableExtra(UsbManager.EXTRA_DEVICE)
    }
}
