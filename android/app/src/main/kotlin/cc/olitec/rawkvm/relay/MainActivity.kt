package cc.olitec.rawkvm.relay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * The only screen: shows the relay status, refreshed twice a second from the
 * bound [RelayService], and the few controls. It asks the runtime permissions
 * on the user's behalf and drives the USB permission flow for the dongle.
 * The screen must not stay on: no FLAG_KEEP_SCREEN_ON here by design.
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val usbManager by lazy { getSystemService(UsbManager::class.java) }
    private val btAdapter by lazy { getSystemService(BluetoothManager::class.java)?.adapter }

    private lateinit var scroll: ScrollView
    private lateinit var mainBlock: View
    private lateinit var permissionBlock: View
    private lateinit var dongleText: TextView
    private lateinit var hintNoUsbText: TextView
    private lateinit var bluetoothText: TextView
    private lateinit var pcText: TextView
    private lateinit var rateText: TextView
    private lateinit var failuresText: TextView
    private lateinit var problemText: TextView
    private lateinit var repairText: TextView
    private lateinit var pairingText: TextView
    private lateinit var visibleButton: Button
    private lateinit var forgetButton: Button

    private var service: RelayService? = null
    private var serviceStartRequested = false
    private var bound = false

    /** Asked once per screen: a permanent denial answers at once and would loop. */
    private var permissionsAsked = false

    /** Whether we already launched ACTION_REQUEST_ENABLE, so it happens once. */
    private var btEnableAsked = false

    /** Devices we already asked USB permission for: once per attached device. */
    private val askedForUsbPermission = mutableSetOf<String>()

    /**
     * Device currently being opened. The service reports the dongle only after
     * it finished opening, so without this the refresh would call openDongle
     * again every 500 ms. Cleared when the device goes away or a dongle is open.
     */
    private var openingName: String? = null

    /** The device names the chooser dialog is showing, or null if none. Kept
     *  after the user cancels so the same set is not offered again. */
    private var chooserNames: Set<String>? = null
    private var chooser: AlertDialog? = null

    private val refresh = object : Runnable {
        override fun run() {
            val svc = service
            if (svc != null) {
                val status = svc.status
                render(status)
                if (status.stopping) {
                    // ACTION_STOP came from the notification: just leave.
                    closeAndFinish()
                    return
                }
                maybePickUsbDevice()
            }
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val name = intent?.getStringExtra(EXTRA_USB_NAME) ?: return
            val device = usbManager.deviceList.values.firstOrNull { it.deviceName == name }
                ?: return
            if (usbManager.hasPermission(device)) maybePickUsbDevice()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as RelayService.LocalBinder).service
            maybePickUsbDevice()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        btEnableAsked = savedInstanceState?.getBoolean(KEY_BT_ASKED) ?: false
        scroll = findViewById(R.id.scroll)
        mainBlock = findViewById(R.id.main_block)
        permissionBlock = findViewById(R.id.permission_block)
        dongleText = findViewById(R.id.status_dongle)
        hintNoUsbText = findViewById(R.id.hint_no_usb)
        bluetoothText = findViewById(R.id.status_bluetooth)
        pcText = findViewById(R.id.status_pc)
        rateText = findViewById(R.id.status_rate)
        failuresText = findViewById(R.id.status_failures)
        problemText = findViewById(R.id.status_problem)
        repairText = findViewById(R.id.status_repair)
        pairingText = findViewById(R.id.pairing_hint)
        visibleButton = findViewById(R.id.btn_visible)
        forgetButton = findViewById(R.id.btn_forget)

        // Edge to edge: the system bars become padding around the scrollable content.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        visibleButton.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            // The discoverability dialog throws without this permission.
            if (!granted(Manifest.permission.BLUETOOTH_ADVERTISE)) {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE), REQ_PERMISSIONS)
                return@setOnClickListener
            }
            svc.openPairing(75)
            // Deprecated on purpose: without AndroidX there is no replacement here.
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 60),
                REQ_DISCOVERABLE,
            )
        }
        forgetButton.setOnClickListener { showForgetDialog() }
        findViewById<Button>(R.id.btn_stop).setOnClickListener {
            startService(Intent(this, RelayService::class.java).setAction(RelayService.ACTION_STOP))
            closeAndFinish()
        }
        findViewById<Button>(R.id.btn_app_settings).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
            )
        }

        registerUsbPermissionReceiver()
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(refresh)
        handler.post(refresh)
        ensureServiceRunning()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(refresh)
        // Unbind only: the foreground service keeps relaying while the screen is off.
        if (bound) {
            unbindService(connection)
            bound = false
        }
        // The service may be stopped from the notification meanwhile: start it again on return.
        service = null
        serviceStartRequested = false
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        try {
            unregisterReceiver(usbPermissionReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "USB receiver was not registered")
        }
        chooser?.dismiss()
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // singleTop: a dongle plugged in while the screen was already open.
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) maybePickUsbDevice()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_BT_ASKED, btEnableAsked)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        // POST_NOTIFICATIONS and BLUETOOTH_ADVERTISE denied are not a problem;
        // only BLUETOOTH_CONNECT blocks the connectedDevice service.
        ensureServiceRunning()
    }

    // region Service

    private fun ensureServiceRunning() {
        val missing = missingPermissions()
        if (missing.isNotEmpty() && !permissionsAsked) {
            permissionsAsked = true
            requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
            return
        }
        val allowed = granted(Manifest.permission.BLUETOOTH_CONNECT)
        permissionBlock.visibility = if (allowed) View.GONE else View.VISIBLE
        mainBlock.visibility = if (allowed) View.VISIBLE else View.GONE
        if (!allowed) return
        maybeAskBluetoothOn()
        val intent = Intent(this, RelayService::class.java)
        if (!serviceStartRequested) {
            try {
                startForegroundService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "could not start the service", e)
            }
            serviceStartRequested = true
        }
        if (!bound) {
            bound = bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }
    }

    private fun closeAndFinish() {
        handler.removeCallbacks(refresh)
        if (bound) {
            unbindService(connection)
            bound = false
        }
        finish()
    }

    private fun missingPermissions(): List<String> {
        val needed = mutableListOf<String>()
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) needed += Manifest.permission.BLUETOOTH_CONNECT
        if (!granted(Manifest.permission.BLUETOOTH_ADVERTISE)) needed += Manifest.permission.BLUETOOTH_ADVERTISE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !granted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        return needed
    }

    private fun granted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun maybeAskBluetoothOn() {
        val adapter = btAdapter ?: return
        if (!adapter.isEnabled && !btEnableAsked) {
            btEnableAsked = true
            // Needs BLUETOOTH_CONNECT: ensureServiceRunning calls this once it is granted.
            @SuppressLint("MissingPermission")
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
    }

    // endregion

    // region USB

    /**
     * Opens the dongle when there is exactly one usable device, asks for a list
     * when several are, and requests permission once per attached device.
     */
    private fun maybePickUsbDevice() {
        val svc = service ?: return
        if (svc.status.dongle != null) {
            chooser?.dismiss()
            chooser = null
            chooserNames = null
            openingName = null
            return
        }
        val attached = usbManager.deviceList.values.filter { UsbHidSource.isHid(it) }
        if (attached.none { it.deviceName == openingName }) openingName = null
        val permitted = attached.filter { usbManager.hasPermission(it) }
        for (device in attached) {
            if (!usbManager.hasPermission(device)) requestUsbPermission(device)
        }
        val desired: Set<String>? = if (permitted.size > 1) permitted.map { it.deviceName }.toSet() else null
        if (desired != chooserNames) {
            chooser?.dismiss()
            chooser = null
            chooserNames = desired
            if (desired != null) showChooser(permitted)
        }
        if (permitted.size == 1) {
            val device = permitted[0]
            if (openingName != device.deviceName) {
                openingName = device.deviceName
                svc.openDongle(device)
            }
        }
    }

    private fun requestUsbPermission(device: UsbDevice) {
        if (!askedForUsbPermission.add(device.deviceName)) return
        val intent = Intent(ACTION_USB_PERMISSION)
            .setPackage(packageName)
            .putExtra(EXTRA_USB_NAME, device.deviceName)
        val pending = PendingIntent.getBroadcast(this, device.deviceId, intent, PendingIntent.FLAG_MUTABLE)
        usbManager.requestPermission(device, pending)
    }

    private fun registerUsbPermissionReceiver() {
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbPermissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbPermissionReceiver, filter)
        }
    }

    private fun showChooser(devices: List<UsbDevice>) {
        val labels = devices.map { usbLabel(it) }.toTypedArray()
        chooser = AlertDialog.Builder(this)
            .setTitle(R.string.usb_choose_title)
            .setItems(labels) { _, which ->
                val device = devices[which]
                openingName = device.deviceName
                service?.openDongle(device)
            }
            .show()
    }

    private fun usbLabel(device: UsbDevice): String {
        val name = device.productName?.trim().orEmpty().ifEmpty { device.manufacturerName?.trim().orEmpty() }
        if (name.isNotEmpty()) return name
        return String.format(Locale.US, "USB %04x:%04x", device.vendorId, device.productId)
    }

    // endregion

    // region Rendering

    private fun render(status: RelayStatus) {
        val noDongle = status.dongle == null
        if (noDongle) {
            dongleText.setText(R.string.status_dongle_none)
        } else {
            dongleText.setText(getString(R.string.status_dongle, status.dongle, status.interfaces))
        }
        hintNoUsbText.visibility = if (noDongle && !anyUsbAttached()) View.VISIBLE else View.GONE
        bluetoothText.setText(
            if (status.registered) R.string.status_bluetooth_registered
            else R.string.status_bluetooth_unregistered,
        )
        val computer = status.computer
        when {
            computer == null -> pcText.setText(R.string.status_pc_none)
            status.connected -> pcText.setText(getString(R.string.status_pc_connected, computer))
            else -> pcText.setText(getString(R.string.status_pc_disconnected, computer))
        }
        rateText.setText(getString(R.string.status_rate, status.reportsIn, status.reportsSent))
        if (status.sendFailures > 0) {
            failuresText.setText(getString(R.string.status_send_failures, status.sendFailures))
            failuresText.visibility = View.VISIBLE
        } else {
            failuresText.visibility = View.GONE
        }
        if (status.problem != null) {
            problemText.text = status.problem
            problemText.visibility = View.VISIBLE
        } else {
            problemText.visibility = View.GONE
        }
        repairText.visibility = if (status.repairNeeded) View.VISIBLE else View.GONE
        pairingText.visibility = if (status.pairing) View.VISIBLE else View.GONE
        visibleButton.isEnabled = status.registered
        forgetButton.isEnabled = computer != null
    }

    private fun anyUsbAttached(): Boolean = usbManager.deviceList.values.any { UsbHidSource.isHid(it) }

    private fun showForgetDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.forget_pc_title)
            .setMessage(R.string.forget_pc_message)
            .setNeutralButton(R.string.forget_pc_open_settings) { _, _ ->
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.forget_pc_confirm) { _, _ -> service?.forgetComputer() }
            .show()
    }

    // endregion

    companion object {
        private const val TAG = "RawKvmMain"
        private const val REFRESH_MS = 500L
        private const val REQ_PERMISSIONS = 1
        private const val REQ_DISCOVERABLE = 2
        private const val ACTION_USB_PERMISSION = "cc.olitec.rawkvm.relay.action.USB_PERMISSION"
        private const val EXTRA_USB_NAME = "device_name"
        private const val KEY_BT_ASKED = "bt_enable_asked"
    }
}
