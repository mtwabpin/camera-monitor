package dev.mtwabpin.cameramonitor.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import dev.mtwabpin.cameramonitor.ptp.EventLog
import dev.mtwabpin.cameramonitor.ptp.PtpTransport
import dev.mtwabpin.cameramonitor.ptp.TransportDisconnected
import dev.mtwabpin.cameramonitor.ptp.TransportException
import dev.mtwabpin.cameramonitor.ptp.TransportTimeout
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Another app holds the camera's USB interface. */
class CameraInUse : TransportException("the USB interface is in use")

/** The camera's bulk endpoints through Android's USB host API. */
class UsbTransport private constructor(
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val face: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) : PtpTransport {
    /** Held during a transfer: closing the connection under a running transfer isn't safe. */
    private val busy = ReentrantLock()
    @Volatile private var closing = false
    private var closed = false

    override fun write(data: ByteArray, length: Int, timeoutMillis: Int) {
        val sent = transfer(output, data, 0, length, timeoutMillis)
        if (sent != length) throw TransportException("sent $sent of $length bytes")
    }

    /** At most 16 KB per call: the kernel needs one piece of memory of this size, and large pieces can be missing on a phone. */
    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int =
        transfer(input, buffer, offset, minOf(length, MAX_TRANSFER), timeoutMillis)

    private fun transfer(endpoint: UsbEndpoint, buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
        val started = SystemClock.elapsedRealtime()
        val count = busy.withLock {
            if (closing) { closeNow(); throw TransportDisconnected("closed") }
            connection.bulkTransfer(endpoint, buffer, offset, length, timeoutMillis)
        }
        if (closing) { busy.withLock { closeNow() }; throw TransportDisconnected("closed") }
        if (count >= 0) return count
        // Android says only -1. Find out what it was: time over, cable out, or an error on the wire.
        val waited = SystemClock.elapsedRealtime() - started
        if (!attached()) throw TransportDisconnected()
        if (waited >= timeoutMillis * 9L / 10) throw TransportTimeout("nothing in $waited ms")
        repeat(10) {
            SystemClock.sleep(30)
            if (closing || !attached()) throw TransportDisconnected()
        }
        throw TransportException("transfer failed after $waited ms")
    }

    private fun attached() = manager.deviceList.containsKey(device.deviceName)

    override fun clearHalt() {
        for (endpoint in listOf(input, output)) busy.withLock {
            // Standard request CLEAR_FEATURE(ENDPOINT_HALT) to the endpoint.
            if (!closing) connection.controlTransfer(0x02, 0x01, 0, endpoint.address, null, 0, 500)
        }
    }

    /** From another thread it doesn't wait for a running transfer; the transferring thread closes then. */
    override fun close() {
        closing = true
        if (busy.tryLock()) try { closeNow() } finally { busy.unlock() }
    }

    private fun closeNow() {
        if (closed) return
        closed = true
        connection.releaseInterface(face)
        connection.close()
    }

    companion object {
        private const val MAX_TRANSFER = 16 * 1024

        /** Needs the owner's permission for the device. */
        @Throws(TransportException::class)
        fun open(manager: UsbManager, device: UsbDevice, log: EventLog): UsbTransport {
            val face = (0 until device.interfaceCount).map(device::getInterface)
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE && it.bulk(UsbConstants.USB_DIR_IN) != null }
                ?: throw TransportException("no still image interface")
            val input = face.bulk(UsbConstants.USB_DIR_IN)
            val output = face.bulk(UsbConstants.USB_DIR_OUT)
            if (input == null || output == null) throw TransportException("no bulk endpoints")
            val connection = try {
                manager.openDevice(device)
            } catch (e: IllegalArgumentException) {
                // Android says it this way when the device is gone by now.
                throw TransportDisconnected("no such device", e)
            } ?: throw TransportException("Android didn't open the device")
            if (!connection.claimInterface(face, true)) {
                connection.close()
                throw CameraInUse()
            }
            log.line("USB open, interface ${face.id}, in %02x (%d), out %02x (%d)".format(
                input.address, input.maxPacketSize, output.address, output.maxPacketSize))
            return UsbTransport(manager, device, connection, face, input, output)
        }

        private fun UsbInterface.bulk(direction: Int): UsbEndpoint? = (0 until endpointCount).map(::getEndpoint)
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction }
    }
}
