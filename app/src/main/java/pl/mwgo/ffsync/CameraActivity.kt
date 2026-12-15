package pl.mwgo.ffsync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.android.material.radiobutton.MaterialRadioButton
import pl.mwgo.ffsync.databinding.ActivityCameraBinding
import pl.mwgo.ffsync.databinding.ItemNearbyCameraBinding
import java.util.concurrent.Executors

/**
 * The Fujifilm camera to watch, whether to watch it, and the two grants it takes.
 * A camera not yet paired with the phone is found by a short scan while the
 * screen is open, and paired from here.
 */
class CameraActivity : ScreenActivity() {

    private lateinit var binding: ActivityCameraBinding
    private lateinit var prefs: Prefs
    private val cacheExecutor = Executors.newSingleThreadExecutor()
    private var clearingCache = false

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
        binding.autoSwitchCameraSwitch.isChecked = prefs.autoSwitchCamera
        binding.autoSwitchCameraSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.autoSwitchCamera = checked
            FujifilmCamera.watch(this)
        }
        binding.bluetoothButton.setOnClickListener { requestBluetooth() }
        binding.notificationsButton.setOnClickListener { requestNotifications() }
        binding.locationButton.setOnClickListener { requestLocation() }
        binding.companionButton.setOnClickListener { requestCompanion() }
        binding.clearCacheButton.setOnClickListener { clearImageCache() }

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
        binding.galleryAutoConnectSwitch.isChecked = prefs.galleryAutoConnect
        binding.galleryAutoConnectSwitch.setOnCheckedChangeListener { _, checked -> prefs.galleryAutoConnect = checked }
        binding.cameraDeleteSwitch.isChecked = prefs.cameraDeleteAllowed
        binding.cameraDeleteSwitch.setOnCheckedChangeListener { _, checked -> prefs.cameraDeleteAllowed = checked }
        binding.nearbyScanButton.setOnClickListener {
            if (nearbyScan != null) stopNearbyScan() else startNearbyScan()
        }
        binding.showAllNearbySwitch.setOnCheckedChangeListener { _, _ -> showNearby() }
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
        FujifilmCamera.onCameraChanged = { _, _ -> refresh() }
        ContextCompat.registerReceiver(
            this,
            linkReceiver,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this,
            bondReceiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        refresh()
        // The system's pairing dialog may have covered this screen while the bond settled.
        checkBonding()
        if (bondingAddress == null) startNearbyScan() else showNearby()
        if (diagnosticsOpen) binding.root.post(diagnosticsTick)
    }

    override fun onPause() {
        super.onPause()
        FujifilmCamera.onCameraChanged = null
        unregisterReceiver(linkReceiver)
        unregisterReceiver(bondReceiver)
        stopNearbyScan()
        // A camera just chosen here is looked for again by the screen this one returns to.
        CameraAutoConnect.stop()
        binding.root.removeCallbacks(diagnosticsTick)
    }

    override fun onDestroy() {
        super.onDestroy()
        cacheExecutor.shutdown()
    }

    // region Storage & cache

    private fun refreshCacheStats() {
        if (clearingCache) return
        if (binding.cacheState.text.isNullOrEmpty()) {
            binding.cacheState.setText(R.string.cache_measuring)
            binding.clearCacheButton.isEnabled = false
        }
        val app = applicationContext
        cacheExecutor.execute {
            val stats = runCatching { PhotoCacheManager.measure(app) }.getOrNull() ?: return@execute
            runOnUiThread {
                if (!isDestroyed && !clearingCache) bindCacheStats(stats)
            }
        }
    }

    private fun bindCacheStats(stats: PhotoCacheManager.Stats) {
        binding.clearCacheButton.setText(R.string.cache_clear)
        if (stats.fileCount <= 0 && stats.totalBytes <= 0L) {
            binding.cacheState.setText(R.string.cache_empty)
            binding.clearCacheButton.isEnabled = false
        } else {
            binding.cacheState.text = resources.getQuantityString(
                R.plurals.cache_summary,
                stats.fileCount,
                CameraTransfer.formatBytes(stats.totalBytes),
                stats.fileCount,
            )
            binding.clearCacheButton.isEnabled = true
        }
    }

    private fun clearImageCache() {
        if (clearingCache) return
        clearingCache = true
        binding.clearCacheButton.isEnabled = false
        binding.clearCacheButton.setText(R.string.cache_clearing)
        val app = applicationContext
        cacheExecutor.execute {
            val freed = runCatching { PhotoCacheManager.clearAll(app) }.getOrDefault(0L)
            val stats = runCatching { PhotoCacheManager.measure(app) }.getOrNull()
            runOnUiThread {
                clearingCache = false
                if (isDestroyed) return@runOnUiThread
                if (stats != null) bindCacheStats(stats) else refreshCacheStats()
                val message = if (freed > 0L) {
                    getString(R.string.cache_cleared, CameraTransfer.formatBytes(freed))
                } else {
                    getString(R.string.cache_cleared_empty)
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // endregion

    // region Nearby unpaired cameras

    private var nearby = emptyList<NearbyDiscovery.DiscoveredDevice>()
    private var bondedAddresses = emptySet<String>()
    private var nearbyScan: ScanCallback? = null
    /** The device a pairing was asked of, until it settles either way. */
    private var bondingAddress: String? = null
    private var bondingName: String? = null
    private val nearbyTimeout = Runnable { stopNearbyScan() }
    private var redrawPending = false
    private val redrawNearby = Runnable {
        redrawPending = false
        showNearby()
    }

    private fun adapter() = getSystemService(BluetoothManager::class.java)?.adapter

    /**
     * Every device in range, unfiltered: a camera may give its name only in the
     * scan response, and the switch below shows the others without a new scan.
     */
    @SuppressLint("MissingPermission")
    private fun startNearbyScan() {
        if (nearbyScan != null || bondingAddress != null) return
        val scanner = adapter()?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (!hasBluetooth() || scanner == null) {
            showNearby()
            return
        }
        bondedAddresses = FujifilmCamera.pairedDevices(this).map { it.address }.toSet()
        nearby = emptyList()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                runOnUiThread { seen(this, result) }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                runOnUiThread { results.forEach { seen(this, it) } }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(Prefs.TAG, "Nearby scan failed with $errorCode")
                runOnUiThread { if (nearbyScan === this) stopNearbyScan() }
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        val started = runCatching { scanner.startScan(null, settings, callback) }
        if (started.isFailure) {
            Log.w(Prefs.TAG, "Nearby scan did not start", started.exceptionOrNull())
            showNearby()
            return
        }
        nearbyScan = callback
        binding.root.removeCallbacks(nearbyTimeout)
        binding.root.postDelayed(nearbyTimeout, NEARBY_SCAN_MS)
        showNearby()
    }

    @SuppressLint("MissingPermission")
    private fun stopNearbyScan() {
        binding.root.removeCallbacks(nearbyTimeout)
        val callback = nearbyScan ?: return
        nearbyScan = null
        runCatching { if (hasBluetooth()) adapter()?.bluetoothLeScanner?.stopScan(callback) }
        showNearby()
    }

    /** Only the scan still running counts: a late result from a stopped one is dropped. */
    private fun seen(callback: ScanCallback, result: ScanResult) {
        if (nearbyScan !== callback) return
        val name = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() } ?: FujifilmCamera.name(result.device)
        val device = NearbyDiscovery.DiscoveredDevice(result.device.address, name, result.rssi, System.currentTimeMillis())
        nearby = NearbyDiscovery.merge(nearby, device, bondedAddresses)
        // Low latency reports many times a second: the list is redrawn at most twice.
        if (!redrawPending) {
            redrawPending = true
            binding.root.postDelayed(redrawNearby, NEARBY_REDRAW_MS)
        }
    }

    private fun showNearby() {
        val scanning = nearbyScan != null
        binding.nearbySpinner.visibility = if (scanning) View.VISIBLE else View.GONE
        binding.nearbyScanButton.setText(if (scanning) R.string.nearby_stop else R.string.nearby_scan)
        binding.nearbyScanButton.isEnabled = bondingAddress == null
        val showAll = binding.showAllNearbySwitch.isChecked
        val visible = NearbyDiscovery.visible(nearby, showAll)
        binding.nearbyList.removeAllViews()
        visible.forEach { device ->
            val row = ItemNearbyCameraBinding.inflate(layoutInflater, binding.nearbyList, false)
            row.nearbyName.text = device.name?.takeIf { it.isNotBlank() } ?: device.address
            row.nearbyBadge.visibility = if (device.isCamera) View.VISIBLE else View.GONE
            row.nearbyDetail.text = getString(R.string.nearby_detail, device.address, NearbyDiscovery.formatRssi(device.rssi))
            val pairing = device.address.equals(bondingAddress, ignoreCase = true)
            row.nearbyPair.setText(if (pairing) R.string.nearby_pairing else R.string.nearby_pair)
            row.nearbyPair.isEnabled = bondingAddress == null
            row.nearbyPair.setOnClickListener { pairNearby(device) }
            binding.nearbyList.addView(row.root)
        }
        val adapterOn = adapter()?.isEnabled == true
        binding.nearbyEmpty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        binding.nearbyEmpty.setText(
            when {
                !adapterOn || !hasBluetooth() -> R.string.nearby_bluetooth_off
                scanning -> R.string.nearby_scanning
                showAll -> R.string.nearby_none_any
                else -> R.string.nearby_none
            }
        )
    }

    /** Scanning stops first: many Bluetooth chips fail a bond made while they scan. */
    @SuppressLint("MissingPermission")
    private fun pairNearby(found: NearbyDiscovery.DiscoveredDevice) {
        if (bondingAddress != null || !Permissions.hasBluetoothConnect(this)) return
        stopNearbyScan()
        val device = adapter()?.runCatching { getRemoteDevice(found.address) }?.getOrNull()
        bondingAddress = found.address
        bondingName = found.name
        val started = device != null && runCatching { device.createBond() }.getOrDefault(false)
        if (!started) {
            bondingAddress = null
            bondingName = null
            Toast.makeText(this, R.string.nearby_pair_refused, Toast.LENGTH_LONG).show()
        }
        showNearby()
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.bluetoothDevice() ?: return
            if (!device.address.equals(bondingAddress, ignoreCase = true)) return
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
            when {
                state == BluetoothDevice.BOND_BONDED -> paired(device)
                state == BluetoothDevice.BOND_NONE && previous == BluetoothDevice.BOND_BONDING -> pairingFailed()
            }
        }
    }

    /** The broadcasts missed while paused, read from the device itself. */
    @SuppressLint("MissingPermission")
    private fun checkBonding() {
        val address = bondingAddress ?: return
        if (!Permissions.hasBluetoothConnect(this)) return
        val device = adapter()?.runCatching { getRemoteDevice(address) }?.getOrNull() ?: return
        when (runCatching { device.bondState }.getOrDefault(BluetoothDevice.BOND_BONDING)) {
            BluetoothDevice.BOND_BONDED -> paired(device)
            BluetoothDevice.BOND_NONE -> pairingFailed()
        }
    }

    private fun paired(device: BluetoothDevice) {
        val name = FujifilmCamera.name(device)?.takeIf { it.isNotBlank() } ?: bondingName?.takeIf { it.isNotBlank() } ?: device.address
        bondingAddress = null
        bondingName = null
        nearby = nearby.filterNot { it.address.equals(device.address, ignoreCase = true) }
        FujifilmCamera.switchCamera(this, device.address, name, enable = true, auto = false)
        binding.cameraSwitch.isChecked = true
        Toast.makeText(this, getString(R.string.nearby_paired, name), Toast.LENGTH_LONG).show()
        refresh()
        showNearby()
    }

    private fun pairingFailed() {
        bondingAddress = null
        bondingName = null
        Toast.makeText(this, R.string.nearby_pair_failed, Toast.LENGTH_LONG).show()
        showNearby()
    }

    // endregion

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
        binding.autoSwitchCameraSwitch.isChecked = prefs.autoSwitchCamera
        refreshCacheStats()
        fillCameras()
        FujifilmCamera.refresh(this)
        updateState()
    }

    private fun fillCameras() {
        // With a single camera among the paired devices there is nothing to choose.
        if (FujifilmCamera.autoSelectSinglePaired(this)) {
            binding.cameraSwitch.isChecked = true
            if (FujifilmCamera.isWatched(this)) {
                CameraLinkService.start(this)
                CameraAutoConnect.startIfNeeded(this)
            }
        }
        val devices = FujifilmCamera.pairedDevices(this)
        bondedAddresses = devices.map { it.address }.toSet()
        binding.cameraList.setOnCheckedChangeListener(null)
        binding.cameraList.removeAllViews()
        devices.forEach { device ->
            val label = FujifilmCamera.name(device) ?: device.address
            val cached = prefs.wifiFor(device.address).isNotEmpty()
            val button = MaterialRadioButton(this).apply {
                id = View.generateViewId()
                text = if (cached) getString(R.string.camera_list_item_cached, label) else label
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
        val switched = FujifilmCamera.switchCamera(
            context = this,
            address = device.address,
            name = FujifilmCamera.name(device),
            enable = false,
            auto = false,
        )
        if (switched) refresh()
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
            android.widget.Toast.makeText(this, R.string.permission_companion_failed, Toast.LENGTH_LONG).show()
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
        const val NEARBY_SCAN_MS = 15_000L
        const val NEARBY_REDRAW_MS = 500L
    }
}
