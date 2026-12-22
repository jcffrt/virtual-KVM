package cc.olitec.rawkvm.relay

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.util.Log
import java.util.concurrent.Executor

/**
 * Thin wrapper of [BluetoothHidDevice].
 *
 * All public methods must be called on [handler]'s thread, and every [Listener]
 * call is delivered on that same thread.
 */
// The activity requests BLUETOOTH_CONNECT; a revocation at runtime throws
// SecurityException, which each call below catches and reports as a failure.
@SuppressLint("MissingPermission")
class BtHidDevice(private val context: Context, private val handler: Handler, private val listener: Listener) {
    interface Listener {
        fun onRegistered(registered: Boolean)
        fun onConnectionChanged(device: BluetoothDevice, connected: Boolean)

        /** An output report, its report ID first. */
        fun onOutput(report: ByteArray)
        fun onUnplugged(device: BluetoothDevice)
    }

    /** Runs the stack's callbacks on the handler's thread. */
    private val executor = Executor { handler.post(it) }

    private var proxy: BluetoothHidDevice? = null
    private var proxyConnected = false
    private var proxyRequested = false
    private var registering = false
    private var registered = false
    private var stopped = false

    /** A descriptor waiting for the unregister of the previous one to finish. */
    private var pendingDescriptor: ByteArray? = null
    private var descriptor: ByteArray? = null

    /** The last payload sent per report ID, to answer GET_REPORT with it. */
    private val lastSent = mutableMapOf<Int, ByteArray>()

    /** Registers the profile with this report descriptor. */
    fun start(newDescriptor: ByteArray) {
        if (stopped) return
        if (proxy == null && !proxyRequested) {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            val started = if (adapter == null) {
                Log.w(TAG, "no Bluetooth adapter")
                false
            } else {
                try {
                    adapter.getProfileProxy(context, serviceListener, BluetoothProfile.HID_DEVICE)
                } catch (e: SecurityException) {
                    Log.w(TAG, "getProfileProxy failed", e)
                    false
                }
            }
            proxyRequested = started
            if (!started) {
                Log.w(TAG, "getProfileProxy did not start")
                post { listener.onRegistered(false) }
            }
        }
        if (registering) {
            // A registration is in flight; the stack may not accept another one.
            val current = descriptor
            if (current == null || !current.contentEquals(newDescriptor)) {
                pendingDescriptor = newDescriptor
            }
            return
        }
        if (registered) {
            val current = descriptor
            if (current != null && current.contentEquals(newDescriptor)) return
            // A new descriptor: unregister first, the callback starts the new registration.
            Log.i(TAG, "changing the descriptor, unregistering first")
            unregisterApp()
            pendingDescriptor = newDescriptor
            return
        }
        if (proxyConnected) {
            registerApp(newDescriptor)
        } else {
            pendingDescriptor = newDescriptor
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        unregisterApp()
        closeProxy()
        proxy = null
        proxyConnected = false
        proxyRequested = false
        registering = false
        registered = false
        pendingDescriptor = null
        descriptor = null
        lastSent.clear()
    }

    /** True if the device is (or is becoming) connected. */
    fun connect(address: String): Boolean {
        val bt = proxy
        val device = remoteDevice(address)
        if (bt == null || device == null || stopped) return false
        return try {
            when (bt.getConnectionState(device)) {
                BluetoothProfile.STATE_CONNECTED, BluetoothProfile.STATE_CONNECTING -> true
                else -> bt.connect(device)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "connect($address) refused", e)
            false
        }
    }

    fun disconnect(address: String) {
        val bt = proxy
        val device = remoteDevice(address)
        if (bt == null || device == null || stopped) return
        try {
            bt.disconnect(device)
        } catch (e: SecurityException) {
            Log.w(TAG, "disconnect($address) refused", e)
        }
    }

    /** report = report ID byte + payload. False if the stack refused it. */
    fun send(address: String, report: ByteArray): Boolean {
        val bt = proxy
        val device = remoteDevice(address)
        if (bt == null || device == null || stopped || report.isEmpty()) return false
        return try {
            val id = report[0].toInt() and 0xFF
            val payload = report.copyOfRange(1, report.size)
            val ok = bt.sendReport(device, id, payload)
            // The last payload per ID is what a later GET_REPORT is answered with.
            if (ok) lastSent[id] = payload
            ok
        } catch (e: SecurityException) {
            Log.w(TAG, "send($address) refused", e)
            false
        }
    }

    /** Name of a device, or "" if unknown. */
    fun nameOf(device: BluetoothDevice): String =
        try {
            device.name.orEmpty()
        } catch (e: SecurityException) {
            Log.w(TAG, "device name refused", e)
            ""
        }

    private fun unregisterApp() {
        val bt = proxy ?: return
        try {
            if (registered) bt.unregisterApp()
        } catch (e: SecurityException) {
            Log.w(TAG, "unregisterApp refused", e)
        }
    }

    private fun closeProxy() {
        val bt = proxy ?: return
        try {
            context.getSystemService(BluetoothManager::class.java)?.adapter
                ?.closeProfileProxy(BluetoothProfile.HID_DEVICE, bt)
        } catch (e: SecurityException) {
            Log.w(TAG, "closeProfileProxy refused", e)
        }
    }

    private fun remoteDevice(address: String): BluetoothDevice? =
        try {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "bad address")
            null
        }

    private fun registerApp(newDescriptor: ByteArray) {
        val bt = proxy
        if (bt == null || stopped) return
        // Remembered so that a proxy reconnect can register again with it.
        descriptor = newDescriptor
        val ok = try {
            bt.registerApp(
                BluetoothHidDeviceAppSdpSettings(
                    "RawKVM Relay", "USB HID relay", "RawKVM", BluetoothHidDevice.SUBCLASS1_COMBO, newDescriptor,
                ),
                null, null, executor, callback,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "registerApp refused", e)
            false
        }
        if (!ok) {
            // registering stays false, so a later start() with the same descriptor retries.
            Log.w(TAG, "registerApp returned false")
            post { listener.onRegistered(false) }
        } else {
            registering = true
        }
    }

    // The ServiceListener callbacks arrive on the main thread, but this state
    // belongs to the handler's thread, so their whole bodies are posted to it.
    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
            handler.post {
                if (stopped || profile != BluetoothProfile.HID_DEVICE) return@post
                proxy = service as BluetoothHidDevice
                proxyConnected = true
                Log.i(TAG, "profile proxy connected")
                // A descriptor kept from before, whether pending or the last registered one.
                if (!registered) {
                    val next = pendingDescriptor ?: descriptor
                    if (next != null) {
                        pendingDescriptor = null
                        registerApp(next)
                    }
                }
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            handler.post {
                if (stopped || profile != BluetoothProfile.HID_DEVICE) return@post
                // The stack dropped the proxy, most likely Bluetooth switched off.
                // proxyRequested stays set: the stack reconnects this listener itself.
                Log.w(TAG, "profile proxy disconnected")
                proxy = null
                proxyConnected = false
                registering = false
                if (registered) {
                    registered = false
                    listener.onRegistered(false)
                }
            }
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            if (stopped) return
            handler.post {
                if (stopped) return@post
                Log.i(TAG, "app status: registered=$registered")
                this@BtHidDevice.registering = false
                if (!registered) {
                    if (this@BtHidDevice.registered) {
                        this@BtHidDevice.registered = false
                        listener.onRegistered(false)
                    }
                    val pending = pendingDescriptor
                    if (pending != null) {
                        pendingDescriptor = null
                        registerApp(pending)
                    }
                } else {
                    this@BtHidDevice.registered = true
                    listener.onRegistered(true)
                    // A descriptor that arrived while this registration was in
                    // flight replaces it: unregister, and the callback below
                    // registers the pending one.
                    val pending = pendingDescriptor
                    if (pending != null) {
                        val current = descriptor
                        if (current == null || !current.contentEquals(pending)) {
                            Log.i(TAG, "changing the descriptor, unregistering first")
                            unregisterApp()
                        } else {
                            pendingDescriptor = null
                        }
                    }
                }
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            if (stopped) return
            // Only these two states are reported to the listener.
            if (state != BluetoothProfile.STATE_CONNECTED && state != BluetoothProfile.STATE_DISCONNECTED) return
            handler.post {
                if (stopped) return@post
                Log.i(TAG, "connection state $state")
                listener.onConnectionChanged(device, state == BluetoothProfile.STATE_CONNECTED)
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            if (stopped) return
            handler.post {
                if (stopped) return@post
                val reportId = id.toInt() and 0xFF
                if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                    val payload = lastSent[reportId]
                    if (payload != null) {
                        try {
                            proxy?.replyReport(device, BluetoothHidDevice.REPORT_TYPE_INPUT, id, payload)
                        } catch (e: SecurityException) {
                            Log.w(TAG, "replyReport refused", e)
                        }
                        return@post
                    }
                }
                val error =
                    if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID
                    else BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ
                try {
                    proxy?.reportError(device, error)
                } catch (e: SecurityException) {
                    Log.w(TAG, "reportError refused", e)
                }
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, report: ByteArray) {
            if (stopped) return
            handler.post {
                if (stopped) return@post
                // A success acknowledgement is reported with ERROR_RSP_SUCCESS.
                try {
                    proxy?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
                } catch (e: SecurityException) {
                    Log.w(TAG, "reportError refused", e)
                }
                if (type == BluetoothHidDevice.REPORT_TYPE_OUTPUT) {
                    listener.onOutput(byteArrayOf(id) + report)
                }
            }
        }

        override fun onInterruptData(device: BluetoothDevice, id: Byte, report: ByteArray) {
            if (stopped) return
            handler.post {
                if (stopped) return@post
                listener.onOutput(byteArrayOf(id) + report)
            }
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            if (stopped) return
            handler.post {
                if (stopped) return@post
                listener.onUnplugged(device)
            }
        }
    }

    /** Delivers a listener call on the handler's thread. */
    private fun post(block: () -> Unit) {
        handler.post {
            if (!stopped) block()
        }
    }

    companion object {
        private const val TAG = "RawKvmBt"
    }
}
