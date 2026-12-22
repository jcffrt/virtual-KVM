package cc.olitec.rawkvm.relay

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.util.Log
import cc.olitec.rawkvm.relay.core.HidInterface
import cc.olitec.rawkvm.relay.core.RoutedReport
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** An opened dongle, handed back by [UsbHidSource.open]. */
class Dongle(val name: String, val vendorId: Int, val productId: Int, val interfaces: List<HidInterface>)

/** Reads the raw input reports of a USB HID dongle with the Android host API. */
class UsbHidSource(private val manager: UsbManager, private val listener: Listener) {
    interface Listener {
        /** Called on the reader thread. The array is a fresh copy. */
        fun onReport(interfaceId: Int, report: ByteArray)

        /** Called once, on the reader thread, when reading ends for any reason, after everything is released. */
        fun onClosed()
    }

    /** Everything one open device owns, replaced as a whole when another device opens. */
    private class Session(
        val connection: UsbDeviceConnection,
        val interfaces: List<UsbInterface>,
        val descriptors: List<HidInterface>,
        val streams: List<Pair<UsbRequest, ByteBuffer>>,
    )

    @Volatile private var session: Session? = null

    @Volatile private var running = false

    /** Opens the device and starts reading. Null if it cannot be opened (reason in the log). */
    fun open(device: UsbDevice): Dongle? {
        val connection = try {
            manager.openDevice(device)
        } catch (e: SecurityException) {
            Log.w(TAG, "no permission for ${hexId(device)}", e)
            return null
        }
        if (connection == null) {
            Log.w(TAG, "openDevice returned null for ${hexId(device)}")
            return null
        }
        Log.i(TAG, "opened ${hexId(device)}")

        val claimed = mutableListOf<Pair<UsbInterface, UsbEndpoint>>()
        val descriptors = mutableListOf<HidInterface>()
        var started = false
        try {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass != UsbConstants.USB_CLASS_HID || iface.alternateSetting != 0) continue
                val endpoint = interruptIn(iface)
                if (endpoint == null) {
                    Log.d(TAG, "interface ${iface.id}: no interrupt IN endpoint, skipped")
                    continue
                }
                // The force flag detaches Android's own mouse driver from the dongle.
                if (!connection.claimInterface(iface, true)) {
                    Log.w(TAG, "interface ${iface.id}: cannot claim, skipped")
                    continue
                }
                claimed += iface to endpoint
                val raw = ByteArray(DESCRIPTOR_SIZE)
                val length = connection.controlTransfer(0x81, 0x06, 0x2200, iface.id, raw, raw.size, 1000)
                if (length <= 0) {
                    Log.w(TAG, "interface ${iface.id}: report descriptor read failed ($length), skipped")
                    connection.releaseInterface(iface)
                    claimed.removeAt(claimed.lastIndex)
                    continue
                }
                Log.i(
                    TAG,
                    "interface ${iface.id}: subclass ${iface.interfaceSubclass}, " +
                        "endpoint maxPacketSize ${endpoint.maxPacketSize}, " +
                        "interval ${endpoint.interval}, descriptor $length bytes",
                )
                if (iface.interfaceSubclass == SUBCLASS_BOOT) {
                    val protocol = connection.controlTransfer(0x21, 0x0B, 1, iface.id, null, 0, 1000)
                    if (protocol < 0) Log.d(TAG, "interface ${iface.id}: SET_PROTOCOL failed ($protocol), ignored")
                }
                val idle = connection.controlTransfer(0x21, 0x0A, 0, iface.id, null, 0, 1000)
                if (idle < 0) Log.d(TAG, "interface ${iface.id}: SET_IDLE failed ($idle), ignored")
                descriptors += HidInterface(iface.id, raw.copyOf(length))
            }
            if (descriptors.isEmpty()) {
                Log.w(TAG, "no usable HID interface on ${hexId(device)}")
                return null
            }
            val streams = claimed.map { (iface, endpoint) ->
                val request = UsbRequest()
                request.initialize(connection, endpoint)
                request.setClientData(iface.id)
                // Exactly one packet: a larger buffer would hold back a report that fills a packet.
                request to ByteBuffer.allocateDirect(endpoint.maxPacketSize)
            }
            val opened = Session(connection, claimed.map { it.first }, descriptors, streams)
            session = opened
            running = true
            thread(name = READER_THREAD, isDaemon = true) { readLoop(opened) }
            started = true
            return Dongle(deviceName(device), device.vendorId, device.productId, descriptors)
        } catch (e: Exception) {
            Log.w(TAG, "opening ${hexId(device)} failed", e)
            return null
        } finally {
            // Anything not handed over to a reader is given back here.
            if (!started) {
                for ((iface, _) in claimed) {
                    try {
                        connection.releaseInterface(iface)
                    } catch (e: Exception) {
                        Log.w(TAG, "release of interface ${iface.id} failed: $e")
                    }
                }
                try {
                    connection.close()
                } catch (e: Exception) {
                    Log.w(TAG, "connection close failed: $e")
                }
            }
        }
    }

    /** Sends an output report (LEDs). Best effort. */
    fun writeOutput(report: RoutedReport) {
        val current = session ?: return
        val descriptor = current.descriptors.firstOrNull { it.id == report.interfaceId } ?: return
        val bytes = report.report
        if (bytes.isEmpty()) return
        val reportId = if (descriptor.usesReportIds) bytes[0].toInt() and 0xFF else 0
        try {
            val result = current.connection.controlTransfer(
                0x21, 0x09, 0x0200 or reportId, report.interfaceId, bytes, bytes.size, 200,
            )
            if (result <= 0) Log.w(TAG, "SET_REPORT for interface ${report.interfaceId} failed: $result")
        } catch (e: Exception) {
            Log.w(TAG, "SET_REPORT for interface ${report.interfaceId} failed: $e")
        }
    }

    /** Asks the reader to stop; returns at once. */
    fun close() {
        running = false
    }

    private fun readLoop(current: Session) {
        val connection = current.connection
        try {
            for ((request, buffer) in current.streams) {
                if (!request.queue(buffer)) {
                    Log.w(TAG, "cannot queue the first request of interface ${request.clientData}")
                    return
                }
            }
            // Ends on close(), and also when a newer session has replaced this one.
            while (running && session === current) {
                val done = try {
                    connection.requestWait(REQUEST_WAIT_MS)
                } catch (_: TimeoutException) {
                    continue
                }
                if (done == null) break
                val id = done.clientData as? Int ?: continue
                val (request, buffer) = current.streams.firstOrNull { it.first === done } ?: continue
                buffer.flip()
                val report = ByteArray(buffer.remaining())
                buffer.get(report)
                // queue() reads up to the limit: without this the next request asks for 0 bytes.
                buffer.clear()
                if (!request.queue(buffer)) {
                    Log.w(TAG, "cannot queue the next request of interface $id")
                    break
                }
                if (report.isNotEmpty()) listener.onReport(id, report)
            }
        } catch (e: Exception) {
            Log.w(TAG, "reading ended unexpectedly", e)
        } finally {
            Log.i(TAG, "reading ended")
            for ((request, _) in current.streams) {
                try {
                    request.cancel()
                } catch (e: Exception) {
                    Log.w(TAG, "request cancel failed: $e")
                }
                try {
                    request.close()
                } catch (e: Exception) {
                    Log.w(TAG, "request close failed: $e")
                }
            }
            for (iface in current.interfaces) {
                try {
                    connection.releaseInterface(iface)
                } catch (e: Exception) {
                    Log.w(TAG, "release of interface ${iface.id} failed: $e")
                }
            }
            try {
                connection.close()
            } catch (e: Exception) {
                Log.w(TAG, "connection close failed: $e")
            }
            // A session that is ending must never clear a newer session that replaced it.
            if (session === current) {
                session = null
                running = false
            }
            listener.onClosed()
        }
    }

    companion object {
        fun isHid(device: UsbDevice): Boolean =
            (0 until device.interfaceCount)
                .any { device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_HID }
    }
}

private const val TAG = "RawKvmUsb"
private const val DESCRIPTOR_SIZE = 4096
private const val REQUEST_WAIT_MS = 500L
private const val SUBCLASS_BOOT = 1
private const val READER_THREAD = "usb-hid"

private fun hexId(device: UsbDevice): String = "${hex(device.vendorId)}:${hex(device.productId)}"

private fun hex(value: Int): String = String.format(Locale.US, "%04x", value)

private fun deviceName(device: UsbDevice): String {
    val manufacturer = device.manufacturerName?.trim().orEmpty()
    val product = device.productName?.trim().orEmpty()
    return when {
        manufacturer.isEmpty() && product.isEmpty() -> "USB HID ${hexId(device)}"
        manufacturer.isEmpty() -> product
        product.isEmpty() -> manufacturer
        product.startsWith(manufacturer, ignoreCase = true) -> product
        else -> "$manufacturer $product"
    }
}

private fun interruptIn(iface: UsbInterface): UsbEndpoint? {
    for (i in 0 until iface.endpointCount) {
        val endpoint = iface.getEndpoint(i)
        if (endpoint.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
            endpoint.direction == UsbConstants.USB_DIR_IN
        ) {
            return endpoint
        }
    }
    return null
}