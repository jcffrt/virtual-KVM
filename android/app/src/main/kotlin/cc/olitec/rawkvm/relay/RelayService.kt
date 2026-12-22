package cc.olitec.rawkvm.relay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import cc.olitec.rawkvm.relay.core.HostTracker
import cc.olitec.rawkvm.relay.core.MergeException
import cc.olitec.rawkvm.relay.core.MergedDescriptor
import cc.olitec.rawkvm.relay.core.SavedHost
import java.util.Locale

/** Immutable snapshot for the screen. */
data class RelayStatus(
    val dongle: String? = null, // name and vid:pid in hex
    val interfaces: Int = 0,
    val problem: String? = null, // last error, in Spanish, for the user
    val registered: Boolean = false, // the Bluetooth profile is registered
    val computer: String? = null,
    val connected: Boolean = false,
    val pairing: Boolean = false,
    val repairNeeded: Boolean = false,
    val stopping: Boolean = false, // ACTION_STOP was received; the activity should close itself
    val reportsIn: Int = 0, // per second, over the last second
    val reportsSent: Int = 0, // per second
    val sendFailures: Long = 0, // total
)

/**
 * Started and bound foreground service (type connectedDevice) that joins the USB
 * dongle with the Bluetooth HID profile. All its state is touched only on the
 * "relay" thread; the three public entry points post to it.
 */
class RelayService : Service() {
    @Volatile private var currentStatus = RelayStatus()
    val status: RelayStatus get() = currentStatus

    private lateinit var handlerThread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var prefs: SharedPreferences
    private lateinit var usbManager: UsbManager
    private lateinit var hostTracker: HostTracker
    private lateinit var bt: BtHidDevice

    /** Set on the main thread by ACTION_STOP, read on the relay thread. */
    @Volatile private var stopRequested = false

    // Everything below is relay-thread state, except the @Volatile flags that
    // other threads also touch.
    @Volatile private var stopped = false
    private var source: UsbHidSource? = null
    private var currentUsbDevice: UsbDevice? = null
    private var merged: MergedDescriptor? = null
    private var pendingDevice: UsbDevice? = null
    private var dongleLabel: String? = null
    private var interfaceCount = 0
    private var problem: String? = null
    private var registeredFlag = false
    // Bookkeeping for retryRegistration below.
    private var notRegisteredSince = 0L
    private var lastRegisterAttempt = 0L
    private var registerProblemShown = false
    private var inWindow = 0
    private var outWindow = 0
    private var inPerSec = 0
    private var outPerSec = 0
    private var failures = 0L

    /** Report IDs already sent in this dongle session, with the payload length. */
    private val sentIds = mutableMapOf<Int, Int>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var notifTextShown: String? = null

    /** True after the first startForeground; the notification must not be posted before that. */
    @Volatile private var foregroundStarted = false

    /** Written on the relay thread, read by the main thread for the notification. */
    @Volatile private var notifTextCache: String? = null

    inner class LocalBinder : Binder() {
        val service: RelayService get() = this@RelayService
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        handlerThread = HandlerThread("relay").also { it.start() }
        handler = Handler(handlerThread.looper)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        usbManager = getSystemService(UsbManager::class.java)
        val address = prefs.getString(KEY_ADDRESS, null)
        val name = prefs.getString(KEY_NAME, null)
        val descriptor = prefs.getLong(KEY_DESCRIPTOR, 0L)
        val saved = if (address != null) SavedHost(address, name.orEmpty(), descriptor) else null
        hostTracker = HostTracker(saved)
        bt = BtHidDevice(this, handler, btListener)
        createNotificationChannel()
        registerReceivers()
        handler.post { refreshStatus() }
        handler.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRequested = true
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        stopRequested = false
        startForeground(
            NOTIF_ID,
            buildNotification(notifTextCache ?: getString(R.string.relay_notif_waiting)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        foregroundStarted = true
        return START_NOT_STICKY
    }

    /** May be called from any thread. */
    fun openDongle(device: UsbDevice) {
        handler.post {
            if (stopped) return@post
            val current = source
            if (current != null) {
                // The old source closes asynchronously; the new one opens on its onClosed.
                pendingDevice = device
                current.close()
            } else {
                openNow(device)
            }
        }
    }

    /** May be called from any thread. */
    fun openPairing(seconds: Int) {
        handler.post {
            if (stopped) return@post
            hostTracker.openPairing(seconds * 1000L, SystemClock.elapsedRealtime())
            refreshStatus()
        }
    }

    /** May be called from any thread. */
    fun forgetComputer() {
        handler.post {
            if (stopped) return@post
            hostTracker.saved?.let { bt.disconnect(it.address) }
            hostTracker.forget()
            maybePersist()
            refreshStatus()
        }
    }

    private fun openNow(device: UsbDevice) {
        val session = UsbSession()
        val src = UsbHidSource(usbManager, session)
        session.source = src
        source = src
        currentUsbDevice = device
        val dongle = src.open(device)
        if (dongle == null) {
            source = null
            currentUsbDevice = null
            problem = getString(R.string.relay_problem_open)
            refreshStatus()
            return
        }
        acquireWakeLock()
        val built = try {
            MergedDescriptor.build(dongle.interfaces)
        } catch (e: MergeException) {
            Log.w(TAG, "descriptor merge failed: ${e.reason}")
            problem = getString(R.string.relay_problem_merge)
            merged = null
            src.close() // onClosed does the rest of the cleanup
            refreshStatus()
            return
        }
        merged = built
        hostTracker.setDescriptor(built.hash)
        sentIds.clear()
        dongleLabel = "${dongle.name} ${hex(dongle.vendorId)}:${hex(dongle.productId)}"
        interfaceCount = dongle.interfaces.size
        problem = null
        bt.start(built.descriptor)
        refreshStatus()
    }

    /** The current source ended: release what the session held, then open a pending one. */
    private fun sourceClosed() {
        val address = hostTracker.saved?.address
        if (address != null && hostTracker.canSend()) {
            for ((id, length) in sentIds) {
                val zero = ByteArray(length + 1)
                zero[0] = id.toByte()
                if (!bt.send(address, zero)) failures++
            }
        }
        sentIds.clear()
        merged = null
        source = null
        currentUsbDevice = null
        dongleLabel = null
        interfaceCount = 0
        releaseWakeLock()
        refreshStatus()
        val pending = pendingDevice
        pendingDevice = null
        if (pending != null) openNow(pending)
    }

    private fun refreshStatus() {
        val host = hostTracker.status(SystemClock.elapsedRealtime())
        currentStatus = RelayStatus(
            dongle = dongleLabel,
            interfaces = interfaceCount,
            problem = problem,
            registered = registeredFlag,
            computer = host.computer,
            connected = host.connected,
            pairing = host.pairing,
            repairNeeded = host.repairNeeded,
            stopping = stopRequested,
            reportsIn = inPerSec,
            reportsSent = outPerSec,
            sendFailures = failures,
        )
    }

    private fun maybePersist() {
        if (!hostTracker.takeDirty()) return
        val editor = prefs.edit()
        val saved = hostTracker.saved
        if (saved == null) {
            editor.remove(KEY_ADDRESS).remove(KEY_NAME).remove(KEY_DESCRIPTOR)
        } else {
            // The descriptor the computer paired with, not the one of the last dongle opened.
            editor.putString(KEY_ADDRESS, saved.address)
                .putString(KEY_NAME, saved.name)
                .putLong(KEY_DESCRIPTOR, saved.descriptorHash)
        }
        editor.apply()
    }

    // region Bluetooth listener (runs on the relay thread)

    private val btListener = object : BtHidDevice.Listener {
        override fun onRegistered(registered: Boolean) {
            if (stopped) return
            registeredFlag = registered
            if (!registered) {
                // The connection is gone too, but the stack may not report it.
                hostTracker.saved?.let { hostTracker.onDisconnected(it.address, SystemClock.elapsedRealtime()) }
            }
            refreshStatus()
        }

        override fun onConnectionChanged(device: BluetoothDevice, connected: Boolean) {
            if (stopped) return
            val address = device.address
            if (connected) {
                if (!hostTracker.onConnected(address)) {
                    Log.i(TAG, "refused a connection from a device that is not the paired computer")
                    bt.disconnect(address)
                }
            } else {
                hostTracker.onDisconnected(address, SystemClock.elapsedRealtime())
            }
            maybePersist()
            refreshStatus()
        }

        override fun onOutput(report: ByteArray) {
            if (stopped) return
            val routed = merged?.output(report) ?: return
            source?.writeOutput(routed)
        }

        override fun onUnplugged(device: BluetoothDevice) {
            if (stopped) return
            if (hostTracker.saved?.address == device.address) {
                hostTracker.forget()
                maybePersist()
                refreshStatus()
            }
        }
    }

    // endregion

    // region USB listener

    /** One UsbHidSource owns one session; reports of an old session are ignored. */
    private inner class UsbSession : UsbHidSource.Listener {
        var source: UsbHidSource? = null

        override fun onReport(interfaceId: Int, report: ByteArray) {
            val src = source ?: return
            handler.post {
                if (stopped || this@RelayService.source !== src) return@post
                inWindow++
                val mergedNow = merged ?: return@post
                val out = mergedNow.input(interfaceId, report) ?: return@post
                val address = hostTracker.saved?.address
                if (address != null && hostTracker.canSend()) {
                    if (bt.send(address, out)) {
                        outWindow++
                        sentIds[out[0].toInt() and 0xFF] = out.size - 1
                    } else {
                        failures++
                    }
                }
            }
        }

        override fun onClosed() {
            val src = source ?: return
            handler.post {
                if (!stopped && this@RelayService.source === src) sourceClosed()
            }
        }
    }

    // endregion

    // region Broadcasts

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (stopped || intent == null) return
            handler.post { onBroadcast(intent) }
        }
    }

    @SuppressLint("MissingPermission") // the activity requests BLUETOOTH_CONNECT
    private fun onBroadcast(intent: Intent) {
        when (intent.action) {
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
                val current = currentUsbDevice
                if (current != null && current.deviceName == device.deviceName) {
                    source?.close()
                }
            }

            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val now = SystemClock.elapsedRealtime()
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDED -> {
                        val adopted = hostTracker.onPaired(device.address, bt.nameOf(device), now)
                        Log.i(TAG, "device bonded, adopted=$adopted")
                        maybePersist()
                        refreshStatus()
                    }

                    BluetoothDevice.BOND_NONE -> {
                        Log.i(TAG, "bond removed")
                        if (hostTracker.saved?.address == device.address) {
                            hostTracker.forget()
                            maybePersist()
                            refreshStatus()
                        }
                    }
                }
            }
        }
    }

    private fun registerReceivers() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // ACTION_BOND_STATE_CHANGED is sent by the Bluetooth process, which is
            // not the system UID, and a not-exported receiver never gets it. Both
            // actions are protected broadcasts, so no other app can forge them.
            registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
    }

    // endregion

    // region Notification

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.relay_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun notifText(): String {
        val dongle = dongleLabel
        val host = hostTracker.status(SystemClock.elapsedRealtime())
        return when {
            dongle == null -> getString(R.string.relay_notif_waiting)
            !registeredFlag -> getString(R.string.relay_notif_bt_off, dongle)
            !host.connected -> getString(R.string.relay_notif_waiting_pc, dongle)
            else -> getString(R.string.relay_notif_connected, dongle, host.computer.orEmpty())
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_relay)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        builder.setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, RelayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        builder.addAction(
            Notification.Action.Builder(null, getString(R.string.relay_action_stop), stop).build(),
        )
        return builder.build()
    }

    /** Rebuilds the notification only if its text changed. */
    private fun updateNotification() {
        // Nothing to post before the first startForeground, and nothing after ACTION_STOP.
        if (stopRequested || !foregroundStarted) return
        val text = notifText()
        if (text == notifTextShown) return
        notifTextShown = text
        notifTextCache = text
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    // endregion

    // region Ticker

    private val ticker = object : Runnable {
        override fun run() {
            if (stopped) return
            val now = SystemClock.elapsedRealtime()
            inPerSec = inWindow; inWindow = 0
            outPerSec = outWindow; outWindow = 0
            if (registeredFlag) {
                hostTracker.reconnectDue(now)?.let { bt.connect(it) }
            }
            retryRegistration(now)
            refreshStatus()
            updateNotification()
            maybePersist()
            handler.postDelayed(this, 1000)
        }
    }

    /**
     * The stack may have unregistered us (Bluetooth was off, another app holds
     * the profile); while a dongle is open, ask again every 5 seconds and warn
     * the user if that lasts more than 5 seconds.
     */
    private fun retryRegistration(now: Long) {
        if (merged == null || registeredFlag) {
            notRegisteredSince = 0L
            lastRegisterAttempt = 0L
            if (registerProblemShown) {
                registerProblemShown = false
                problem = null
            }
            return
        }
        if (notRegisteredSince == 0L) notRegisteredSince = now
        if (now - lastRegisterAttempt >= REGISTER_RETRY_MS) {
            lastRegisterAttempt = now
            merged?.let { bt.start(it.descriptor) }
        }
        if (!registerProblemShown && now - notRegisteredSince > REGISTER_RETRY_MS) {
            registerProblemShown = true
            problem = getString(R.string.relay_problem_register)
        }
    }

    // endregion

    // region Wake lock

    // The service is a connectedDevice foreground service for as long as a dongle
    // is open; the wake lock must not expire under it, so no timeout by design.
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val manager = getSystemService(PowerManager::class.java)
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rawkvm:relay").also { it.acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // endregion

    override fun onDestroy() {
        stopped = true
        try {
            unregisterReceiver(receiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "receiver was not registered")
        }
        // The source, Bluetooth and the wake lock are released on the relay thread.
        handler.post {
            source?.close()
            bt.stop()
            releaseWakeLock()
        }
        handlerThread.quitSafely()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "cc.olitec.rawkvm.relay.action.STOP"
        private const val TAG = "RawKvmRelay"
        private const val CHANNEL_ID = "relay"
        private const val NOTIF_ID = 1
        private const val PREFS = "relay"
        private const val KEY_ADDRESS = "address"
        private const val KEY_NAME = "name"
        private const val KEY_DESCRIPTOR = "descriptor"
        private const val REGISTER_RETRY_MS = 5_000L
    }
}

private fun hex(value: Int): String = String.format(Locale.US, "%04x", value)
