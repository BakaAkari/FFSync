package pl.mwgo.ffsync

import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.text.DateFormat
import java.util.Date
import java.util.TimeZone

/**
 * The link to the camera while it is switched on: the shutter button, and, when
 * enabled, the camera's location and clock kept right by writing the time and a
 * fresh location fix every configured interval. Runs only while the camera is
 * around; without it there is no connection, no write and no location request.
 *
 * The camera is told the same interval, and also asks for a location or the
 * time by notification; those are answered with what is already at hand.
 */
@SuppressLint("MissingPermission")
class CameraLinkService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var gatt: BluetoothGatt? = null
    private var connected = false
    private var attempts = 0
    private var lastFix: Location? = null
    private var lastSync: Long = 0
    private var lastSyncHadLocation = false
    /** Why the phone gives the camera no location, kept for the notification. */
    private var blocked: Blocked? = null
    private var locating: CancellationSignal? = null

    private val queue = ArrayDeque<() -> Boolean>()
    private var busy = false
    private val stuck = Runnable { Log.w(Prefs.TAG, "Camera did not answer, moving on"); done() }
    private val tick = Runnable { sync() }
    /** Coming back after the link dropped, see [lost]; cancelled by [wakeNow]. */
    private val reconnectLink = Runnable { if (gatt == null) connect() }
    /**
     * Some stacks take some 30 s to fail a connection to a camera that is off;
     * the "Connecting" notification should not hang on that long.
     */
    private val connectTimeout = Runnable {
        if (!connected && gatt != null) {
            Log.w(Prefs.TAG, "Camera did not connect within ${CONNECT_TIMEOUT_MS / 1000} s")
            lost(-1)
        }
    }
    private var inForeground = false
    /** A sync asked for by hand still waiting for its location fix. */
    private var syncingNow = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        running = true
        instance = this
        listenPassively()
    }

    /** Fixes other apps ask for, kept for the track at no cost to the battery. */
    private val passive = android.location.LocationListener { fix -> LocationTrack.add(this, fix) }

    private fun listenPassively() {
        if (!prefs.cameraGeoEnabled || !Permissions.hasCameraLocation(this)) return
        val manager = getSystemService(LocationManager::class.java) ?: return
        runCatching {
            manager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, PASSIVE_INTERVAL_MS, 0f, passive, Looper.getMainLooper())
        }.onFailure { Log.w(Prefs.TAG, "No passive location", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService wants its own startForeground, promoted already or not.
        startForegroundCompat(status(), promote = true)
        if (gatt == null) connect()
        return START_NOT_STICKY
    }

    /** Whether a shutter request would reach the camera right now. */
    val ready: Boolean get() = connected && characteristic(FujifilmGeo.SHOOTING_REQUEST) != null

    /**
     * The shutter button held down or let go, as XApp sends it: half way first,
     * then all the way down, or back to half way and then up. Held down, the
     * camera keeps shooting in its continuous or bulb mode.
     */
    fun shutter(pressed: Boolean) {
        val target = characteristic(FujifilmGeo.SHOOTING_REQUEST) ?: return
        val steps = if (pressed) listOf(FujifilmGeo.SHUTTER_HALF, FujifilmGeo.SHUTTER_FULL)
        else listOf(FujifilmGeo.SHUTTER_HALF, FujifilmGeo.SHUTTER_UP)
        steps.forEach { step -> enqueue { write(target, FujifilmGeo.shutter(step)) } }
    }

    // region Pro shutter: self-timer, bulb and intervalometer

    /** Tags the sequence's callbacks on [main], so they go without touching the link's own. */
    private val sequenceToken = Any()
    private val sequenceTimer = object : ShutterSequence.Timer {
        override fun now() = SystemClock.uptimeMillis()
        override fun schedule(delayMs: Long, task: () -> Unit) {
            main.postAtTime(task, sequenceToken, SystemClock.uptimeMillis() + delayMs)
        }
        override fun cancelAll() = main.removeCallbacksAndMessages(sequenceToken)
    }
    private val sequence = ShutterSequence.Driver(
        sequenceTimer,
        shutter = { pressed -> if (ready) shutter(pressed) },
        gate = {
            when {
                CameraPhotos.active -> ShutterSequence.FinishReason.WIFI_ACTIVE
                !ready -> ShutterSequence.FinishReason.DISCONNECTED
                else -> null
            }
        },
        onChange = { sequenceChanged(it) },
    )
    private var sequenceLock: PowerManager.WakeLock? = null
    /** The notification and the screen follow a running sequence once a second. */
    private val sequenceTick = object : Runnable {
        override fun run() {
            if (!sequence.running) return
            startForegroundCompat(status())
            onSequenceChange?.invoke()
            main.postDelayed(this, SEQUENCE_TICK_MS)
        }
    }

    val sequenceState: ShutterSequence.State get() = sequence.state

    /**
     * Runs [plan] here rather than in a screen, so it goes on with the screen off
     * or turned. False while the shutter cannot reach the camera.
     */
    fun startSequence(plan: ShutterSequence.Plan): Boolean {
        if (!ready || CameraPhotos.active) return false
        stopSequence()
        val timeout = ((plan.sanitized().estimatedTotalMs() ?: MAX_SEQUENCE_LOCK_MS) + 60_000L).coerceAtMost(MAX_SEQUENCE_LOCK_MS)
        sequenceLock = runCatching {
            getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FFSync:ProShutter")
                ?.apply { setReferenceCounted(false); acquire(timeout) }
        }.onFailure { Log.w(Prefs.TAG, "No wake lock for the sequence", it) }.getOrNull()
        Diagnostics.note("Pro shutter ${plan.mode} started")
        sequence.start(plan)
        return true
    }

    /** Lets go of a held shutter at once; [reason] is what the finished run reports. */
    fun stopSequence(reason: ShutterSequence.FinishReason = ShutterSequence.FinishReason.USER_STOPPED) {
        if (sequence.running) sequence.stop(reason)
    }

    /** Forgets the last run's summary, so the screens show the plan again. */
    fun clearSequenceResult() {
        sequence.reset()
        onSequenceChange?.invoke()
    }

    private fun sequenceChanged(state: ShutterSequence.State) {
        main.removeCallbacks(sequenceTick)
        if (state is ShutterSequence.State.Running) {
            main.postDelayed(sequenceTick, SEQUENCE_TICK_MS)
        } else {
            sequenceLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
            sequenceLock = null
            if (state is ShutterSequence.State.Finished) {
                Diagnostics.note("Pro shutter ${state.mode} finished: ${state.reason}, ${state.shotsCompleted} shot(s)")
            }
        }
        if (inForeground) startForegroundCompat(status())
        onSequenceChange?.invoke()
    }

    private fun sequenceStatus(state: ShutterSequence.State.Running): String {
        val clock = NdCalculator.formatClock(state.remainingMs)
        val plan = state.plan
        val count = if (plan.shotCount > 0) "${state.shotIndex}/${plan.shotCount}" else getString(R.string.pro_shot_nth, state.shotIndex)
        return when (state.phase) {
            ShutterSequence.Phase.COUNTDOWN -> when (plan.mode) {
                ShutterSequence.Mode.SELF_TIMER -> getString(R.string.pro_notify_countdown, clock)
                else -> getString(R.string.pro_notify_predelay, clock)
            }
            ShutterSequence.Phase.EXPOSING -> when (plan.mode) {
                ShutterSequence.Mode.SELF_TIMER -> getString(R.string.pro_notify_firing)
                ShutterSequence.Mode.BULB -> getString(
                    R.string.pro_notify_bulb,
                    NdCalculator.formatClock(state.phaseTotalMs - state.remainingMs, ceil = false),
                    NdCalculator.formatClock(state.phaseTotalMs),
                )
                ShutterSequence.Mode.INTERVAL -> getString(R.string.pro_notify_interval_exposing, count)
            }
            ShutterSequence.Phase.INTERVAL_WAIT -> getString(
                R.string.pro_notify_interval_wait, count, NdCalculator.formatExposure(((state.remainingMs + 999) / 1000).toInt()),
            )
        }
    }

    // endregion


    override fun onDestroy() {
        // Before the link goes: a held bulb is let go while the camera still hears it.
        stopSequence(if (ready) ShutterSequence.FinishReason.USER_STOPPED else ShutterSequence.FinishReason.DISCONNECTED)
        runCatching { getSystemService(LocationManager::class.java)?.removeUpdates(passive) }
        // Whoever waits for the Wi-Fi hears no now, not never.
        finishWifi(null)
        main.removeCallbacksAndMessages(null)
        locating?.cancel()
        gatt?.run { disconnect(); close() }
        gatt = null
        running = false
        if (instance === this) instance = null
        onChange?.invoke()
        // The camera may still be on: the plain notification takes over the same id.
        stopForeground(STOP_FOREGROUND_DETACH)
        inForeground = false
        FujifilmCamera.refresh(this, startLink = false)
        super.onDestroy()
    }

    private fun connect() {
        val device = getSystemService(BluetoothManager::class.java)?.adapter
            ?.runCatching { getRemoteDevice(prefs.cameraAddress) }?.getOrNull()
        if (device == null) {
            stopSelf()
            return
        }
        attempts++
        GeoLog.add(this, "Connecting to ${prefs.cameraName} for location and time, attempt $attempts")
        gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE)
        main.removeCallbacks(connectTimeout)
        main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                // A link given up on by connectTimeout may still report late.
                if (gatt !== this@CameraLinkService.gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    main.removeCallbacks(connectTimeout)
                    connected = true
                    attempts = 0
                    gatt.requestMtu(MTU)
                } else {
                    lost(status)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            main.post { gatt.discoverServices() }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            main.post { if (status == BluetoothGatt.GATT_SUCCESS) prepare() else lost(status) }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: android.bluetooth.BluetoothGattDescriptor, status: Int) {
            main.post {
                if (status == BluetoothGatt.GATT_SUCCESS && descriptor.characteristic.uuid == FujifilmGeo.AP_STATE) {
                    apStateSubscribed = true
                }
                done()
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(Prefs.TAG, "Camera refused ${characteristic.uuid}: $status")
                } else if (characteristic.uuid == FujifilmGeo.SHOOTING_REQUEST) {
                    Log.i(Prefs.TAG, "Camera took a shutter request")
                }
                done()
            }
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            main.post { read(characteristic, value) }
        }

        @Deprecated("Before Android 13")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            @Suppress("DEPRECATION") val value = characteristic.value ?: ByteArray(0)
            main.post { read(characteristic, value) }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            main.post { asked(characteristic, value) }
        }

        @Deprecated("Before Android 13")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            @Suppress("DEPRECATION") val value = characteristic.value ?: ByteArray(0)
            main.post { asked(characteristic, value) }
        }
    }

    /**
     * With location and time on: subscribes to the camera's requests, tells it
     * the interval, then the first sync.
     */
    private fun prepare() {
        prefs.cameraLastSeen = System.currentTimeMillis()
        introduce()
        // Pre-subscribe to AP_STATE once on connect so startWifi() can fire FUNCTION_LAUNCH_REQUEST immediately.
        characteristic(FujifilmGeo.AP_STATE)?.let { enqueue { subscribe(it) } }
        CameraPhotos.forgetFailure()
        // Found: the foreground search has nothing left to do.
        CameraAutoConnect.stop()
        onChange?.invoke()
        if (!prefs.cameraGeoEnabled) {
            Diagnostics.note("Connected to ${prefs.cameraName} for the shutter only")
            startForegroundCompat(status())
            return
        }
        GeoLog.add(this, "Connected to ${prefs.cameraName}, sending location and time every ${prefs.cameraGeoInterval} s")
        characteristic(FujifilmGeo.LOCATION_SYNC_STATE)?.let { enqueue { subscribe(it) } }
        characteristic(FujifilmGeo.DATE_SYNC_STATE)?.let { enqueue { subscribe(it) } }
        characteristic(FujifilmGeo.LOCATION_SYNC_SETTING)?.let { enqueue { gatt?.readCharacteristic(it) == true } }
        characteristic(FujifilmGeo.LOCATION_SYNC_CYCLE)?.let {
            enqueue { write(it, FujifilmGeo.interval(prefs.cameraGeoInterval)) }
        }
        sync()
    }

    /** What XApp sends before the camera obeys its shutter, see FujifilmGeo.IDENTIFICATION_NUMBER. */
    private fun introduce() {
        val phoneName = FujifilmCamera.phoneName(this)
        Diagnostics.note("Introduced to ${prefs.cameraName} as $phoneName")
        characteristic(FujifilmGeo.IDENTIFICATION_NUMBER)?.let { enqueue { gatt?.readCharacteristic(it) == true } }
        characteristic(FujifilmGeo.DEVICE_NAME)?.let { enqueue { write(it, FujifilmGeo.deviceName(phoneName)) } }
        characteristic(FujifilmGeo.APPLICATION_INFORMATION)?.let { enqueue { write(it, FujifilmGeo.XAPP_INFORMATION) } }
        characteristic(FujifilmGeo.POWER_KEY_STATE)?.let { enqueue { gatt?.readCharacteristic(it) == true } }
    }


    /** The camera's Wi-Fi, as it reports it once the access point is up. */
    data class Wifi(val ssid: String, val passphrase: String, val bssid: String)

    private var wifiWanted: ((Wifi?) -> Unit)? = null
    private var wifiApLaunched: (() -> Unit)? = null
    private var apStateSubscribed = false
    private var launchAttempts = 0
    private var wifiSsid = ""
    private var wifiPassphrase = ""
    private val wifiTimeout = Runnable { finishWifi(null) }

    /**
     * Asks the camera to start its access point for viewing its pictures, notifies
     * [onApLaunched] the instant the camera reports `AP_LAUNCHED (0x8001)` (so
     * Wi-Fi scanning can overlap the 3 GATT credential reads), and answers [result]
     * with the fresh credentials or null when the AP did not come up.
     */
    fun startWifi(onApLaunched: () -> Unit = {}, result: (Wifi?) -> Unit) {
        val launch = characteristic(FujifilmGeo.FUNCTION_LAUNCH_REQUEST)
        val state = characteristic(FujifilmGeo.AP_STATE)
        if (!connected || launch == null || state == null) {
            result(null)
            return
        }
        wifiWanted = result
        wifiApLaunched = onApLaunched
        main.postDelayed(wifiTimeout, WIFI_TIMEOUT_MS)
        Diagnostics.note("Asking ${prefs.cameraName} over Bluetooth to start its Wi-Fi")
        if (!apStateSubscribed) enqueue { subscribe(state) }
        launchAttempts = 0
        enqueue { write(launch, FujifilmGeo.shutter(FujifilmGeo.FUNCTION_IN_CAMERA_VIEWING)) }
    }

    private fun apState(value: ByteArray) {
        val state = FujifilmGeo.uint16(value)
        Diagnostics.note("Camera access point state 0x%04X".format(state))
        if (wifiWanted == null) return
        when (state) {
            FujifilmGeo.AP_LAUNCHED, FujifilmGeo.AP_LAUNCHED + 2 -> {
                listOf(
                    FujifilmGeo.WIFI_SSID, FujifilmGeo.WIFI_PASSPHRASE, FujifilmGeo.WIFI_MAC,
                ).forEach { uuid -> characteristic(uuid)?.let { enqueue { gatt?.readCharacteristic(it) == true } } }
                wifiApLaunched?.also { wifiApLaunched = null }?.invoke()
            }
            // Right after a session the camera may still be busy; XApp asks again too.
            FujifilmGeo.AP_FAILED -> {
                val launch = characteristic(FujifilmGeo.FUNCTION_LAUNCH_REQUEST)
                if (launch != null && ++launchAttempts < WIFI_LAUNCH_ATTEMPTS) {
                    main.postDelayed({
                        enqueue { write(launch, FujifilmGeo.shutter(FujifilmGeo.FUNCTION_IN_CAMERA_VIEWING)) }
                    }, WIFI_RETRY_MS)
                } else {
                    finishWifi(null)
                }
            }
        }
    }

    private fun finishWifi(wifi: Wifi?) {
        main.removeCallbacks(wifiTimeout)
        wifiApLaunched = null
        val result = wifiWanted ?: return
        wifiWanted = null
        result(wifi)
    }

    private fun read(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        when (characteristic.uuid) {
            FujifilmGeo.WIFI_SSID -> wifiSsid = FujifilmGeo.text(value)
            FujifilmGeo.WIFI_PASSPHRASE -> wifiPassphrase = FujifilmGeo.text(value)
            FujifilmGeo.WIFI_MAC -> {
                val bssid = FujifilmGeo.text(value).replace('-', ':')
                Diagnostics.note("Camera Wi-Fi $wifiSsid at $bssid")
                finishWifi(Wifi(wifiSsid, wifiPassphrase, bssid))
            }
            FujifilmGeo.IDENTIFICATION_NUMBER -> {
                val number = FujifilmGeo.identification(value)
                Log.i(Prefs.TAG, "Camera identification ${value.toHex()} -> ${number?.toHex()}")
                number?.let { queue.addFirst { write(characteristic, it) } }
            }
            FujifilmGeo.POWER_KEY_STATE -> Log.i(Prefs.TAG, "Camera power key state ${value.toHex()}")
        }
        if (characteristic.uuid == FujifilmGeo.LOCATION_SYNC_SETTING && value.firstOrNull()?.toInt() == 0) {
            // Off in the camera, it would ignore what is sent; this is the switch XApp turns on.
            Log.i(Prefs.TAG, "Turning the camera's location sync on")
            queue.addFirst { write(characteristic, byteArrayOf(1, 0)) }
        }
        done()
    }

    private fun ByteArray.toHex(): String = joinToString(" ") { "%02x".format(it) }

    private fun asked(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        when (characteristic.uuid) {
            FujifilmGeo.AP_STATE -> apState(value)
            FujifilmGeo.DATE_SYNC_STATE -> sendTime()
            FujifilmGeo.LOCATION_SYNC_STATE -> {
                val fix = lastFix?.takeIf { fresh(it) }
                if (fix == null) GeoLog.add(this, "Camera asked for a location, none fresh to send")
                fix?.let { sendLocation(it) }
            }
        }
    }

    /**
     * One round: the time at once, the location once a fix arrives. Meanwhile
     * the phone's last known place goes first if it is recent: a camera just
     * switched on would otherwise put its first photos where it was last told.
     */
    private fun sync(onDone: (() -> Unit)? = null) {
        main.removeCallbacks(tick)
        if (!connected) {
            syncingNow = false
            onDone?.invoke()
            return
        }
        sendTime()
        if (!prefs.cameraGeoEnabled) {
            // The clock alone, asked for by hand: no location and no next round.
            lastSync = System.currentTimeMillis()
            lastSyncHadLocation = false
            syncingNow = false
            startForegroundCompat(status())
            onChange?.invoke()
            onDone?.invoke()
            return
        }
        // Without a location the camera goes on stamping its photos with the last one it was told.
        val reason = blocked()
        if (reason != null && reason != blocked) GeoLog.add(this, "No location for the camera: ${reason.log}")
        blocked = reason
        sendKnownLocation()
        locate { fix ->
            if (fix == null) GeoLog.add(this, "No location for the camera this round")
            if (fix != null) {
                lastFix = fix
                sendLocation(fix)
            }
            lastSync = System.currentTimeMillis()
            lastSyncHadLocation = fix != null
            syncingNow = false
            startForegroundCompat(status())
            onChange?.invoke()
            onDone?.invoke()
        }
        main.postDelayed(tick, prefs.cameraGeoInterval * 1000L)
    }

    /** What the telemetry sheet shows: the clock and location last given to the camera. */
    data class Telemetry(
        val connected: Boolean,
        val ready: Boolean,
        val syncing: Boolean,
        val lastSyncMs: Long,
        val lastSyncHadLocation: Boolean,
        val lastFix: Location?,
        val blockedMessageRes: Int?,
        val geoEnabled: Boolean,
    )

    fun telemetry(): Telemetry {
        val geo = prefs.cameraGeoEnabled
        return Telemetry(
            connected, ready, syncingNow, lastSync, lastSyncHadLocation, lastFix,
            if (geo) blocked()?.short else null, geo,
        )
    }

    /**
     * A round of time, and location when it is on, sent at once by hand; the
     * regular rounds go on from it. Without the link it is woken instead.
     */
    fun syncNow(onDone: (() -> Unit)? = null) {
        main.post {
            if (!connected) {
                wakeNow()
                onDone?.invoke()
                return@post
            }
            syncingNow = true
            onChange?.invoke()
            GeoLog.add(this, "Time and location sent by hand")
            sync(onDone)
        }
    }

    private fun sendTime() {
        val now = System.currentTimeMillis()
        val zone = TimeZone.getDefault()
        val utc = characteristic(FujifilmGeo.UTC_AND_TIMEZONE)
        if (utc != null) {
            enqueue { write(utc, FujifilmGeo.utcAndTimezone(now, zone)) }
        } else {
            characteristic(FujifilmGeo.DATE_TIME)?.let { enqueue { write(it, FujifilmGeo.dateTime(now, zone)) } }
        }
    }

    private fun sendLocation(fix: Location) {
        val target = characteristic(FujifilmGeo.LOCATION_AND_SPEED) ?: return
        val bytes = FujifilmGeo.location(fix.latitude, fix.longitude, fix.altitude, fix.speed, fix.time)
        Diagnostics.lastFix = Diagnostics.Fix(fix.provider, fix.accuracy, fix.elapsedRealtimeNanos / 1_000_000)
        GeoLog.add(
            this,
            "Location to the camera: %.5f, %.5f ±%.0f m, %s, fixed %d s ago".format(
                java.util.Locale.US, fix.latitude, fix.longitude, fix.accuracy, fix.provider,
                (android.os.SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos) / 1_000_000_000,
            ),
        )
        enqueue { write(target, bytes) }
    }

    private fun sendKnownLocation() {
        val manager = getSystemService(LocationManager::class.java) ?: return
        if (!Permissions.hasCameraLocation(this) || !manager.isLocationEnabled) return
        val now = android.os.SystemClock.elapsedRealtimeNanos()
        val age = { fix: Location -> (now - fix.elapsedRealtimeNanos) / 1_000_000 }
        val known = manager.allProviders
            .mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .filter { it.hasAccuracy() && it.accuracy <= FujifilmGeo.MAX_ACCURACY_M && age(it) <= KNOWN_MAX_AGE_MS }
            // GPS's own ahead of a newer one from elsewhere, for the same reason as in locate.
            .maxWithOrNull(compareBy<Location>({ it.provider == LocationManager.GPS_PROVIDER }, { it.elapsedRealtimeNanos }))
        if (known == null) {
            GeoLog.add(this, "No recent last known location to send first")
            return
        }
        LocationTrack.add(this, known)
        if ((lastFix?.elapsedRealtimeNanos ?: 0L) >= known.elapsedRealtimeNanos) return
        lastFix = known
        sendLocation(known)
    }

    private enum class Blocked(val log: String, val status: Int, val short: Int) {
        DENIED("location not allowed", R.string.camera_sync_location_denied, R.string.telemetry_blocked_denied),
        NOT_ALWAYS("location allowed only while the app is in use", R.string.camera_sync_location_not_always, R.string.telemetry_blocked_not_always),
        OFF("location turned off in the phone", R.string.camera_sync_location_off, R.string.telemetry_blocked_off),
    }

    private fun blocked(): Blocked? = when {
        !Permissions.hasForegroundLocation(this) -> Blocked.DENIED
        !Permissions.hasCameraLocation(this) -> Blocked.NOT_ALWAYS
        getSystemService(LocationManager::class.java)?.isLocationEnabled != true -> Blocked.OFF
        else -> null
    }

    private fun fresh(fix: Location): Boolean =
        System.currentTimeMillis() - fix.time <= prefs.cameraGeoInterval * 1000L + LOCATE_TIMEOUT_MS

    /**
     * A fresh fix, or null without the permission, with location turned off, or
     * when nothing accurate enough came in time. GPS first: on some phones sold
     * in China the fused and network fixes come from a provider that shifts them
     * into GCJ-02, hundreds of metres off on a map in WGS-84 as the camera's EXIF
     * is. Only when GPS has nothing in time, indoors, does the other one answer.
     */
    private fun locate(result: (Location?) -> Unit) {
        val manager = getSystemService(LocationManager::class.java)
        if (!Permissions.hasCameraLocation(this) || manager == null || !manager.isLocationEnabled) {
            result(null)
            return
        }
        val fallback = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.hasProvider(LocationManager.FUSED_PROVIDER) ->
                LocationManager.FUSED_PROVIDER
            else -> LocationManager.NETWORK_PROVIDER
        }
        if (!manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            locate(manager, fallback, LOCATE_TIMEOUT_MS, result)
            return
        }
        locate(manager, LocationManager.GPS_PROVIDER, GPS_TIMEOUT_MS) { fix ->
            if (fix != null) {
                result(fix)
            } else {
                GeoLog.add(this, "No GPS fix in time, asking $fallback")
                locate(manager, fallback, LOCATE_TIMEOUT_MS - GPS_TIMEOUT_MS, result)
            }
        }
    }

    private fun locate(manager: LocationManager, provider: String, timeoutMs: Long, result: (Location?) -> Unit) {
        locating?.cancel()
        val signal = CancellationSignal().also { locating = it }
        var answered = false
        val finish = { fix: Location? ->
            if (!answered) {
                answered = true
                main.removeCallbacksAndMessages(signal)
                fix?.let { LocationTrack.add(this, it) }
                val good = fix?.takeIf { it.hasAccuracy() && it.accuracy <= FujifilmGeo.MAX_ACCURACY_M }
                if (fix != null && good == null) GeoLog.add(this, "Location too rough for the camera: ${fix.accuracy} m")
                result(good)
            }
        }
        main.postAtTime({ signal.cancel(); finish(null) }, signal, android.os.SystemClock.uptimeMillis() + timeoutMs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val request = android.location.LocationRequest.Builder(0)
                .setQuality(android.location.LocationRequest.QUALITY_HIGH_ACCURACY)
                .setDurationMillis(timeoutMs)
                .build()
            manager.getCurrentLocation(provider, request, signal, mainExecutor) { main.post { finish(it) } }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            manager.getCurrentLocation(provider, signal, mainExecutor) { main.post { finish(it) } }
        } else {
            @Suppress("DEPRECATION")
            manager.requestSingleUpdate(provider, { main.post { finish(it) } }, Looper.getMainLooper())
        }
    }

    private fun lost(status: Int) {
        if (connected) GeoLog.add(this, "Lost ${prefs.cameraName}, status $status")
        val wasConnected = connected
        main.removeCallbacks(connectTimeout)
        connected = false
        apStateSubscribed = false
        // The camera is gone: a held bulb cannot be let go from here any more.
        if (sequence.running) sequence.stop(ShutterSequence.FinishReason.DISCONNECTED)
        syncingNow = false
        blocked = null
        finishWifi(null)
        onChange?.invoke()
        main.removeCallbacks(tick)
        locating?.cancel()
        queue.clear()
        busy = false
        gatt?.close()
        gatt = null
        Diagnostics.note("Camera link closed ($status)")
        // A failed first attempt is common with Bluetooth LE; a camera still
        // advertising gets a few more before this gives up.
        when {
            // On its Wi-Fi the camera may drop Bluetooth; the service stays for
            // the transfer, with the notification, and keeps trying to come back.
            CameraPhotos.active -> {
                startForegroundCompat(status())
                main.postDelayed(reconnectLink, WIFI_RECONNECT_MS)
            }
            !wasConnected && attempts < MAX_ATTEMPTS && prefs.cameraNearby ->
                main.postDelayed(reconnectLink, RETRY_DELAY_MS)
            else -> stopSelf()
        }
    }

    /**
     * The link wanted back at once, from any thread: a transfer rejoining the
     * camera's Wi-Fi needs Bluetooth to wake its access point first, and would
     * otherwise wait out [WIFI_RECONNECT_MS].
     */
    fun wakeNow() {
        main.post {
            main.removeCallbacks(reconnectLink)
            if (!ready && gatt == null) connect()
        }
    }

    private var progressShown = 0L

    /** A picture's bytes came in: the notification follows, but not at every chunk. */
    fun progressChanged() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - progressShown < PROGRESS_NOTIFY_MS) return
        progressShown = now
        startForegroundCompat(status())
    }

    /** The picture transfer moved on: the notification says so, and the service ends with it. */
    fun photosChanged() {
        if (!connected && !CameraPhotos.active && gatt == null) {
            stopSelf()
            return
        }
        startForegroundCompat(status())
    }

    // region One GATT operation at a time

    private fun enqueue(operation: () -> Boolean) {
        queue.addLast(operation)
        if (!busy) next()
    }

    private fun next() {
        while (true) {
            val operation = queue.removeFirstOrNull() ?: run { busy = false; return }
            busy = true
            if (runCatching(operation).getOrDefault(false)) {
                main.postDelayed(stuck, OPERATION_TIMEOUT_MS)
                return
            }
        }
    }

    private fun done() {
        main.removeCallbacks(stuck)
        busy = false
        next()
    }

    private fun characteristic(uuid: java.util.UUID): BluetoothGattCharacteristic? =
        gatt?.services?.firstNotNullOfOrNull { it.getCharacteristic(uuid) }

    private fun write(characteristic: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val gatt = gatt ?: return false
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, value, type) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.run { writeType = type; setValue(value) }
            @Suppress("DEPRECATION") gatt.writeCharacteristic(characteristic)
        }
    }

    private fun subscribe(characteristic: BluetoothGattCharacteristic): Boolean {
        val gatt = gatt ?: return false
        val descriptor = characteristic.getDescriptor(FujifilmGeo.CCCD) ?: return false
        gatt.setCharacteristicNotification(characteristic, true)
        val indicate = characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        val value = if (indicate) byteArrayOf(2, 0) else byteArrayOf(1, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION") descriptor.setValue(value)
            @Suppress("DEPRECATION") gatt.writeDescriptor(descriptor)
        }
    }

    // endregion

    private fun status(): String {
        (sequence.state as? ShutterSequence.State.Running)?.let { return sequenceStatus(it) }
        CameraPhotos.importing?.let { (done, total) ->
            val progress = CameraPhotos.progress ?: return getString(R.string.photos_downloading, done + 1, total)
            return getString(R.string.photos_downloading_detail, done + 1, total, CameraTransfer.describe(progress))
        }
        CameraPhotos.progress?.let { return getString(R.string.photos_downloading_one, it.filename, CameraTransfer.describe(it)) }
        if (!connected && CameraPhotos.active) return getString(R.string.camera_on_wifi)
        if (lastSync == 0L) {
            return getString(
                when {
                    !connected -> R.string.camera_sync_connecting
                    prefs.cameraGeoEnabled -> R.string.camera_sync_waiting
                    else -> R.string.camera_link_ready
                }
            )
        }
        val time = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(lastSync))
        blocked?.let { return getString(it.status, time) }
        return getString(
            if (lastSyncHadLocation) R.string.camera_sync_done else R.string.camera_sync_time_only,
            time,
        )
    }

    /**
     * Promoted once; later only the notification is updated. Android 14 and later
     * refuse a connected-device service without the permissions it lists, with
     * an exception that would otherwise end the app.
     */
    private fun startForegroundCompat(text: String, promote: Boolean = false) {
        val notification = FujifilmCamera.notification(this, text)
        if (inForeground && !promote) {
            runCatching { getSystemService(android.app.NotificationManager::class.java)?.notify(FujifilmCamera.NOTIFICATION_ID, notification) }
            return
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(FujifilmCamera.NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(FujifilmCamera.NOTIFICATION_ID, notification)
            }
            inForeground = true
        }.onFailure {
            Log.w(Prefs.TAG, "Could not run the camera link in the foreground", it)
            stopSelf()
        }
    }

    companion object {
        /** Room for the longest write, a long SSID or passphrase read back included, in one packet. */
        private const val MTU = 247
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 5_000L
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val OPERATION_TIMEOUT_MS = 5_000L
        private const val LOCATE_TIMEOUT_MS = 30_000L
        /** Of [LOCATE_TIMEOUT_MS], what GPS has before the fused or network provider is asked. */
        private const val GPS_TIMEOUT_MS = 20_000L
        /** A last known place older than this is not sent ahead of a fresh fix. */
        private const val KNOWN_MAX_AGE_MS = 120_000L
        private const val PASSIVE_INTERVAL_MS = 10_000L
        private const val WIFI_TIMEOUT_MS = 20_000L
        private const val WIFI_RECONNECT_MS = 15_000L
        private const val WIFI_LAUNCH_ATTEMPTS = 3
        private const val WIFI_RETRY_MS = 1_500L
        /** Android drops notification updates sent faster than a few a second. */
        private const val PROGRESS_NOTIFY_MS = 1_000L
        private const val SEQUENCE_TICK_MS = 1_000L
        /** The longest a pro shutter run keeps the phone awake, an endless timelapse included. */
        private const val MAX_SEQUENCE_LOCK_MS = 4 * 3_600_000L

        @Volatile
        var running = false
            private set

        /** The running link, for the shutter screen in the same process. */
        var instance: CameraLinkService? = null
            private set

        /** Called on the main thread when the link comes up or goes down. */
        var onChange: (() -> Unit)? = null

        /** Called on the main thread as a pro shutter run moves on, at least once a second while it runs. */
        var onSequenceChange: (() -> Unit)? = null

        /** Idle without the service. */
        fun currentSequenceState(): ShutterSequence.State = instance?.sequenceState ?: ShutterSequence.State.Idle

        /** False when Android does not let it start from the background, see FujifilmCamera.hasCompanion. */
        fun start(context: Context): Boolean =
            runCatching { context.startForegroundService(Intent(context, CameraLinkService::class.java)) }
                .onFailure { Log.w(Prefs.TAG, "Could not start the camera link: ${it.message}") }
                .isSuccess

        fun stop(context: Context) {
            context.stopService(Intent(context, CameraLinkService::class.java))
        }
    }
}
