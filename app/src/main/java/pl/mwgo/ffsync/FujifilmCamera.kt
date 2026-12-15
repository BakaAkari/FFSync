package pl.mwgo.ffsync

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat

/** Which paired devices are Fujifilm cameras, by the names the cameras give themselves. */
object FujifilmNames {
    // X-E5, X-T50, X-S20, X-H2S, X-Pro3, X-M5, X100VI, GFX100S II, ...; while pairing
    // some bodies give the maker first, "FUJIFILM GFX100S II", and older ones "FinePix".
    private val pattern = Regex("^(X-[A-Z]|X\\d|GFX|FUJIFILM|FINEPIX)", RegexOption.IGNORE_CASE)
    // Official XApp enforces [A-Za-z0-9*,-./:=_] up to 26 chars for both BLE DEVICE_NAME
    // (85B9163E) and PTP/IP Init_Command_Request; spaces or non-ASCII (e.g. Chinese)
    // characters cause GFX100S II firmware to silently ignore Init_Command_Request.
    private val disallowedPhoneChars = Regex("[^A-Za-z0-9*,\\-./:=_]+")
    private const val MAX_PHONE_NAME_LENGTH = 26
    private const val FALLBACK_PHONE_NAME = "FFSync"

    fun looksLikeCamera(name: String?): Boolean = name != null && pattern.containsMatchIn(name.trim())

    /**
     * Normalises a phone name to Fujifilm's ASCII terminal-name charset (`[A-Za-z0-9*,-./:=_]`,
     * max 26 chars), falling back to [fallbackModel] and then `"FFSync"` when the primary name
     * contains fewer than two ASCII alphanumeric characters (e.g. a purely non-Latin name).
     */
    fun sanitizePhoneName(raw: String?, fallbackModel: String? = null): String {
        fun clean(value: String?): String = value.orEmpty()
            .trim()
            .replace(disallowedPhoneChars, "-")
            .trim('-')
            .take(MAX_PHONE_NAME_LENGTH)
            .trimEnd('-')

        fun usable(value: String): Boolean =
            value.count { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' } >= 2

        val primary = clean(raw)
        if (usable(primary)) return primary
        val model = clean(fallbackModel)
        if (usable(model)) return model
        return FALLBACK_PHONE_NAME
    }
}

/**
 * Tells when any watched Fujifilm camera is on, with or without FUJIFILM XApp,
 * and coordinates clean manual and automatic switching between paired bodies.
 *
 * A camera that is switched on advertises over Bluetooth LE, which is what XApp
 * scans for before it connects. A background scan matching the active camera
 * (and, when auto-switch is enabled, all other paired Fujifilm cameras) reports
 * here when advertising starts and stops, even with nothing of this app running.
 */
object FujifilmCamera {

    /** Called on the main thread whenever the active camera changes (manual or auto-switch). */
    var onCameraChanged: ((address: String, name: String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var pendingRestart: Runnable? = null

    @Volatile
    private var lastAutoSwitchMs = 0L

    /**
     * Whether the camera at [address] (defaults to the active camera) is this
     * app's companion device. Only that lets the link start from the background,
     * when the scan sees the camera switched on.
     */
    fun hasCompanion(context: Context, address: String = Prefs(context).cameraAddress): Boolean {
        if (address.isEmpty()) return false
        val manager = context.getSystemService(android.companion.CompanionDeviceManager::class.java) ?: return false
        return runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                manager.myAssociations.any { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }
            } else {
                @Suppress("DEPRECATION") manager.associations.any { it.equals(address, ignoreCase = true) }
            }
        }.getOrDefault(false)
    }

    /** Where the camera's photos are imported to, "Pictures/X-E5/". */
    fun picturesFolder(context: Context): String =
        "Pictures/${Prefs(context).cameraName.ifEmpty { context.getString(R.string.camera_default_name) }}/"

    /** For a raw the pictures collection will not take. */
    fun downloadsFolder(context: Context): String =
        "Download/${Prefs(context).cameraName.ifEmpty { context.getString(R.string.camera_default_name) }}/"

    /** How the camera knows this phone: written at every connection and sent when joining its Wi-Fi. */
    fun phoneName(context: Context): String = FujifilmNames.sanitizePhoneName(
        raw = android.provider.Settings.Global.getString(context.contentResolver, android.provider.Settings.Global.DEVICE_NAME),
        fallbackModel = android.os.Build.MODEL,
    )

    fun hasBluetooth(context: Context): Boolean =
        context.getSystemService(BluetoothManager::class.java)?.adapter != null

    /** Paired devices, cameras first, then by name. Empty without the permission. */
    @SuppressLint("MissingPermission")
    fun pairedDevices(context: Context): List<BluetoothDevice> {
        if (!Permissions.hasBluetoothConnect(context)) return emptyList()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        return bonded.sortedWith(
            compareByDescending<BluetoothDevice> { FujifilmNames.looksLikeCamera(name(it)) }
                .thenBy { name(it)?.lowercase() ?: it.address }
        )
    }

    /** Paired devices that match Fujifilm camera naming. */
    fun pairedCameras(context: Context): List<BluetoothDevice> =
        pairedDevices(context).filter { FujifilmNames.looksLikeCamera(name(it)) }

    /**
     * All Bluetooth addresses currently watched for power-on: the active camera,
     * plus all other paired Fujifilm cameras when auto-switch is enabled.
     */
    fun watchTargets(context: Context): List<String> {
        val prefs = Prefs(context)
        return MultiCameraPolicy.watchAddresses(
            activeAddress = prefs.cameraAddress,
            pairedCameraAddresses = pairedCameras(context).map { it.address },
            autoSwitchEnabled = prefs.autoSwitchCamera,
        )
    }

    @SuppressLint("MissingPermission")
    fun name(device: BluetoothDevice): String? = runCatching { device.name }.getOrNull()

    /** Whether [address] (defaults to the active camera) has a Bluetooth LE link right now. */
    @SuppressLint("MissingPermission")
    fun isConnected(context: Context, address: String = Prefs(context).cameraAddress): Boolean {
        if (address.isEmpty() || !Permissions.hasBluetoothConnect(context)) return false
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return false
        val connected = runCatching { manager.getConnectedDevices(BluetoothProfile.GATT) }.getOrDefault(emptyList())
        return connected.any { it.address.equals(address, ignoreCase = true) }
    }

    fun isOn(context: Context): Boolean =
        Prefs(context).cameraNearby || isConnected(context) || CameraPhotos.active

    /**
     * Switches the active camera cleanly: closes any previous Wi-Fi session,
     * updates the active camera in [Prefs], re-arms background watching,
     * restarts [CameraLinkService] on the new camera, and notifies UI listeners.
     */
    fun switchCamera(
        context: Context,
        address: String,
        name: String?,
        enable: Boolean = false,
        auto: Boolean = false,
    ): Boolean {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val normalized = MultiCameraPolicy.normalizeAddress(address)
        if (normalized.isEmpty()) return false
        val resolvedName = name?.takeIf { it.isNotBlank() }
            ?: pairedDevices(app).firstOrNull { it.address.equals(normalized, ignoreCase = true) }?.let(::name)
            ?: prefs.knownNameFor(normalized).takeIf { it.isNotBlank() }
            ?: normalized

        if (normalized.equals(prefs.cameraAddress, ignoreCase = true)) {
            if (resolvedName != prefs.cameraName && resolvedName.isNotBlank()) {
                prefs.cameraName = resolvedName
            }
            return false
        }
        if (auto && CameraPhotos.downloading) return false

        // Release any Wi-Fi / PTP session held by the previous body before switching.
        if (CameraPhotos.active) CameraPhotos.close()
        CameraAutoConnect.stop()
        hide(app)
        pendingRestart?.let(main::removeCallbacks)
        pendingRestart = null

        prefs.cameraAddress = normalized
        prefs.cameraName = resolvedName
        if (enable) prefs.cameraEnabled = true
        if (auto) {
            lastAutoSwitchMs = SystemClock.elapsedRealtime()
            prefs.setNearbyFor(normalized, true)
            prefs.setLastSeenFor(normalized, System.currentTimeMillis())
        }
        Diagnostics.note("Switched active camera to $resolvedName (${if (auto) "auto" else "manual"})")
        watch(app)

        val startNew = Runnable {
            pendingRestart = null
            if (isWatched(app)) {
                CameraLinkService.start(app)
                CameraAutoConnect.startIfNeeded(app)
            }
        }
        if (CameraLinkService.running) {
            CameraLinkService.stop(app)
            pendingRestart = startNew
            main.postDelayed(startNew, LINK_RESTART_MS)
        } else {
            startNew.run()
        }

        main.post { onCameraChanged?.invoke(normalized, resolvedName) }
        return true
    }

    /**
     * Processes a power-on / power-off sighting from BLE background scan,
     * foreground scan, CompanionDeviceService, or ACL connect/disconnect.
     * Updates that specific camera's presence state and auto-switches if eligible.
     */
    fun handleCameraSighting(
        context: Context,
        address: String,
        rawName: String?,
        nearby: Boolean,
    ): Boolean {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val normalized = MultiCameraPolicy.normalizeAddress(address)
        if (normalized.isEmpty()) return false

        val paired = pairedDevices(app).firstOrNull { it.address.equals(normalized, ignoreCase = true) }
        val resolvedName = rawName?.takeIf { it.isNotBlank() }
            ?: paired?.let(::name)?.takeIf { it.isNotBlank() }
            ?: prefs.knownNameFor(normalized).takeIf { it.isNotBlank() }
            ?: normalized

        if (resolvedName != normalized) prefs.setKnownNameFor(normalized, resolvedName)
        prefs.setNearbyFor(normalized, nearby)
        prefs.setLastSeenFor(normalized, System.currentTimeMillis())

        if (normalized.equals(prefs.cameraAddress, ignoreCase = true)) {
            Log.i(Prefs.TAG, "Camera $resolvedName ${if (nearby) "on" else "gone"}")
            refresh(app)
            return false
        }

        val isPairedCamera = paired != null && FujifilmNames.looksLikeCamera(resolvedName)
        if (!nearby || !isPairedCamera) return false

        val shouldSwitch = MultiCameraPolicy.shouldAutoSwitch(
            autoSwitchEnabled = prefs.autoSwitchCamera,
            cameraEnabled = prefs.cameraEnabled,
            activeAddress = prefs.cameraAddress,
            candidateAddress = normalized,
            candidateIsPairedCamera = true,
            activeBleReady = CameraLinkService.instance?.ready == true,
            wifiActive = CameraPhotos.active,
            sequenceRunning = CameraLinkService.currentSequenceState() is ShutterSequence.State.Running,
            nowMs = SystemClock.elapsedRealtime(),
            lastAutoSwitchMs = lastAutoSwitchMs,
        )
        if (!shouldSwitch) {
            Log.i(Prefs.TAG, "Paired camera $resolvedName powered on, keeping active ${prefs.cameraName}")
            return false
        }
        return switchCamera(app, normalized, resolvedName, auto = true)
    }

    /**
     * Brings the notification, and the link that sends the location and time,
     * in line with what is known about the camera now.
     */
    fun refresh(context: Context, startLink: Boolean = true) {
        if (isWatched(context) && isOn(context)) {
            val linked = CameraLinkService.running ||
                (startLink && Permissions.hasBluetoothConnect(context) && CameraLinkService.start(context))
            if (!linked) show(context)
        } else {
            hide(context)
            if (CameraLinkService.running) CameraLinkService.stop(context)
        }
    }

    /**
     * With no camera chosen yet and exactly one Fujifilm camera among the paired
     * devices, that one is chosen and watched, so the first start connects
     * without a trip to the settings. Choosing it is the user's intent to talk
     * to it, so communication is switched on with it.
     */
    fun autoSelectSinglePaired(context: Context): Boolean {
        val prefs = Prefs(context)
        if (prefs.cameraAddress.isNotEmpty() || !Permissions.hasBluetoothConnect(context)) return false
        val camera = pairedDevices(context).singleOrNull { FujifilmNames.looksLikeCamera(name(it)) } ?: return false
        prefs.cameraAddress = camera.address
        prefs.cameraName = name(camera).orEmpty()
        prefs.cameraEnabled = true
        Log.i(Prefs.TAG, "Chose the only paired camera ${prefs.cameraName} ${prefs.cameraAddress}")
        watch(context)
        return true
    }

    /**
     * Starts the background scan for the watched cameras, or stops it when the
     * feature is off. The system keeps it across the app's death but not across
     * a reboot or an update, which call this again.
     */
    @SuppressLint("MissingPermission")
    fun watch(context: Context) {
        val prefs = Prefs(context)
        val scanner = scanner(context)
        val intent = scanIntent(context)
        if (scanner != null && Permissions.hasBluetoothScan(context)) {
            runCatching { scanner.stopScan(intent) }
        }
        // A live link says the camera is on whatever the scan has yet to report.
        if (!isConnected(context) && CameraLinkService.instance?.ready != true) prefs.cameraNearby = false
        val targets = watchTargets(context)
        if (isWatched(context) && targets.isNotEmpty() && scanner != null && Permissions.hasBluetoothScan(context)) {
            val filters = targets.map { addr -> ScanFilter.Builder().setDeviceAddress(addr).build() }
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH or ScanSettings.CALLBACK_TYPE_MATCH_LOST)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
                .build()
            val result = runCatching { scanner.startScan(filters, settings, intent) }
            Log.i(Prefs.TAG, "Watching ${targets.size} camera(s) $targets: ${result.getOrNull() ?: result.exceptionOrNull()}")
        }
        observe(context, targets)
        refresh(context)
    }

    /**
     * Has the system tell CameraPresenceService when any watched companion camera
     * comes into range or goes, and stops observing un-watched devices.
     */
    private fun observe(context: Context, targets: List<String> = watchTargets(context)) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
        val manager = context.getSystemService(android.companion.CompanionDeviceManager::class.java) ?: return
        val watched = isWatched(context)
        val targetSet = targets.map(MultiCameraPolicy::normalizeAddress).toSet()
        companions(manager).forEach { (id, mac) ->
            val camera = watched && MultiCameraPolicy.normalizeAddress(mac) in targetSet
            val result = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.BAKLAVA && id != null) {
                    val request = android.companion.ObservingDevicePresenceRequest.Builder().setAssociationId(id).build()
                    if (camera) manager.startObservingDevicePresence(request) else manager.stopObservingDevicePresence(request)
                } else {
                    @Suppress("DEPRECATION")
                    if (camera) manager.startObservingDevicePresence(mac) else manager.stopObservingDevicePresence(mac)
                }
            }
            if (camera) Log.i(Prefs.TAG, "System watching for $mac: ${result.exceptionOrNull() ?: "ok"}")
        }
    }

    /** This app's associated devices, by association id (from Android 13) and address. */
    private fun companions(manager: android.companion.CompanionDeviceManager): List<Pair<Int?, String>> =
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                manager.myAssociations.mapNotNull { info -> info.deviceMacAddress?.let { info.id to it.toString() } }
            } else {
                @Suppress("DEPRECATION") manager.associations.map { null to it }
            }
        }.getOrDefault(emptyList())

    /** The address of the associated device the system reports by its id. */
    fun companionAddress(context: Context, associationId: Int): String? {
        val manager = context.getSystemService(android.companion.CompanionDeviceManager::class.java) ?: return null
        return companions(manager).firstOrNull { it.first == associationId }?.second
    }

    private fun scanner(context: Context): BluetoothLeScanner? =
        context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner

    private fun scanIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_SCAN,
        Intent(context, FujifilmCameraReceiver::class.java).setAction(ACTION_SCAN),
        // Mutable because the system adds the scan results to it.
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

    fun isWatched(context: Context): Boolean {
        val prefs = Prefs(context)
        return prefs.cameraEnabled && prefs.cameraAddress.isNotEmpty() && Permissions.hasBluetoothConnect(context)
    }

    /**
     * Whether looking for the camera's Wi-Fi is worth it: only a camera seen
     * lately may still be waiting on its network. Android counts every Wi-Fi
     * scan as a use of the location, so it is not done on a guess.
     */
    fun mayBeOnWifi(context: Context): Boolean {
        val prefs = Prefs(context)
        return isWatched(context) && prefs.cameraWifi.isNotEmpty() &&
            System.currentTimeMillis() - prefs.cameraLastSeen < WIFI_RECENT_MS
    }

    private const val WIFI_RECENT_MS = 10 * 60_000L

    @SuppressLint("MissingPermission")
    fun wifiVisible(context: Context): Boolean {
        val ssid = Prefs(context).cameraWifi.substringBefore('\n').takeIf { it.isNotEmpty() } ?: return false
        if (!Permissions.hasForegroundLocation(context)) return false
        val wifi = context.getSystemService(android.net.wifi.WifiManager::class.java) ?: return false
        val now = android.os.SystemClock.elapsedRealtime() * 1000
        return runCatching {
            @Suppress("DEPRECATION")
            wifi.scanResults.any { it.SSID == ssid && now - it.timestamp < WIFI_FRESH_US }
        }.getOrDefault(false)
    }

    private const val WIFI_FRESH_US = 300_000_000L

    fun show(context: Context, text: String = context.getString(R.string.camera_notification_text)) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val notification = notification(context, text)
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.w(Prefs.TAG, "Could not show the camera notification", it) }
    }

    /** The one camera notification, whether shown on its own or by the link service. */
    fun notification(context: Context, text: String): android.app.Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        createChannel(context, manager)
        val camera = Prefs(context).cameraName.ifEmpty { context.getString(R.string.camera_default_name) }
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentTitle(context.getString(R.string.camera_notification_title, camera))
            .setContentText(text)
            .setContentIntent(openIntent(context))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOngoing(true)
            // Not marked silent: Android hides the status bar icon of a silent
            // notification. The channel itself makes no sound.
            .setOnlyAlertOnce(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .build()
    }

    fun hide(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    private fun createChannel(context: Context, manager: NotificationManager) {
        val channel = NotificationChannel(
            CHANNEL,
            context.getString(R.string.camera_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.camera_channel_description)
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun openIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_OPEN,
        Intent(context, ShutterActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun openXApp(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(XAPP_PACKAGE) ?: return false
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    const val CHANNEL = "fujifilm_camera"
    /** Of the installed app, not of the code: a debug build beside the release gets its own scan results. */
    const val ACTION_SCAN = BuildConfig.APPLICATION_ID + ".CAMERA_SCAN"
    private const val REQUEST_SCAN = 41
    const val NOTIFICATION_ID = 40
    private const val REQUEST_OPEN = 40
    private const val LINK_RESTART_MS = 500L
    private const val XAPP_PACKAGE = "com.fujifilm.xapp"
}

/**
 * The system's connect and disconnect broadcasts for any Bluetooth device. They
 * are among the few that still reach a receiver declared in the manifest, so the
 * notification follows the camera even when nothing of this app is running.
 */
class FujifilmCameraReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            FujifilmCamera.ACTION_SCAN -> scanned(context, intent)
            BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> linked(context, intent)
        }
    }

    private fun scanned(context: Context, intent: Intent) {
        val error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0)
        if (error != 0) {
            Log.w(Prefs.TAG, "Camera scan failed with $error")
            return
        }
        val type = intent.getIntExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, 0)
        val nearby = type and ScanSettings.CALLBACK_TYPE_MATCH_LOST == 0
        val results = scanResults(intent)
        if (results.isEmpty()) {
            val prefs = Prefs(context)
            if (prefs.cameraAddress.isNotEmpty()) {
                FujifilmCamera.handleCameraSighting(context, prefs.cameraAddress, prefs.cameraName, nearby)
            }
            return
        }
        results.forEach { result ->
            val record = result.scanRecord
            Log.i(
                Prefs.TAG,
                "Camera scan type $type: ${result.device.address} rssi ${result.rssi} " +
                    "services ${record?.serviceUuids} data ${record?.manufacturerSpecificData}",
            )
            val advertisedName = record?.deviceName?.takeIf { it.isNotBlank() } ?: FujifilmCamera.name(result.device)
            FujifilmCamera.handleCameraSighting(context, result.device.address, advertisedName, nearby)
        }
    }

    private fun linked(context: Context, intent: Intent) {
        val device = intent.bluetoothDevice() ?: return
        val prefs = Prefs(context)
        val addr = MultiCameraPolicy.normalizeAddress(device.address)
        val watchedTargets = FujifilmCamera.watchTargets(context)
        if (addr !in watchedTargets && !addr.equals(prefs.cameraAddress, ignoreCase = true)) return
        val connected = intent.action == BluetoothDevice.ACTION_ACL_CONNECTED
        val deviceName = FujifilmCamera.name(device)
        Log.i(Prefs.TAG, "Camera ${deviceName ?: addr} ${if (connected) "connected" else "disconnected"}")
        // Switched off while connected, the camera never advertised to say it
        // was gone, so the link going down is what says it.
        FujifilmCamera.handleCameraSighting(context, addr, deviceName, nearby = connected)
    }

    private fun scanResults(intent: Intent): List<ScanResult> =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
        }.orEmpty()
}

fun Intent.bluetoothDevice(): BluetoothDevice? =
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    } else {
        @Suppress("DEPRECATION") getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
    }
