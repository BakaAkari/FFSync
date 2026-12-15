package pl.mwgo.ffsync.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.net.toUri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import pl.mwgo.ffsync.CameraAutoConnect
import pl.mwgo.ffsync.CameraLinkService
import pl.mwgo.ffsync.CameraPhotos
import pl.mwgo.ffsync.CameraTransfer
import pl.mwgo.ffsync.Diagnostics
import pl.mwgo.ffsync.FujifilmCamera
import pl.mwgo.ffsync.NearbyDiscovery
import pl.mwgo.ffsync.Permissions
import pl.mwgo.ffsync.PhotoCacheManager
import pl.mwgo.ffsync.Prefs
import pl.mwgo.ffsync.R
import pl.mwgo.ffsync.bluetoothDevice
import pl.mwgo.ffsync.ui.screens.SettingsState
import java.util.concurrent.Executors
import kotlin.math.round

/**
 * Shared stateful controller backing [pl.mwgo.ffsync.ui.screens.FujiSettingsScreen] in both
 * the Settings tab of [pl.mwgo.ffsync.ShutterActivity] and standalone [pl.mwgo.ffsync.CameraActivity].
 * Must be instantiated during `onCreate` before `STARTED` so ActivityResultLaunchers register cleanly.
 */
class SettingsController(
    private val activity: ComponentActivity,
    private val onStateChanged: () -> Unit = {},
) {
    var state by mutableStateOf(SettingsState())
        private set

    private val prefs = Prefs(activity)
    private val main = Handler(Looper.getMainLooper())
    private val cacheExecutor = Executors.newSingleThreadExecutor { Thread(it, "settings-cache") }

    private var nearby = emptyList<NearbyDiscovery.DiscoveredDevice>()
    private var bondedAddresses = emptySet<String>()
    private var nearbyScan: ScanCallback? = null
    private var bondingAddress: String? = null
    private var bondingName: String? = null
    private var showAllNearby = false
    private var clearingCache = false
    private var redrawPending = false
    private var receiversRegistered = false

    private val nearbyTimeout = Runnable { stopNearbyScan() }
    private val redrawNearby = Runnable {
        redrawPending = false
        publishState()
    }

    private val bluetoothPermission =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            FujifilmCamera.watch(activity)
            refresh()
        }

    private val notificationPermission =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    private val locationPermission =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (Permissions.hasForegroundLocation(activity)) requestLocation() else refresh()
        }

    private val backgroundLocationPermission =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    private val companionLink =
        activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            FujifilmCamera.watch(activity)
            refresh()
        }

    private val linkReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            main.postDelayed({ refresh() }, 300)
        }
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.bluetoothDevice() ?: return
            if (!device.address.equals(bondingAddress, ignoreCase = true)) return
            val bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            val prev = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
            when {
                bond == BluetoothDevice.BOND_BONDED -> paired(device)
                bond == BluetoothDevice.BOND_NONE && prev == BluetoothDevice.BOND_BONDING -> pairingFailed()
            }
        }
    }

    fun onResume(autoScanNearby: Boolean = false) {
        if (!receiversRegistered) {
            ContextCompat.registerReceiver(
                activity,
                linkReceiver,
                IntentFilter().apply {
                    addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                    addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                },
                ContextCompat.RECEIVER_EXPORTED,
            )
            ContextCompat.registerReceiver(
                activity,
                bondReceiver,
                IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
            receiversRegistered = true
        }
        refresh()
        checkBonding()
        if (autoScanNearby && bondingAddress == null) startNearbyScan()
    }

    fun onPause() {
        if (receiversRegistered) {
            runCatching { activity.unregisterReceiver(linkReceiver) }
            runCatching { activity.unregisterReceiver(bondReceiver) }
            receiversRegistered = false
        }
        stopNearbyScan()
        main.removeCallbacksAndMessages(null)
    }

    fun onDestroy() {
        cacheExecutor.shutdownNow()
    }

    fun refresh() {
        if (FujifilmCamera.autoSelectSinglePaired(activity)) {
            if (FujifilmCamera.isWatched(activity)) {
                CameraLinkService.start(activity)
                CameraAutoConnect.startIfNeeded(activity)
            }
        }
        val devices = FujifilmCamera.pairedDevices(activity)
        bondedAddresses = devices.map { it.address }.toSet()
        publishState(pairedDevices = devices)
        refreshCacheStats()
        onStateChanged()
    }

    fun selectCamera(device: BluetoothDevice) {
        val switched = FujifilmCamera.switchCamera(
            context = activity,
            address = device.address,
            name = FujifilmCamera.name(device),
            enable = false,
            auto = false,
        )
        if (switched) refresh()
    }

    fun setAutoSwitch(enabled: Boolean) {
        prefs.autoSwitchCamera = enabled
        FujifilmCamera.watch(activity)
        onStateChanged()
    }

    fun setGeoEnabled(enabled: Boolean) {
        prefs.cameraGeoEnabled = enabled
        if (enabled && !Permissions.hasCameraLocation(activity)) requestLocation()
        restartLinkIfRunning()
        onStateChanged()
    }

    fun setGeoInterval(seconds: Int) {
        prefs.cameraGeoInterval = seconds
        restartLinkIfRunning()
        onStateChanged()
    }

    fun setRaw(enabled: Boolean) {
        prefs.cameraRaw = enabled
        onStateChanged()
    }

    fun setFastList(enabled: Boolean) {
        prefs.cameraFastList = enabled
        onStateChanged()
    }

    fun setGalleryFirst(enabled: Boolean) {
        prefs.openGalleryFirst = enabled
        onStateChanged()
    }

    fun setGalleryAutoConnect(enabled: Boolean) {
        prefs.galleryAutoConnect = enabled
        onStateChanged()
    }

    fun setCameraDeleteAllowed(enabled: Boolean) {
        prefs.cameraDeleteAllowed = enabled
        onStateChanged()
    }

    fun toggleNearbyScan() {
        if (nearbyScan != null) stopNearbyScan() else startNearbyScan()
    }

    fun setShowAllNearby(showAll: Boolean) {
        showAllNearby = showAll
        publishState()
    }

    fun clearImageCache() {
        if (clearingCache) return
        clearingCache = true
        publishState()
        val app = activity.applicationContext
        cacheExecutor.execute {
            val freed = runCatching { PhotoCacheManager.clearAll(app) }.getOrDefault(0L)
            val stats = runCatching { PhotoCacheManager.measure(app) }.getOrNull()
            main.post {
                clearingCache = false
                if (activity.isDestroyed) return@post
                state = state.copy(cacheStats = stats ?: state.cacheStats, clearingCache = false)
                val msg = if (freed > 0L) {
                    activity.getString(R.string.cache_cleared, CameraTransfer.formatBytes(freed))
                } else {
                    activity.getString(R.string.cache_cleared_empty)
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun requestBluetooth() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (hasBluetooth()) {
            openAppSettings()
        } else {
            bluetoothPermission.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN))
        }
    }

    fun requestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || Permissions.hasNotifications(activity)) {
            activity.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
            )
        } else {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun requestLocation() {
        when {
            Permissions.hasCameraLocation(activity) -> openAppSettings()
            !Permissions.hasForegroundLocation(activity) -> locationPermission.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                backgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }

    fun requestCompanion() {
        if (FujifilmCamera.hasCompanion(activity)) return
        val manager = activity.getSystemService(android.companion.CompanionDeviceManager::class.java) ?: return
        if (prefs.cameraAddress.isEmpty()) return
        val filter = android.companion.BluetoothDeviceFilter.Builder()
            .setAddress(prefs.cameraAddress.uppercase())
            .build()
        val request = android.companion.AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(true)
            .build()
        val pending = { sender: android.content.IntentSender ->
            companionLink.launch(IntentSenderRequest.Builder(sender).build())
        }
        val failed = { error: CharSequence? ->
            Log.w(Prefs.TAG, "Companion link failed: $error")
            Toast.makeText(activity, R.string.permission_companion_failed, Toast.LENGTH_LONG).show()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.associate(request, activity.mainExecutor, object : android.companion.CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: android.content.IntentSender) = pending(intentSender)
                override fun onAssociationCreated(associationInfo: android.companion.AssociationInfo) {
                    FujifilmCamera.watch(activity)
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

    @SuppressLint("MissingPermission")
    fun pairNearby(found: NearbyDiscovery.DiscoveredDevice) {
        if (bondingAddress != null || !Permissions.hasBluetoothConnect(activity)) return
        stopNearbyScan()
        val device = adapter()?.runCatching { getRemoteDevice(found.address) }?.getOrNull()
        bondingAddress = found.address
        bondingName = found.name
        val started = device != null && runCatching { device.createBond() }.getOrDefault(false)
        if (!started) {
            bondingAddress = null
            bondingName = null
            Toast.makeText(activity, R.string.nearby_pair_refused, Toast.LENGTH_LONG).show()
        }
        publishState()
    }

    fun copyDiagnostics() {
        val summary = diagnosticsSummary()
        val report = Diagnostics.report(activity, summary)
        val clipboard = activity.getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.section_diagnostics), report))
        Toast.makeText(activity, R.string.diagnostics_copied, Toast.LENGTH_SHORT).show()
    }

    fun hasBluetooth(): Boolean =
        Permissions.hasBluetoothConnect(activity) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || Permissions.hasBluetoothScan(activity))

    private fun adapter() = activity.getSystemService(BluetoothManager::class.java)?.adapter

    private fun openAppSettings() {
        activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${activity.packageName}".toUri()))
    }

    private fun restartLinkIfRunning() {
        if (CameraLinkService.running) {
            CameraLinkService.stop(activity)
            main.postDelayed({ FujifilmCamera.refresh(activity) }, 500)
        }
    }

    private fun refreshCacheStats() {
        if (clearingCache) return
        val app = activity.applicationContext
        cacheExecutor.execute {
            val stats = runCatching { PhotoCacheManager.measure(app) }.getOrNull() ?: return@execute
            main.post {
                if (!activity.isDestroyed && !clearingCache) {
                    state = state.copy(cacheStats = stats)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startNearbyScan() {
        if (nearbyScan != null || bondingAddress != null) return
        val scanner = adapter()?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (!hasBluetooth() || scanner == null) {
            publishState()
            return
        }
        bondedAddresses = FujifilmCamera.pairedDevices(activity).map { it.address }.toSet()
        nearby = emptyList()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                main.post { seen(this, result) }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                main.post { results.forEach { seen(this, it) } }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(Prefs.TAG, "Nearby scan failed with $errorCode")
                main.post { if (nearbyScan === this) stopNearbyScan() }
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        val started = runCatching { scanner.startScan(null, settings, callback) }
        if (started.isFailure) {
            Log.w(Prefs.TAG, "Nearby scan did not start", started.exceptionOrNull())
            publishState()
            return
        }
        nearbyScan = callback
        main.removeCallbacks(nearbyTimeout)
        main.postDelayed(nearbyTimeout, NEARBY_SCAN_MS)
        publishState()
    }

    @SuppressLint("MissingPermission")
    private fun stopNearbyScan() {
        main.removeCallbacks(nearbyTimeout)
        val callback = nearbyScan ?: return
        nearbyScan = null
        runCatching { if (hasBluetooth()) adapter()?.bluetoothLeScanner?.stopScan(callback) }
        publishState()
    }

    private fun seen(callback: ScanCallback, result: ScanResult) {
        if (nearbyScan !== callback) return
        val name = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() } ?: FujifilmCamera.name(result.device)
        val device = NearbyDiscovery.DiscoveredDevice(result.device.address, name, result.rssi, System.currentTimeMillis())
        nearby = NearbyDiscovery.merge(nearby, device, bondedAddresses)
        if (!redrawPending) {
            redrawPending = true
            main.postDelayed(redrawNearby, NEARBY_REDRAW_MS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun checkBonding() {
        val address = bondingAddress ?: return
        if (!Permissions.hasBluetoothConnect(activity)) return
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
        FujifilmCamera.switchCamera(activity, device.address, name, enable = true, auto = false)
        Toast.makeText(activity, activity.getString(R.string.nearby_paired, name), Toast.LENGTH_LONG).show()
        refresh()
    }

    private fun pairingFailed() {
        bondingAddress = null
        bondingName = null
        Toast.makeText(activity, R.string.nearby_pair_failed, Toast.LENGTH_LONG).show()
        publishState()
    }

    private fun publishState(pairedDevices: List<BluetoothDevice> = state.pairedDevices) {
        state = state.copy(
            pairedDevices = pairedDevices,
            nearbyDevices = nearby,
            scanningNearby = nearbyScan != null,
            showAllNearby = showAllNearby,
            bondingAddress = bondingAddress,
            bluetoothOn = adapter()?.isEnabled == true,
            hasBluetoothPerm = hasBluetooth(),
            hasNotificationsPerm = Permissions.hasNotifications(activity),
            hasLocationPerm = Permissions.hasCameraLocation(activity),
            hasForegroundLocationOnly = Permissions.hasForegroundLocation(activity),
            hasCompanion = FujifilmCamera.hasCompanion(activity),
            clearingCache = clearingCache,
        )
    }

    private fun diagnosticsSummary(): String {
        val none = activity.getString(R.string.diagnostics_none)
        val bluetooth = activity.getString(
            when {
                CameraLinkService.instance?.ready == true -> R.string.diagnostics_bluetooth_ready
                CameraLinkService.running -> R.string.diagnostics_bluetooth_connecting
                else -> R.string.diagnostics_bluetooth_off
            },
        )
        val fix = Diagnostics.lastFix?.let { fix ->
            val age = Diagnostics.ageSeconds(fix)
            val provider = fix.provider ?: "?"
            val accuracy = round(fix.accuracyM).toInt()
            if (age < 120) activity.getString(R.string.diagnostics_location_seconds, provider, accuracy, age.toInt())
            else activity.getString(R.string.diagnostics_location_minutes, provider, accuracy, (age / 60).toInt())
        } ?: none
        val wifi = when (val s = CameraPhotos.state) {
            is CameraPhotos.State.Idle -> activity.getString(R.string.diagnostics_wifi_idle)
            is CameraPhotos.State.Busy -> s.detail ?: activity.getString(s.step)
            is CameraPhotos.State.Ready -> activity.getString(R.string.diagnostics_wifi_ready)
            is CameraPhotos.State.Failed -> s.reason
        }
        val transfer = CameraPhotos.progress?.let {
            activity.getString(R.string.diagnostics_transfer_file, it.filename, it.fileIndex + 1, it.fileCount, CameraTransfer.describe(it))
        } ?: none
        return listOf(
            activity.getString(R.string.diagnostics_bluetooth, bluetooth),
            activity.getString(R.string.diagnostics_location, fix),
            activity.getString(R.string.diagnostics_wifi, wifi),
            activity.getString(R.string.diagnostics_transfer, transfer),
        ).joinToString("\n")
    }

    private companion object {
        const val NEARBY_SCAN_MS = 15_000L
        const val NEARBY_REDRAW_MS = 500L
    }
}
