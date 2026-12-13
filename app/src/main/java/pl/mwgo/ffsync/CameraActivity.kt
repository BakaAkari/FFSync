package pl.mwgo.ffsync

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.android.material.radiobutton.MaterialRadioButton
import pl.mwgo.ffsync.databinding.ActivityCameraBinding

/** The Fujifilm camera to watch, whether to watch it, and the two grants it takes. */
class CameraActivity : ScreenActivity() {

    private lateinit var binding: ActivityCameraBinding
    private lateinit var prefs: Prefs

    private val bluetoothPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            FujifilmCamera.watch(this)
            refresh()
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            // "All the time" can only be asked for once "while in use" is there.
            if (Permissions.hasForegroundLocation(this)) requestLocation() else refresh()
        }

    private val companionLink =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            // A new association is only observed once watch asks for it.
            FujifilmCamera.watch(this)
            refresh()
        }

    private val backgroundLocationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    /** Keeps the state line live while the screen is open. */
    private val linkReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The manifest receiver acts on the same broadcast; this one only redraws.
            binding.root.postDelayed({ updateState() }, 300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)
        useToolbar(binding.toolbar, showUp = true)
        padFromInsets(binding.content)
        prefs = Prefs(this)

        binding.cameraSwitch.isChecked = prefs.cameraEnabled
        binding.cameraSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.cameraEnabled = checked
            if (checked && !hasBluetooth()) requestBluetooth()
            FujifilmCamera.watch(this)
            updateState()
        }
        binding.bluetoothButton.setOnClickListener { requestBluetooth() }
        binding.notificationsButton.setOnClickListener { requestNotifications() }
        binding.locationButton.setOnClickListener { requestLocation() }
        binding.companionButton.setOnClickListener { requestCompanion() }

        binding.geoSwitch.isChecked = prefs.cameraGeoEnabled
        binding.geoSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.cameraGeoEnabled = checked
            if (checked && !Permissions.hasCameraLocation(this)) requestLocation()
            // What the link does is settled when it connects, so a change takes a new one.
            if (CameraLinkService.running) {
                CameraLinkService.stop(this)
                binding.root.postDelayed({ FujifilmCamera.refresh(this) }, 500)
            }
            binding.intervalLayout.isEnabled = checked
        }
        val labels = FujifilmGeo.INTERVALS.map { getString(R.string.camera_geo_interval_value, it) }
        binding.intervalInput.setSimpleItems(labels.toTypedArray())
        binding.intervalInput.setText(getString(R.string.camera_geo_interval_value, prefs.cameraGeoInterval), false)
        binding.intervalInput.setOnItemClickListener { _, _, position, _ ->
            prefs.cameraGeoInterval = FujifilmGeo.INTERVALS[position]
            // The camera is told the interval when connecting, so a new one takes a new link.
            if (CameraLinkService.running) {
                CameraLinkService.stop(this)
                binding.root.postDelayed({ FujifilmCamera.refresh(this) }, 500)
            }
        }
        binding.intervalLayout.isEnabled = prefs.cameraGeoEnabled
        binding.rawSwitch.isChecked = prefs.cameraRaw
        binding.rawSwitch.setOnCheckedChangeListener { _, checked -> prefs.cameraRaw = checked }
        binding.fastListSwitch.isChecked = prefs.cameraFastList
        binding.fastListSwitch.setOnCheckedChangeListener { _, checked -> prefs.cameraFastList = checked }
        binding.galleryFirstSwitch.isChecked = prefs.openGalleryFirst
        binding.galleryFirstSwitch.setOnCheckedChangeListener { _, checked -> prefs.openGalleryFirst = checked }
        binding.cameraDeleteSwitch.isChecked = prefs.cameraDeleteAllowed
        binding.cameraDeleteSwitch.setOnCheckedChangeListener { _, checked -> prefs.cameraDeleteAllowed = checked }
        binding.diagnosticsHeader.setOnClickListener { openDiagnostics(!diagnosticsOpen) }
        binding.diagnosticsCopy.setOnClickListener { copyDiagnostics() }
        binding.versionText.text = getString(R.string.app_version, BuildConfig.VERSION_NAME)
        openDiagnostics(savedInstanceState?.getBoolean(STATE_DIAGNOSTICS) == true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_DIAGNOSTICS, diagnosticsOpen)
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(
            this,
            linkReceiver,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        refresh()
        if (diagnosticsOpen) binding.root.post(diagnosticsTick)
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(linkReceiver)
        binding.root.removeCallbacks(diagnosticsTick)
    }

    // region Diagnostics

    private var diagnosticsOpen = false

    /** Ages and speeds move on their own: the open card is redrawn every second. */
    private val diagnosticsTick: Runnable = object : Runnable {
        override fun run() {
            binding.diagnosticsSummary.text = diagnosticsSummary()
            binding.root.postDelayed(this, DIAGNOSTICS_TICK_MS)
        }
    }

    private fun openDiagnostics(open: Boolean) {
        diagnosticsOpen = open
        binding.diagnosticsCard.visibility = if (open) View.VISIBLE else View.GONE
        binding.diagnosticsChevron.rotation = if (open) 180f else 0f
        binding.diagnosticsHeader.contentDescription = getString(if (open) R.string.diagnostics_hide else R.string.diagnostics_show)
        binding.root.removeCallbacks(diagnosticsTick)
        if (open) binding.root.post(diagnosticsTick)
    }

    private fun diagnosticsSummary(): String {
        val none = getString(R.string.diagnostics_none)
        val bluetooth = getString(
            when {
                CameraLinkService.instance?.ready == true -> R.string.diagnostics_bluetooth_ready
                CameraLinkService.running -> R.string.diagnostics_bluetooth_connecting
                else -> R.string.diagnostics_bluetooth_off
            }
        )
        val fix = Diagnostics.lastFix?.let { fix ->
            val age = Diagnostics.ageSeconds(fix)
            val provider = fix.provider ?: "?"
            val accuracy = kotlin.math.round(fix.accuracyM).toInt()
            if (age < 120) getString(R.string.diagnostics_location_seconds, provider, accuracy, age.toInt())
            else getString(R.string.diagnostics_location_minutes, provider, accuracy, (age / 60).toInt())
        } ?: none
        val wifi = when (val state = CameraPhotos.state) {
            is CameraPhotos.State.Idle -> getString(R.string.diagnostics_wifi_idle)
            is CameraPhotos.State.Busy -> state.detail ?: getString(state.step)
            is CameraPhotos.State.Ready -> getString(R.string.diagnostics_wifi_ready)
            is CameraPhotos.State.Failed -> state.reason
        }
        val transfer = CameraPhotos.progress?.let {
            getString(R.string.diagnostics_transfer_file, it.filename, it.fileIndex + 1, it.fileCount, CameraTransfer.describe(it))
        } ?: none
        return listOf(
            getString(R.string.diagnostics_bluetooth, bluetooth),
            getString(R.string.diagnostics_location, fix),
            getString(R.string.diagnostics_wifi, wifi),
            getString(R.string.diagnostics_transfer, transfer),
        ).joinToString("\n")
    }

    private fun copyDiagnostics() {
        val report = Diagnostics.report(this, diagnosticsSummary())
        val clipboard = getSystemService(android.content.ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.section_diagnostics), report))
        android.widget.Toast.makeText(this, R.string.diagnostics_copied, android.widget.Toast.LENGTH_SHORT).show()
    }

    // endregion

    private fun refresh() {
        row(hasBluetooth(), binding.bluetoothState, binding.bluetoothButton)
        row(Permissions.hasNotifications(this), binding.notificationsState, binding.notificationsButton)
        row(Permissions.hasCameraLocation(this), binding.locationState, binding.locationButton)
        val companion = FujifilmCamera.hasCompanion(this)
        binding.companionState.setText(if (companion) R.string.permission_granted else R.string.permission_missing)
        binding.companionButton.visibility = if (companion) View.GONE else View.VISIBLE
        if (Permissions.hasForegroundLocation(this) && !Permissions.hasCameraLocation(this)) {
            binding.locationState.setText(R.string.permission_location_partial)
        }
        fillCameras()
        FujifilmCamera.refresh(this)
        updateState()
    }

    private fun fillCameras() {
        val devices = FujifilmCamera.pairedDevices(this)
        // With a single camera among the paired devices there is nothing to choose.
        if (prefs.cameraAddress.isEmpty()) {
            devices.singleOrNull { FujifilmNames.looksLikeCamera(FujifilmCamera.name(it)) }?.let { choose(it) }
        }
        binding.cameraList.setOnCheckedChangeListener(null)
        binding.cameraList.removeAllViews()
        devices.forEach { device ->
            val button = MaterialRadioButton(this).apply {
                id = View.generateViewId()
                text = FujifilmCamera.name(device) ?: device.address
                tag = device
                minHeight = (48 * resources.displayMetrics.density).toInt()
            }
            binding.cameraList.addView(button)
            if (device.address.equals(prefs.cameraAddress, ignoreCase = true)) button.isChecked = true
        }
        binding.cameraList.setOnCheckedChangeListener { group, id ->
            val device = group.findViewById<View>(id)?.tag as? BluetoothDevice ?: return@setOnCheckedChangeListener
            choose(device)
        }
        binding.emptyText.visibility =
            if (devices.isEmpty() && Permissions.hasBluetoothConnect(this)) View.VISIBLE else View.GONE
    }

    private fun choose(device: BluetoothDevice) {
        if (device.address == prefs.cameraAddress) return
        FujifilmCamera.hide(this)
        prefs.cameraAddress = device.address
        prefs.cameraName = FujifilmCamera.name(device).orEmpty()
        FujifilmCamera.watch(this)
        updateState()
    }

    private fun updateState() {
        binding.stateText.setText(
            when {
                !FujifilmCamera.hasBluetooth(this) -> R.string.camera_state_no_bluetooth
                prefs.cameraAddress.isEmpty() -> R.string.camera_state_unchosen
                FujifilmCamera.isConnected(this) -> R.string.camera_state_connected
                prefs.cameraNearby -> R.string.camera_state_on
                else -> R.string.camera_state_disconnected
            }
        )
    }

    private fun requestBluetooth() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (hasBluetooth()) {
            openAppSettings()
        } else {
            bluetoothPermission.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN))
        }
    }

    /** Both halves of "Nearby devices": the paired camera, and its advertising. */
    private fun hasBluetooth(): Boolean =
        Permissions.hasBluetoothConnect(this) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || Permissions.hasBluetoothScan(this))

    /** The system's own dialog that makes the camera this app's companion device. */
    private fun requestCompanion() {
        val manager = getSystemService(android.companion.CompanionDeviceManager::class.java) ?: return
        if (prefs.cameraAddress.isEmpty()) return
        // Matched among the paired devices, so the camera is found even while
        // connected, when it no longer advertises.
        val filter = android.companion.BluetoothDeviceFilter.Builder()
            .setAddress(prefs.cameraAddress.uppercase())
            .build()
        val request = android.companion.AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(true)
            .build()
        val pending = { sender: android.content.IntentSender ->
            companionLink.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build())
        }
        val failed = { error: CharSequence? ->
            android.util.Log.w(Prefs.TAG, "Companion link failed: $error")
            android.widget.Toast.makeText(this, R.string.permission_companion_failed, android.widget.Toast.LENGTH_LONG).show()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.associate(request, mainExecutor, object : android.companion.CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: android.content.IntentSender) = pending(intentSender)
                override fun onAssociationCreated(associationInfo: android.companion.AssociationInfo) {
                    FujifilmCamera.watch(this@CameraActivity)
                    refresh()
                }
                override fun onFailure(error: CharSequence?) = failed(error)
            })
        } else {
            @Suppress("DEPRECATION")
            manager.associate(request, object : android.companion.CompanionDeviceManager.Callback() {
                @Deprecated("Before Android 13")
                override fun onDeviceFound(intentSender: android.content.IntentSender) = pending(intentSender)
                override fun onFailure(error: CharSequence?) = failed(error)
            }, null)
        }
    }

    private fun requestLocation() {
        when {
            Permissions.hasCameraLocation(this) -> openAppSettings()
            !Permissions.hasForegroundLocation(this) -> locationPermission.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                backgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || Permissions.hasNotifications(this)) {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } else {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun row(
        granted: Boolean,
        state: android.widget.TextView,
        button: com.google.android.material.button.MaterialButton,
    ) {
        state.setText(if (granted) R.string.permission_granted else R.string.permission_missing)
        button.setText(if (granted) R.string.permission_open_settings else R.string.permission_grant)
    }

    private companion object {
        const val STATE_DIAGNOSTICS = "diagnostics"
        const val DIAGNOSTICS_TICK_MS = 1_000L
    }
}
