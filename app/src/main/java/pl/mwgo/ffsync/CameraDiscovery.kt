package pl.mwgo.ffsync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/** Unpaired devices seen by the settings screen's scan: kept, merged and ordered without Android. */
object NearbyDiscovery {

    data class DiscoveredDevice(val address: String, val name: String?, val rssi: Int, val lastSeenMs: Long) {
        val isCamera: Boolean get() = FujifilmNames.looksLikeCamera(name)
    }

    private val order: Comparator<DiscoveredDevice> =
        compareByDescending<DiscoveredDevice> { it.isCamera }
            .thenByDescending { it.rssi }
            .thenBy { it.name?.trim()?.lowercase().orEmpty().ifEmpty { "" } }
            .thenBy { it.address.uppercase() }

    /**
     * [incoming] added to [existing], or replacing the entry with its address.
     * A packet without the name (an advertisement whose scan response carried it)
     * keeps the name already known. Paired devices are left out: they are listed apart.
     */
    fun merge(
        existing: List<DiscoveredDevice>,
        incoming: DiscoveredDevice,
        bondedAddresses: Set<String>,
    ): List<DiscoveredDevice> {
        val bonded = bondedAddresses.any { it.equals(incoming.address, ignoreCase = true) }
        val others = existing.filterNot { it.address.equals(incoming.address, ignoreCase = true) }
        if (bonded) return others.sortedWith(order)
        val previous = existing.firstOrNull { it.address.equals(incoming.address, ignoreCase = true) }
        val name = incoming.name?.takeIf { it.isNotBlank() } ?: previous?.name?.takeIf { it.isNotBlank() }
        return (others + incoming.copy(name = name)).sortedWith(order)
    }

    /** Only the cameras, or with [includeOthers] every device with a name, cameras first. */
    fun visible(all: List<DiscoveredDevice>, includeOthers: Boolean): List<DiscoveredDevice> =
        all.filter { it.isCamera || (includeOthers && !it.name.isNullOrBlank()) }.sortedWith(order)

    /** Signal strength as one to four bars. */
    fun signalBars(rssi: Int): Int = when {
        rssi >= -60 -> 4
        rssi >= -70 -> 3
        rssi >= -80 -> 2
        else -> 1
    }

    fun formatRssi(rssi: Int): String = "$rssi dBm"
}

/**
 * Decides whether entering the gallery should automatically join the camera's
 * Wi-Fi in fast browse/thumbnail mode (listing + lightweight EXIF previews,
 * without bulk-downloading full originals). Pure Kotlin so every guard is
 * unit-tested on the JVM.
 */
object GalleryAutoConnect {

    fun shouldConnect(
        autoConnectEnabled: Boolean,
        cameraEnabled: Boolean,
        cameraConfigured: Boolean,
        bleReady: Boolean,
        savedWifiVisible: Boolean,
        wifiAlreadyActive: Boolean,
        alreadyTriedThisVisit: Boolean,
        userDisconnected: Boolean,
        sequenceRunning: Boolean,
        syncOnOpen: Boolean,
    ): Boolean =
        autoConnectEnabled &&
            cameraEnabled &&
            cameraConfigured &&
            (bleReady || savedWifiVisible) &&
            !wifiAlreadyActive &&
            !alreadyTriedThisVisit &&
            !userDisconnected &&
            !sequenceRunning &&
            !syncOnOpen
}

/**
 * While a screen of the app is open, looks hard for the active camera (and, when
 * auto-switch is enabled, other paired Fujifilm cameras) and connects the moment
 * one is found. The background scan is cheap but slow, and some phones deliver
 * it late or never; this one runs only in the foreground, for a few seconds, and
 * stops as soon as the link is up.
 */
@SuppressLint("MissingPermission")
object CameraAutoConnect {

    @Volatile
    var searching: Boolean = false
        private set

    /** Called on the main thread when [searching] changes or a camera is found. */
    var onStateChange: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var callback: ScanCallback? = null
    private var appContext: Context? = null
    private var lastDirectProbeMs = Long.MIN_VALUE / 2
    private val timeout = Runnable {
        Log.i(Prefs.TAG, "Foreground camera scan timed out")
        stop()
    }

    fun startIfNeeded(context: Context) {
        val app = context.applicationContext
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        val eligible = FujifilmCamera.isWatched(app) && CameraLinkService.instance?.ready != true &&
            !CameraPhotos.active && adapter?.isEnabled == true
        if (!eligible) {
            stop()
            return
        }
        appContext = app
        // The camera may already be on yet silent, held by another link: a connection reaches it anyway.
        val now = SystemClock.elapsedRealtime()
        if (!CameraLinkService.running) {
            if (now - lastDirectProbeMs >= DIRECT_PROBE_COOLDOWN_MS) {
                lastDirectProbeMs = now
                CameraLinkService.start(app)
            }
        } else {
            CameraLinkService.instance?.wakeNow()
        }
        if (callback != null) return
        val scanner = adapter?.bluetoothLeScanner ?: return
        if (!Permissions.hasBluetoothScan(app)) return
        val targets = FujifilmCamera.watchTargets(app)
        if (targets.isEmpty()) return
        val filters = targets.map { addr -> ScanFilter.Builder().setDeviceAddress(addr).build() }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        val scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                main.post { found(this, result) }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.firstOrNull()?.let { result -> main.post { found(this, result) } }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(Prefs.TAG, "Foreground camera scan failed with $errorCode")
                main.post { if (callback === this) stop() }
            }
        }
        val started = runCatching { scanner.startScan(filters, settings, scan) }
        if (started.isFailure) {
            Log.w(Prefs.TAG, "Foreground camera scan did not start", started.exceptionOrNull())
            return
        }
        callback = scan
        searching = true
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, FOREGROUND_SCAN_MS)
        Log.i(Prefs.TAG, "Foreground scan for $targets")
        onStateChange?.invoke()
    }

    /** Only the scan still running reports: a late result from a stopped one is dropped. */
    private fun found(scan: ScanCallback, result: ScanResult) {
        if (callback !== scan) return
        val app = appContext ?: return
        val prefs = Prefs(app)
        val addr = MultiCameraPolicy.normalizeAddress(result.device.address)
        val advertisedName = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
            ?: FujifilmCamera.name(result.device)
        Log.i(Prefs.TAG, "Foreground scan found $addr ($advertisedName) rssi ${result.rssi}")

        if (addr.equals(prefs.cameraAddress, ignoreCase = true)) {
            prefs.setNearbyFor(addr, true)
            prefs.setLastSeenFor(addr, System.currentTimeMillis())
            stop()
            val service = CameraLinkService.instance
            if (service != null) service.wakeNow() else CameraLinkService.start(app)
            onStateChange?.invoke()
        } else {
            val switched = FujifilmCamera.handleCameraSighting(app, addr, advertisedName, nearby = true)
            if (switched) {
                stop()
                onStateChange?.invoke()
            }
        }
    }

    fun stop() {
        main.removeCallbacks(timeout)
        val scan = callback
        callback = null
        if (scan != null) {
            val app = appContext
            runCatching {
                if (app != null && Permissions.hasBluetoothScan(app)) {
                    app.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(scan)
                }
            }
        }
        if (searching || scan != null) {
            searching = false
            onStateChange?.invoke()
        }
    }

    private const val DIRECT_PROBE_COOLDOWN_MS = 15_000L
    private const val FOREGROUND_SCAN_MS = 12_000L
}
