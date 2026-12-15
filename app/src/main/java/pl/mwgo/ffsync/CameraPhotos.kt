package pl.mwgo.ffsync

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * The pictures on the Fujifilm camera: lists them over the camera's own Wi-Fi,
 * imports those never imported before into Pictures/<camera>, and fetches one
 * on request for the viewer.
 *
 * Joining the camera's Wi-Fi takes its link over Bluetooth to start the access
 * point first. The session stays open while the viewer is open or a transfer
 * runs, and ends soon after, which is what returns the camera to normal.
 */
object CameraPhotos {

    /** A picture on the camera, in this phone's gallery, or both. */
    data class Photo(val key: String, val handle: Int?, val filename: String, val taken: Long, val uri: Uri?, val size: Long = 0, val slot: Int = 0) {
        val isVideo: Boolean get() = FujiPtp.isVideoName(filename)
        val isRaw: Boolean get() = FujiPtp.isRawName(filename)
        /** A copy saved by the editor, see [addEdit]. */
        val isEdit: Boolean get() = key.startsWith(EDIT_PREFIX)
    }

    sealed class State {
        object Idle : State()
        /** [detail], when there is one, says more than [step], as how far the list has got. */
        data class Busy(val step: Int, val detail: String? = null) : State()
        object Ready : State()
        data class Failed(val reason: String) : State()
    }

    @Volatile var state: State = State.Idle
        private set

    /** Called on the main thread whenever [state] changes or an import progresses. */
    var onChange: (() -> Unit)? = null

    var importing: Pair<Int, Int>? = null
        private set

    /** The picture coming down, by import or on its own; null between pictures. */
    @Volatile var progress: TransferProgress? = null
        private set

    /** Called on the main thread as [progress] moves, a few times a second: lighter than [onChange]. */
    var onProgress: (() -> Unit)? = null

    /** Joining the camera's Wi-Fi again after it dropped mid-transfer, which goes on once back. */
    val reconnecting: Boolean
        get() = recovering

    /** Whether the camera's Wi-Fi is in use, which keeps the camera counted as on. */
    val active: Boolean
        get() = importing != null || state is State.Busy || state is State.Ready

    /** Whether a bulk import or single-file download is actively running or queued. */
    val hasActiveTransfer: Boolean
        get() = downloading || importing != null || transfers > 0

    /** Current state snapshot for [CameraTransferService]'s foreground notification. */
    fun transferSnapshot(): TransferNotificationModel.Snapshot = TransferNotificationModel.build(
        downloading = downloading,
        importing = importing,
        progress = progress,
        activeTransfers = transfers,
        reconnecting = recovering,
    )

    /** Active single-file fetch cancel tokens keyed by [Photo.key]. */
    private val fetchCancels = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicBoolean>()

    /**
     * Cancels an in-flight single-file/video [fetch] cleanly at the next 1 MiB PTP chunk boundary
     * without dropping the camera's Wi-Fi session.
     */
    fun cancelFetch(key: String) {
        fetchCancels[key]?.let { token ->
            if (token.compareAndSet(false, true)) {
                Diagnostics.note("Canceling download of $key")
                changed()
            }
        }
    }

    /** Cancels all active single-file fetches (e.g. from the foreground notification Stop button). */
    fun cancelActiveFetch() {
        var any = false
        fetchCancels.values.forEach { token ->
            if (token.compareAndSet(false, true)) any = true
        }
        if (any) {
            Diagnostics.note("Canceling active download from notification")
            changed()
        }
    }

    fun isFetching(key: String): Boolean = fetchCancels.containsKey(key)

    fun isFetchCanceling(key: String): Boolean = fetchCancels[key]?.get() == true

    private val main = Handler(Looper.getMainLooper())
    /**
     * One PTP transaction at a time, on this thread. The picture on screen goes
     * first, then the previews of the grid around it, then the import of
     * everything still only on the camera: a preview is a small read, an
     * import minutes of them, and tiles left waiting behind it stay empty.
     */
    private val worker = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 0, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.PriorityBlockingQueue(),
    ) { Thread(it, "camera-photos") }
    /** Parallel CPU/EXIF/disk pool so preview decoding and cache I/O never stall the PTP socket thread. */
    private val previewProcessor = java.util.concurrent.Executors.newFixedThreadPool(
        Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
    ) { Thread(it, "camera-preview-proc") }
    private val order = java.util.concurrent.atomic.AtomicLong()

    private class Job(
        val priority: Int,
        val batch: Long,
        val rank: Int,
        val number: Long,
        val block: () -> Unit,
    ) : Runnable, Comparable<Job> {
        override fun run() = block()
        override fun compareTo(other: Job): Int = CameraWifiPlan.compareJobs(
            previewPriority = PREVIEW,
            aPriority = priority,
            aBatch = batch,
            aRank = rank,
            aNumber = number,
            bPriority = other.priority,
            bBatch = other.batch,
            bRank = other.rank,
            bNumber = other.number,
        )
    }

    /** Previews run newest batch first, and top-to-bottom ([rank] ascending) within the same screen. */
    private fun onWorker(priority: Int = URGENT, batch: Long = 0L, rank: Int = 0, block: () -> Unit) {
        val issued = generation
        worker.execute(Job(priority, batch, rank, order.incrementAndGet()) {
            try {
                block()
            } catch (error: java.net.SocketTimeoutException) {
                // A reply that never came leaves the stream out of step: start over next time.
                Log.w(Prefs.TAG, "The camera stopped answering", error)
                main.post {
                    // That session is over already, and was told so.
                    if (issued != generation) return@post
                    if (transfers > 0 && carryOn(error, issued, stoppable = false)) return@post
                    fail(appContext?.getString(R.string.photos_camera_silent) ?: "")
                }
            }
        })
    }
    @Volatile private var ptp: FujiPtp? = null
    @Volatile private var network: Network? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var appContext: Context? = null
    /** Main thread: Wi-Fi join state, anti-20s repoke timer, and end-to-end timing. */
    private var joinRepoke: Runnable? = null
    private var joiningWifi: CameraLinkService.Wifi? = null
    private var bleWifiPending = false
    private var joinAllowFallback = true
    @Volatile private var connectStartMs = 0L
    @Volatile private var wifiJoinedAtMs = 0L
    @Volatile private var cameraPhotos: List<FujiPtp.ObjectInfo> = emptyList()
    /** Active SD card slot (0xD244) on multi-slot bodies; 0 on single-slot bodies. */
    @Volatile private var activeSlot: Int = 0
    /**
     * Last (slot, handle) prepared via GetObjectInfo (0x1008). Fujifilm firmware
     * requires 0x1008 on the exact handle immediately before GetThumb (0x100A)
     * or GetPartialObject (0x101B); otherwise the camera silently hangs.
     */
    @Volatile private var lastInfoTarget: CameraListing.SlotHandle? = null
    /** Keys whose inline GetThumb JPEG is currently being oriented/written on [previewProcessor]. */
    private val inlineThumbWriting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Told by the camera in this session that it deletes nothing: not asked again until the next. */
    @Volatile private var deleteRefused = false
    /** Per-session fast GetThumb (0x100A) diagnostics & circuit-breaker counters. */
    @Volatile private var fastThumbLogged = false
    @Volatile private var fastThumbHighRes = false
    @Volatile private var fastThumbSuccess = 0
    @Volatile private var fastThumbFailures = 0
    /** What to do once the session is ready, and what instead if it never is. */
    private var waiting = mutableListOf<Pair<() -> Unit, () -> Unit>>()
    private val rest = Runnable { close() }
    /** Counts the sessions ended, so an answer meant for an earlier one is dropped. */
    @Volatile
    private var generation = 0

    /** Main thread: pictures being brought down, queued or reading; the session is not left at rest under them. */
    private var transfers = 0
    /** Main thread: from a transfer's link dropping until the session is back or given up, see [carryOn]. */
    private var recovering = false
    /** Main thread: joins again since the last picture that came down whole. */
    private var reconnects = 0
    /** Main thread: until when a rejoin waits for Bluetooth to come back, 0 when not waiting. */
    private var wakeDeadline = 0L

    /**
     * Joining again after a drop: Bluetooth woken first, as only it starts the
     * camera's access point; without it the camera answers 0x2009. Waits for it
     * a few seconds, polling on the main thread, before the saved Wi-Fi is tried.
     */
    private val rejoin = object : Runnable {
        override fun run() {
            val app = appContext ?: return
            val link = CameraLinkService.instance
            if (link != null && !link.ready && !stopping) {
                val now = android.os.SystemClock.uptimeMillis()
                if (wakeDeadline == 0L) {
                    wakeDeadline = now + BLE_WAKE_WAIT_MS
                    Diagnostics.note("Waking the camera over Bluetooth before joining again")
                    link.wakeNow()
                }
                if (now < wakeDeadline) {
                    main.postDelayed(this, BLE_WAKE_POLL_MS)
                    return
                }
            }
            wakeDeadline = 0L
            start(app)
        }
    }

    // region Session

    /**
     * Opens the session if needed, then runs [then] on the main thread, or
     * [otherwise] when the session fails or is ended before it is ready.
     */
    fun connect(context: Context, otherwise: () -> Unit = {}, then: () -> Unit = {}) {
        val app = context.applicationContext
        appContext = app
        main.removeCallbacks(rest)
        when (state) {
            is State.Ready -> {
                then()
                return
            }
            is State.Busy -> {
                waiting.add(then to otherwise)
                return
            }
            else -> Unit
        }
        waiting.add(then to otherwise)
        start(app)
    }

    /**
     * The camera's Wi-Fi started over Bluetooth, then joined. Started anew after
     * a drop too: a camera spoken to over PTP again without being woken over
     * Bluetooth first answers 0x2009 to everything.
     */
    private fun cancelJoinRepoke() {
        joinRepoke?.let { main.removeCallbacks(it) }
        joinRepoke = null
    }

    private fun start(app: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            fail(app.getString(R.string.photos_needs_android_10))
            return
        }
        val link = CameraLinkService.instance?.takeIf { it.ready }
        val saved = Prefs(app).cameraWifi.split('\n').takeIf { it.size == 3 }
            ?.let { (ssid, passphrase, bssid) -> CameraLinkService.Wifi(ssid, passphrase, bssid) }
        if (link == null && saved == null) {
            fail(app.getString(R.string.photos_camera_off))
            return
        }
        connectStartMs = android.os.SystemClock.elapsedRealtime()
        wifiJoinedAtMs = 0L
        if (link == null) {
            // Without Bluetooth the camera may still be waiting on its Wi-Fi, as after a session cut short.
            bleWifiPending = false
            Diagnostics.note("No Bluetooth link, trying the camera's Wi-Fi as it was last")
            join(app, saved!!, SAVED_JOIN_TIMEOUT_MS)
            return
        }
        update(State.Busy(R.string.photos_step_wifi))
        val attempt = generation
        bleWifiPending = true
        cancelJoinRepoke()
        link.startWifi(
            onApLaunched = {
                // Start Wi-Fi scanning the exact millisecond the camera reports AP_LAUNCHED (0x8001):
                // the AP is already beaconing (avoiding Android's 20 s periodic scan backoff), and
                // scanning overlaps the ~218 ms BLE SSID/passphrase/MAC reads.
                if (attempt != generation || !bleWifiPending || saved == null || network != null || networkCallback != null) {
                    return@startWifi
                }
                Diagnostics.note("AP launched (0x8001); starting Wi-Fi join for ${saved.ssid} in parallel with BLE credential reads")
                join(app, saved, timeoutMs = PRIMARY_JOIN_TIMEOUT_MS, allowFallback = false)
            },
        ) { wifi ->
            // Ended by hand while the camera was still starting its Wi-Fi.
            if (attempt != generation) return@startWifi
            bleWifiPending = false
            if (wifi == null) {
                if (network != null) {
                    Diagnostics.note("Bluetooth AP reply missed, but Wi-Fi is already joined")
                    return@startWifi
                }
                cancelJoinRepoke()
                fail(app.getString(R.string.photos_wifi_failed))
            } else {
                Prefs(app).cameraWifi = "${wifi.ssid}\n${wifi.passphrase}\n${wifi.bssid}"
                when (
                    CameraWifiPlan.reconcileSpeculativeJoin(
                        hasActiveJoin = network != null || networkCallback != null,
                        sameCredentials = joiningWifi == wifi,
                    )
                ) {
                    CameraWifiPlan.SpeculativeAction.KEEP_SPECULATIVE -> {
                        // AP_LAUNCHED join is already scanning or connected to the exact AP; arm fallback if needed.
                        joinAllowFallback = true
                        Diagnostics.note("Keeping active Wi-Fi join for ${wifi.ssid}")
                    }
                    CameraWifiPlan.SpeculativeAction.REPLACE_WITH_BLE -> {
                        Diagnostics.note("Camera Wi-Fi credentials changed; replacing scan with ${wifi.ssid}")
                        cancelJoinRepoke()
                        val oldCallback = networkCallback
                        networkCallback = null
                        joiningWifi = null
                        network = null
                        oldCallback?.let { cb ->
                            runCatching { app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
                        }
                        join(app, wifi)
                    }
                    CameraWifiPlan.SpeculativeAction.START_FRESH -> join(app, wifi)
                }
            }
        }
    }

    /**
     * Builds preferred Wi-Fi scan frequencies on Android 14+ (API 34+) so visible
     * joins scan 4 non-DFS 5 GHz UNII-1 channels (~300–600 ms) instead of 40+ channels (~2.4 s).
     */
    private fun preferredChannels(context: Context): IntArray {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return IntArray(0)
        val wifiManager = context.getSystemService(android.net.wifi.WifiManager::class.java) ?: return IntArray(0)
        val maxChannels = runCatching { wifiManager.maxNumberOfChannelsPerNetworkSpecifierRequest }.getOrDefault(0)
        return CameraWifiPlan.preferredChannelsMhz(Prefs(context).cameraWifiFreq, maxChannels)
    }

    /** Extracts the connected Wi-Fi center frequency (MHz) for channel-hinted scans on future connects. */
    private fun connectedFrequencyMhz(context: Context, manager: ConnectivityManager, available: Network): Int {
        val fromCaps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val info = manager.getNetworkCapabilities(available)?.transportInfo as? android.net.wifi.WifiInfo
                info?.frequency ?: 0
            }.getOrDefault(0)
        } else 0
        if (CameraWifiPlan.isValidWifiFrequencyMhz(fromCaps)) return fromCaps
        @Suppress("DEPRECATION")
        val fromManager = runCatching {
            context.getSystemService(android.net.wifi.WifiManager::class.java)?.connectionInfo?.frequency ?: 0
        }.getOrDefault(0)
        return if (CameraWifiPlan.isValidWifiFrequencyMhz(fromManager)) fromManager else 0
    }

    /**
     * Joins the camera's Wi-Fi using staged scanning:
     * 1. On Android 14+ for already-approved visible APs, probes preferred channels first (~300–600 ms).
     * 2. Falls back immediately (4 s / 6.5 s fast re-poke) to a fresh full-band visible scan so Android's
     *    WifiNetworkFactory never sits idle in its 20 s periodic scan sleep.
     * 3. Falls back once to the opposite visibility mode (`hidden = true`) for legacy hidden-SSID cameras.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun join(
        context: Context,
        wifi: CameraLinkService.Wifi,
        timeoutMs: Int = PRIMARY_JOIN_TIMEOUT_MS,
        hidden: Boolean = CameraWifiPlan.preferHidden(
            ssid = wifi.ssid,
            passphrase = wifi.passphrase,
            visibleInScan = FujifilmCamera.wifiVisible(context),
            rememberedMode = Prefs(context).cameraWifiMode,
        ),
        allowFallback: Boolean = true,
        stage: CameraWifiPlan.JoinStage = CameraWifiPlan.initialJoinStage(
            hidden = hidden,
            hasPreferredChannels = preferredChannels(context).isNotEmpty(),
            hasRememberedApproval = CameraWifiPlan.parseMode(Prefs(context).cameraWifiMode, wifi.ssid) != null,
        ),
    ) {
        update(State.Busy(R.string.photos_step_join))
        cancelJoinRepoke()
        val channels = if (stage == CameraWifiPlan.JoinStage.PREFERRED_CHANNELS && !hidden) {
            preferredChannels(context)
        } else {
            IntArray(0)
        }
        val channelDesc = if (channels.isNotEmpty()) " channels=${channels.joinToString(",")}" else " full-band"
        Diagnostics.note("Joining the camera's Wi-Fi ${wifi.ssid}${if (hidden) ", hidden" else ", visible"} ($stage$channelDesc)")
        val attempt = generation
        val hasRememberedApproval = CameraWifiPlan.parseMode(Prefs(context).cameraWifiMode, wifi.ssid) != null
        joiningWifi = wifi
        joinAllowFallback = allowFallback
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(wifi.ssid)
            .setWpa2Passphrase(wifi.passphrase)
            .setIsHiddenSsid(hidden)
            .apply {
                runCatching { setBssid(MacAddress.fromString(wifi.bssid)) }
                if (channels.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    runCatching { setPreferredChannelsFrequenciesMhz(channels) }
                        .onFailure { Log.w(Prefs.TAG, "Could not set preferred Wi-Fi channels", it) }
                }
            }
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        lateinit var callback: ConnectivityManager.NetworkCallback
        fun advanceOrFail(reason: String) {
            if (attempt != generation || networkCallback !== callback) return
            cancelJoinRepoke()
            networkCallback = null
            joiningWifi = null
            runCatching { manager.unregisterNetworkCallback(callback) }
            Diagnostics.note(reason)
            val next = CameraWifiPlan.nextJoinStage(stage, allowOppositeVisibility = joinAllowFallback)
            if (next == null) {
                if (bleWifiPending) {
                    Diagnostics.note("Parallel Wi-Fi join timed out; waiting for Bluetooth AP details")
                    return
                }
                fail(context.getString(R.string.photos_join_failed))
                return
            }
            val nextHidden = if (next == CameraWifiPlan.JoinStage.OPPOSITE_VISIBILITY) !hidden else hidden
            val nextTimeout = when (next) {
                CameraWifiPlan.JoinStage.OPPOSITE_VISIBILITY -> FALLBACK_JOIN_TIMEOUT_MS
                CameraWifiPlan.JoinStage.FULL_BAND_RETRY -> RETRY_JOIN_TIMEOUT_MS
                else -> timeoutMs
            }
            val nextAllowFallback = if (next == CameraWifiPlan.JoinStage.OPPOSITE_VISIBILITY) false else joinAllowFallback
            join(
                context = context,
                wifi = wifi,
                timeoutMs = nextTimeout,
                hidden = nextHidden,
                allowFallback = nextAllowFallback,
                stage = next,
            )
        }
        callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(available: Network) {
                if (attempt != generation || networkCallback !== this) return
                network = available
                val joinedAt = android.os.SystemClock.elapsedRealtime()
                wifiJoinedAtMs = joinedAt
                val elapsed = if (connectStartMs > 0L) joinedAt - connectStartMs else -1L
                val freq = connectedFrequencyMhz(context, manager, available)
                val prefs = Prefs(context)
                prefs.cameraWifiMode = CameraWifiPlan.encodeMode(wifi.ssid, hidden)
                if (freq > 0) prefs.cameraWifiFreq = freq
                Diagnostics.note(
                    "Joined the camera's Wi-Fi${if (hidden) ", hidden" else ", visible"}" +
                        buildString {
                            if (elapsed >= 0L || freq > 0) {
                                append(" (")
                                if (elapsed >= 0L) append("${elapsed}ms")
                                if (elapsed >= 0L && freq > 0) append(", ")
                                if (freq > 0) append("${freq}MHz")
                                append(")")
                            }
                        },
                )
                main.post {
                    if (attempt != generation) return@post
                    cancelJoinRepoke()
                    hold(context)
                }
                onWorker { open(context, available) }
            }

            override fun onUnavailable() {
                main.post {
                    advanceOrFail("The camera's Wi-Fi not found${if (hidden) " as hidden" else " as visible"} ($stage)")
                }
            }

            override fun onLost(lost: Network) {
                if (lost != network) return
                main.post {
                    if (attempt != generation) return@post
                    Diagnostics.note("Lost the camera's Wi-Fi")
                    // Under a transfer it is joined again; the transfer's own read fails meanwhile and waits for that.
                    if (transfers == 0 || !carryOn(null, attempt, stoppable = true)) close()
                }
            }
        }
        networkCallback = callback
        runCatching { manager.requestNetwork(request, callback, timeoutMs) }.onFailure {
            Log.w(Prefs.TAG, "Could not ask for the camera's Wi-Fi", it)
            networkCallback = null
            joiningWifi = null
            if (!bleWifiPending) fail(context.getString(R.string.photos_join_failed))
            return
        }
        CameraWifiPlan.repokeDelayMs(stage, hasRememberedApproval)?.let { delayMs ->
            val repoke = Runnable {
                joinRepoke = null
                if (attempt != generation || networkCallback !== callback || network != null) return@Runnable
                advanceOrFail("Wi-Fi stage $stage had no match in ${delayMs}ms; escalating immediately to avoid 20s scan sleep")
            }
            joinRepoke = repoke
            main.postDelayed(repoke, delayMs)
        }
    }

    /** On the worker: the PTP session, set up as XApp does for viewing pictures, then the list. */
    private fun open(context: Context, available: Network) {
        val attempt = generation
        val openStartMs = android.os.SystemClock.elapsedRealtime()
        val session = try {
            connectWithRetries(context, available, attempt)
        } catch (error: Exception) {
            if (attempt != generation) return
            Log.w(Prefs.TAG, "Camera session failed", error)
            Diagnostics.note("Camera session failed: ${describe(error)}")
            main.post { if (attempt == generation) fail(context.getString(R.string.photos_session_failed, error.message ?: "")) }
            return
        }
        // Ended while it opened: nobody would close it.
        if (attempt != generation) {
            session.close()
            return
        }
        val ptpOpenMs = android.os.SystemClock.elapsedRealtime() - openStartMs
        Diagnostics.note("Camera session open in ${ptpOpenMs}ms")
        ptp = session
        activeSlot = 0
        lastInfoTarget = null
        deleteRefused = false
        fastThumbLogged = false
        fastThumbHighRes = false
        fastThumbSuccess = 0
        fastThumbFailures = 0
        session.trace = { Log.d(Prefs.TAG, "PTP $it") }
        val backfill = try {
            Log.i(Prefs.TAG, "Camera events ${session.events()}")
            // The camera may ask on its screen whether to accept this phone, and
            // keeps the next answer until someone does.
            main.post { update(State.Busy(R.string.photos_step_accept)) }
            session.timeoutMs = ACCEPT_TIMEOUT_MS
            session.setProperty16(FujiPtp.DPC_CLIENT_STATE, FujiPtp.CLIENT_IMAGE_VIEW_XAPP)
            Log.i(Prefs.TAG, "Camera events ${session.events()}")
            val version = session.getProperty(FujiPtp.DPC_PHOTO_VIEW_VERSION)
            Log.i(Prefs.TAG, "Camera photo view version ${version.joinToString(" ") { "%02x".format(it) }}")
            session.setProperty(FujiPtp.DPC_PHOTO_VIEW_VERSION, version)
            main.post { update(State.Busy(R.string.photos_step_list)) }
            session.setProperty16(FujiPtp.DPC_COMPRESS, 0)
            session.setProperty16(FujiPtp.DPC_CORRECT_SIZE, 0)
            Log.i(Prefs.TAG, "Camera events ${session.events()}")
            session.timeoutMs = REPLY_TIMEOUT_MS
            val pending = list(context, session, attempt)
            deleteTrashed(context, session)
            adoptCopies(context)
            remember(context)
            if (pending == null) {
                pruneMissingLocalCopies(context, force = true)
                scheduleOrphanCacheCleanup(context)
            }
            pending
        } catch (error: Exception) {
            // Ended meanwhile, by hand or for taking too long: that has been told already.
            if (attempt != generation) return
            Log.w(Prefs.TAG, "Listing the camera's pictures failed", error)
            main.post { fail(context.getString(R.string.photos_session_failed, error.message ?: "")) }
            return
        }
        main.post {
            if (attempt != generation) return@post
            ready(context)
            if (backfill != null) {
                // Delay backfill start slightly so the grid's visible GetThumb requests
                // enter the priority queue ahead of the first background listing chunk.
                main.postDelayed(
                    { if (attempt == generation) enqueueBackfill(context, session, attempt, backfill) },
                    BACKFILL_START_DELAY_MS,
                )
            }
        }
    }

    private fun connectWithRetries(context: Context, available: Network, attempt: Int): FujiPtp {
        val name = FujifilmCamera.phoneName(context)
        Diagnostics.note("Opening PTP as $name")
        val deadline = System.currentTimeMillis() + CONNECT_WINDOW_MS
        var last: Exception? = null
        var tries = 0
        while (System.currentTimeMillis() < deadline) {
            if (attempt != generation) throw java.util.concurrent.CancellationException("session ended")
            val timeoutMs = CameraWifiPlan.connectTimeoutMs(tries++)
            try {
                return FujiPtp.open(
                    name = name,
                    bind = { socket ->
                        available.bindSocket(socket)
                        Diagnostics.note("Socket bound to the camera's network $available")
                    },
                    timeoutMs = timeoutMs,
                )
            } catch (error: Exception) {
                last = error
                Diagnostics.note("No PTP session yet (try $tries, ${timeoutMs}ms): ${describe(error)}")
                Thread.sleep(if (error is FujiPtp.PtpException) 350 else 500)
            }
        }
        throw last ?: IllegalStateException("no connection")
    }

    private class BackfillState(
        val address: String,
        val raws: Boolean,
        val initialSlot: Int,
        var primarySlot: Int,
        val slotCounts: MutableMap<Int, Int>,
        val handles: MutableList<CameraListing.SlotHandle>,
        val cached: Map<CameraListing.SlotHandle, FujiPtp.ObjectInfo>,
        val answered: LinkedHashMap<CameraListing.SlotHandle, FujiPtp.ObjectInfo>,
        val remaining: ArrayDeque<CameraListing.SlotHandle>,
        val deferredPeerSlots: ArrayDeque<Int>,
        val reader: CameraListing.Reader,
        val startedAtMs: Long,
    )

    /**
     * Ensures [targetSlot] is active on multi-slot cameras (0x1016 0xD244)
     * before any handle-specific PTP call. Zero overhead when already active
     * or on single-slot cameras ([targetSlot] == 0).
     */
    private fun ensureSlot(session: FujiPtp, targetSlot: Int, prime: Boolean = true): Boolean {
        if (targetSlot == 0 || targetSlot == activeSlot) return true
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val ok = session.setDualSlotStatus(targetSlot)
        val tookMs = android.os.SystemClock.elapsedRealtime() - startedAt
        if (!ok) {
            Diagnostics.note("Failed to switch card slot ${FujiPtp.slotLabel(activeSlot)} -> ${FujiPtp.slotLabel(targetSlot)} (${tookMs}ms)")
            return false
        }
        activeSlot = targetSlot
        lastInfoTarget = null
        Diagnostics.note("Switched card slot to ${FujiPtp.slotLabel(targetSlot)} in ${tookMs}ms")
        if (prime) {
            // Re-bind the camera's active handle index to the newly selected SD card slot.
            session.transact(FujiPtp.OC_FUJI_EXTENSION_INFO, FujiPtp.LATEST)
            session.transact(FujiPtp.OC_GET_DEVICE_PROP_VALUE, FujiPtp.DPC_OBJECT_COUNT)
        }
        return true
    }

    /** Calls GetObjectInfo (0x1008) and tracks the active camera object for immediate GetThumb/GetPartialObject pairing. */
    private fun readObjectInfo(session: FujiPtp, handle: Int, slot: Int): FujiPtp.ObjectInfo {
        lastInfoTarget = null
        return session.objectInfo(handle, slot).also {
            lastInfoTarget = CameraListing.SlotHandle(slot, handle)
        }
    }

    private fun readHandleInfo(
        reader: CameraListing.Reader,
        session: FujiPtp,
        attempt: Int,
        target: CameraListing.SlotHandle,
    ): FujiPtp.ObjectInfo? {
        if (attempt != generation) throw java.util.concurrent.CancellationException("session ended")
        if (!ensureSlot(session, target.slot)) return null
        return try {
            reader.read(
                target.handle,
                quick = { handle -> session.objectInfoFast(handle, target.slot) },
                slow = { handle -> readObjectInfo(session, handle, target.slot) },
            )
        } catch (error: FujiPtp.PtpException) {
            Log.w(Prefs.TAG, "No info for picture ${target.handle} on ${FujiPtp.slotLabel(target.slot)}: ${error.message}")
            null
        } catch (error: java.io.IOException) {
            // The connection is gone: no other picture would answer either.
            throw error
        } catch (error: Exception) {
            Log.w(Prefs.TAG, "No info for picture ${target.handle} on ${FujiPtp.slotLabel(target.slot)}: ${error.message}")
            null
        }
    }

    /**
     * Fetches GetThumb (0x100A) inline right after GetObjectInfo (0x1008) while
     * [target] is already active in the camera's object register. Eliminates a
     * second 0x1008 round-trip (~74 ms) per tile and pre-warms the grid cache
     * on [previewProcessor] before the grid even opens.
     */
    private fun inlineFetchFastThumb(
        context: Context,
        session: FujiPtp,
        address: String,
        raws: Boolean,
        target: CameraListing.SlotHandle,
        info: FujiPtp.ObjectInfo,
    ) {
        if (downloading) return
        if (CameraListing.needsObjectInfoBeforeThumb(lastInfoTarget, target)) return
        if (fastThumbSuccess == 0 && fastThumbFailures >= FAST_THUMB_MAX_FAILURES) return
        if (!(info.isJpeg || info.isVideo || (raws && info.isRaw))) return
        val photoKey = key(address, info)
        if (previewFile(context, photoKey).exists()) return
        val tileFile = fastTileFile(context, photoKey)
        if (tileFile.exists() || photoKey in inlineThumbWriting) return
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val fast = try {
            session.thumb(target.handle)
        } catch (error: java.io.IOException) {
            throw error
        } catch (error: Exception) {
            Log.w(Prefs.TAG, "Inline GetThumb failed for ${info.filename}: ${error.message}")
            null
        }
        if (fast != null) {
            fastThumbSuccess++
            val tookMs = android.os.SystemClock.elapsedRealtime() - startedAt
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(fast, 0, fast.size, bounds)
            val fullQuality = CameraListing.isFullQualityThumb(info.isRaw, bounds.outWidth, bounds.outHeight)
            if (fullQuality) fastThumbHighRes = true
            if (!fastThumbLogged) {
                fastThumbLogged = true
                Diagnostics.note(
                    "First GetThumb (0x100A): ${bounds.outWidth}x${bounds.outHeight}, ${fast.size} B in ${tookMs}ms " +
                        "(inline${if (fullQuality) ", promoted to full preview" else ""})",
                )
            }
            val saveFile = if (fullQuality) previewFile(context, photoKey) else tileFile
            inlineThumbWriting.add(photoKey)
            previewProcessor.execute {
                try {
                    if (!info.isVideo) FilmSimulationIndex.recordFromBytes(context, photoKey, fast)
                    val oriented = runCatching { upright(fast, info, listOf(fast)) }.getOrNull()
                        ?: runCatching { orientFastThumb(fast) }.getOrNull()
                        ?: fast
                    if (!saveFile.exists()) {
                        writeFileAtomically(saveFile, oriented)
                        PhotoCacheManager.scheduleLruTrim(context)
                    }
                } finally {
                    inlineThumbWriting.remove(photoKey)
                }
            }
        } else {
            fastThumbFailures++
            if (fastThumbSuccess == 0 && fastThumbFailures == FAST_THUMB_MAX_FAILURES) {
                Diagnostics.note("GetThumb (0x100A) unavailable; falling back to GetObjectInfo + GetPartialObject")
            }
        }
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        runCatching {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        }.onFailure {
            tmp.delete()
        }
    }

    private fun publishListing(
        context: Context,
        address: String,
        handles: List<CameraListing.SlotHandle>,
        answered: Map<CameraListing.SlotHandle, FujiPtp.ObjectInfo>,
        primarySlot: Int,
    ) {
        val all = handles.mapNotNull { answered[it] }
        CameraListing.save(context, address, all)
        val deduped = CameraListing.deduplicateAcrossSlots(all, primarySlot)
        val raws = Prefs(context).cameraRaw
        cameraPhotos = deduped.filter { it.isJpeg || it.isVideo || raws && it.isRaw }
    }

    /**
     * Runs XApp's gallery preparation and handle enumeration on [slot],
     * clearing any active camera-side search filter (0x9051) and logging full
     * per-slot diagnostics. Falls back to standard PTP GetObjectHandles (0x1007)
     * only if 0xD621 still yields <= 1 handle.
     */
    private fun querySlotHandles(session: FujiPtp, slot: Int): List<Int> {
        if (!ensureSlot(session, slot, prime = false)) return emptyList()
        val label = FujiPtp.slotLabel(slot)
        // XApp's way into the gallery, as Fudge replays it; the camera builds the
        // list the count and handles come from only after these.
        val extInfo = session.transact(FujiPtp.OC_FUJI_EXTENSION_INFO, FujiPtp.LATEST)
        if (extInfo.code == FujiPtp.RC_STORE_NOT_AVAILABLE) {
            Diagnostics.note("Slot $label unavailable (0x2013)")
            return emptyList()
        }
        session.transact(FujiPtp.OC_FUJI_EXTENSION_THUMB, FujiPtp.LATEST)
        val searchDesc = session.transact(FujiPtp.OC_FUJI_IMPORT_FOLDERS)
        val searchMode = session.getSearchMode()
        val filterCount = FujiPtp.searchFilterCount(searchMode)
        var filterReset = false
        if (filterCount != 0) {
            val resetOk = session.resetSearchMode()
            filterReset = resetOk
            Diagnostics.note(
                "Slot $label had $filterCount active search filter(s) [${FujiPtp.hexPreview(searchMode!!, 16)}]; " +
                    "0x9051 reset=${if (resetOk) "ok" else "failed"}",
            )
        }
        val d22b = session.transact(FujiPtp.OC_GET_DEVICE_PROP_VALUE, FujiPtp.DPC_UNKNOWN_D22B)
        val dates = session.transact(FujiPtp.OC_FUJI_IMPORT_DATES, 0, 30_000)
        var count = session.getPropertyInt(FujiPtp.DPC_OBJECT_COUNT)
        var raw = session.getProperty(FujiPtp.DPC_OBJECT_HANDLES)
        var handles = FujiPtp.parseHandles(raw)
        if (handles.size <= 1 && !filterReset) {
            // Even when 0x9052 reports 0 or is unsupported, explicitly clear search filters
            // once if the card appears to have <= 1 object, then re-read 0x9053/0xD620/0xD621.
            if (session.resetSearchMode()) {
                session.transact(FujiPtp.OC_FUJI_IMPORT_DATES, 0, 30_000)
                val newCount = session.getPropertyInt(FujiPtp.DPC_OBJECT_COUNT)
                val newRaw = session.getProperty(FujiPtp.DPC_OBJECT_HANDLES)
                val newHandles = FujiPtp.parseHandles(newRaw)
                if (newHandles.size > handles.size || newCount > count) {
                    Diagnostics.note("Slot $label 0x9051 filter reset expanded list: $count->${newCount} (${handles.size}->${newHandles.size} handles)")
                    count = newCount
                    raw = newRaw
                    handles = newHandles
                }
            }
        }
        if (handles.isEmpty() && count > 0) handles = (1..count).toList()
        Diagnostics.note(
            "Slot $label: count=$count, handles=${handles.size} (${raw.size} B), " +
                "0x9054=${"0x%04X".format(extInfo.code)}(${extInfo.data.size}B), 0x9050=${searchDesc.data.size}B, " +
                "0x9052=${searchMode?.let { "${it.size}B[${FujiPtp.hexPreview(it, 16)}]" } ?: "n/a"}, " +
                "0xD22B=[${FujiPtp.hexPreview(d22b.data, 8)}], 0x9053=${dates.data.size}B[${FujiPtp.hexPreview(dates.data, 20)}]",
        )
        if (handles.size <= 1) {
            val storages = session.storageIds()
            val numRes = session.transact(FujiPtp.OC_GET_NUM_OBJECTS, 0xFFFF_FFFF.toInt(), 0, 0)
            var stdHandles = session.standardObjectHandles()
            if (stdHandles.size <= handles.size && storages.isNotEmpty()) {
                stdHandles = storages.flatMap { storageId -> session.standardObjectHandles(storageId) }.distinct()
            }
            Diagnostics.note(
                "Slot $label fallback probe: storages=${storages.joinToString(",") { "0x%X".format(it) }.ifEmpty { "none" }}, " +
                    "0x1006=${"0x%04X".format(numRes.code)}(${numRes.params.firstOrNull() ?: 0}), 0x1007=${stdHandles.size} handles",
            )
            if (stdHandles.size > handles.size) {
                Diagnostics.note("Slot $label using 0x1007 standard handles (${stdHandles.size} > ${handles.size})")
                handles = stdHandles
            }
        }
        lastInfoTarget = null
        return handles
    }

    private fun list(context: Context, session: FujiPtp, attempt: Int): BackfillState? {
        val listStartMs = android.os.SystemClock.elapsedRealtime()
        val initialSlot = session.getDualSlotStatus() ?: 0
        activeSlot = initialSlot
        val peers = FujiPtp.peerSlots(initialSlot)
        Diagnostics.note("Card slot status 0xD244=$initialSlot (${FujiPtp.slotLabel(initialSlot)}), peer slots=$peers")

        val prefs = Prefs(context)
        val address = prefs.cameraAddress
        val raws = prefs.cameraRaw
        val fastListEnabled = CameraWifiPlan.shouldUseFastList(
            settingEnabled = prefs.cameraFastList,
            cameraAddress = address,
            unsupportedAddresses = prefs.cameraFastListUnsupported,
        )
        val reader = CameraListing.Reader(fastListEnabled) { reason ->
            Diagnostics.note(reason)
            prefs.cameraFastListUnsupported = CameraWifiPlan.addUnsupportedAddress(
                prefs.cameraFastListUnsupported,
                address,
            )
        }

        val cached = CameraListing.loadSlotted(context, address)
        val known = LinkedHashMap<CameraListing.SlotHandle, FujiPtp.ObjectInfo>()
        val checked = LinkedHashMap<CameraListing.SlotHandle, FujiPtp.ObjectInfo?>()
        val read = LinkedHashMap<CameraListing.SlotHandle, FujiPtp.ObjectInfo>()
        val processedSlots = HashSet<Int>()

        fun probeSlotCache(slot: Int, slotHandles: List<Int>, inlineProbes: Boolean): List<Int> {
            val cachedForSlot = cached.filterKeys { it.slot == slot }.mapKeys { it.key.handle }
            val probeHandles = CameraListing.probes(slotHandles, cachedForSlot)
            val checkedForSlot = probeHandles.associateWith { handle ->
                val sh = CameraListing.SlotHandle(slot, handle)
                readHandleInfo(reader, session, attempt, sh)?.also { info ->
                    if (inlineProbes) inlineFetchFastThumb(context, session, address, raws, sh, info)
                }
            }
            checkedForSlot.forEach { (handle, item) -> checked[CameraListing.SlotHandle(slot, handle)] = item }
            val trustedSlot = CameraListing.trusted(checkedForSlot, cachedForSlot)
            if (trustedSlot) {
                cachedForSlot.forEach { (handle, item) -> known[CameraListing.SlotHandle(slot, handle)] = item }
            }
            val unread = slotHandles.filter { handle ->
                val sh = CameraListing.SlotHandle(slot, handle)
                sh !in known && sh !in checked
            }
            Log.i(
                Prefs.TAG,
                "Slot ${FujiPtp.slotLabel(slot)}: known=${slotHandles.size - unread.size}, unread=${unread.size}",
            )
            return unread
        }

        fun eagerReadTinySlot(slot: Int, slotHandles: List<Int>) {
            if (!CameraListing.shouldEagerlyReadSlot(slotHandles.size, peers.isNotEmpty())) return
            val unread = probeSlotCache(slot, slotHandles, inlineProbes = true)
            unread.asReversed().forEach { handle ->
                val sh = CameraListing.SlotHandle(slot, handle)
                readHandleInfo(reader, session, attempt, sh)?.let { info ->
                    read[sh] = info
                    inlineFetchFastThumb(context, session, address, raws, sh, info)
                }
            }
            processedSlots += slot
        }

        val handlesBySlot = LinkedHashMap<Int, List<Int>>()
        val initialHandles = querySlotHandles(session, initialSlot)
        handlesBySlot[initialSlot] = initialHandles
        val deferPeers = CameraListing.shouldDeferPeerSlots(initialHandles.size, peers.isNotEmpty(), downloading)
        val deferredPeers = ArrayDeque<Int>()
        if (deferPeers) {
            deferredPeers.addAll(peers)
            Diagnostics.note(
                "Active ${FujiPtp.slotLabel(initialSlot)} already has ${initialHandles.size} handles; " +
                    "deferring peer slot(s) $peers to background backfill",
            )
        } else {
            eagerReadTinySlot(initialSlot, initialHandles)
            for (peer in peers) {
                if (attempt != generation) throw java.util.concurrent.CancellationException("session ended")
                val peerHandles = querySlotHandles(session, peer)
                handlesBySlot[peer] = peerHandles
                eagerReadTinySlot(peer, peerHandles)
            }
        }

        val slotCounts = handlesBySlot.mapValues { it.value.size }.toMutableMap()
        val primarySlot = CameraListing.choosePrimarySlot(slotCounts, initialSlot)
        val orderedSlots = CameraListing.orderSlotsForListing(handlesBySlot, primarySlot)
        val allHandles = orderedSlots.flatMap { (slot, slotHandles) ->
            slotHandles.map { handle -> CameraListing.SlotHandle(slot, handle) }
        }.toMutableList()
        val slotSummary = handlesBySlot.entries.joinToString(", ") { (slot, list) -> "${FujiPtp.slotLabel(slot)}=${list.size}" }
        Diagnostics.note("Camera total ${allHandles.size} handles ($slotSummary), primary=${FujiPtp.slotLabel(primarySlot)}")

        val primaryRemaining = mutableListOf<CameraListing.SlotHandle>()
        val secondaryRemaining = mutableListOf<CameraListing.SlotHandle>()

        // Read secondary slots before primarySlot (preferring the already-active slot first)
        // so the session naturally ends on primarySlot without ping-ponging 0xD244.
        val readOrder = CameraListing.orderSlotsForRead(orderedSlots, primarySlot, activeSlot)
        for ((slot, slotHandles) in readOrder) {
            if (slot in processedSlots) continue
            val unread = probeSlotCache(slot, slotHandles, inlineProbes = false)
            if (unread.isEmpty()) continue
            val batchLimit = when {
                downloading -> Int.MAX_VALUE
                slot == primarySlot -> CameraListing.INITIAL_LIST_BATCH
                else -> CameraListing.SECONDARY_INITIAL_BATCH
            }
            if (unread.size > batchLimit) {
                val lastHandle = unread.last()
                val firstHandle = unread.first()
                val lastSh = CameraListing.SlotHandle(slot, lastHandle)
                val firstSh = CameraListing.SlotHandle(slot, firstHandle)
                val lastInfo = readHandleInfo(reader, session, attempt, lastSh)?.also { read[lastSh] = it }
                val firstInfo = if (firstHandle != lastHandle) {
                    readHandleInfo(reader, session, attempt, firstSh)?.also { read[firstSh] = it }
                } else {
                    lastInfo
                }
                val ordered = CameraListing.orderNewestFirst(unread, firstInfo?.captureDate, lastInfo?.captureDate)
                // If firstHandle is the newest (descending 0xD621 on GFX100S II), it is already hot in lastInfoTarget.
                if (ordered.first() == firstHandle && firstInfo != null) {
                    inlineFetchFastThumb(context, session, address, raws, firstSh, firstInfo)
                }
                val (initialBatch, tail) = CameraListing.splitInitialBatch(ordered, batchLimit)
                initialBatch.forEachIndexed { index, handle ->
                    val sh = CameraListing.SlotHandle(slot, handle)
                    if (sh in read) return@forEachIndexed
                    if (index % LIST_PROGRESS_EVERY == 0) {
                        val detail = context.getString(R.string.photos_step_list_count, read.size, initialBatch.size)
                        main.post { if (attempt == generation) update(State.Busy(R.string.photos_step_list, detail)) }
                    }
                    readHandleInfo(reader, session, attempt, sh)?.let { info ->
                        read[sh] = info
                        inlineFetchFastThumb(context, session, address, raws, sh, info)
                    }
                }
                val tailHandles = tail.map { CameraListing.SlotHandle(slot, it) }.filter { it !in read }
                if (slot == primarySlot) primaryRemaining += tailHandles else secondaryRemaining += tailHandles
            } else {
                unread.asReversed().forEachIndexed { index, handle ->
                    if (index % LIST_PROGRESS_EVERY == 0) {
                        val detail = context.getString(R.string.photos_step_list_count, index, unread.size)
                        main.post { if (attempt == generation) update(State.Busy(R.string.photos_step_list, detail)) }
                    }
                    val sh = CameraListing.SlotHandle(slot, handle)
                    readHandleInfo(reader, session, attempt, sh)?.let { info ->
                        read[sh] = info
                        inlineFetchFastThumb(context, session, address, raws, sh, info)
                    }
                }
            }
        }
        // Keep primarySlot active so immediate grid GetThumb calls need zero slot switches.
        if (primarySlot != 0 && activeSlot != primarySlot) {
            ensureSlot(session, primarySlot)
        }
        val remaining = primaryRemaining + secondaryRemaining
        val listMs = android.os.SystemClock.elapsedRealtime() - listStartMs
        Diagnostics.note(
            "Initial list ready in ${listMs}ms (asked ${checked.size + read.size}, " +
                "inlineThumbs=$fastThumbSuccess, backfill ${remaining.size}" +
                "${if (deferredPeers.isNotEmpty()) ", deferredPeers=${deferredPeers.toList()}" else ""}): ${reader.summary()}",
        )
        val answered = LinkedHashMap<CameraListing.SlotHandle, FujiPtp.ObjectInfo>(known.size + checked.size + read.size + remaining.size)
        answered.putAll(known)
        checked.forEach { (sh, item) -> if (item != null) answered[sh] = item }
        answered.putAll(read)
        publishListing(context, address, allHandles, answered, primarySlot)
        Log.i(
            Prefs.TAG,
            "Camera JPEGs, raws and films: ${cameraPhotos.size}, of them films ${cameraPhotos.count { it.isVideo }}, " +
                "raws ${cameraPhotos.count { it.isRaw }}, " +
                "newest ${cameraPhotos.maxByOrNull { it.captureDate }}",
        )
        if (remaining.isEmpty() && deferredPeers.isEmpty()) return null
        return BackfillState(
            address = address,
            raws = raws,
            initialSlot = initialSlot,
            primarySlot = primarySlot,
            slotCounts = slotCounts,
            handles = allHandles,
            cached = cached,
            answered = answered,
            remaining = ArrayDeque(remaining),
            deferredPeerSlots = deferredPeers,
            reader = reader,
            startedAtMs = listStartMs,
        )
    }

    /**
     * Enumerates a single deferred peer SD card slot in the background, probes
     * its cache, reads its newest shots while active, switches back to
     * [BackfillState.primarySlot], and queues any older tail into backfill.
     */
    private fun enumerateDeferredPeerSlot(
        context: Context,
        session: FujiPtp,
        attempt: Int,
        state: BackfillState,
        peer: Int,
    ): Boolean {
        val peerHandles = querySlotHandles(session, peer)
        state.slotCounts[peer] = peerHandles.size
        if (peerHandles.isEmpty()) {
            ensureSlot(session, state.primarySlot)
            return false
        }
        val newPrimary = CameraListing.choosePrimarySlot(state.slotCounts, state.initialSlot)
        val peerSlotHandles = peerHandles.map { CameraListing.SlotHandle(peer, it) }
        state.handles.addAll(peerSlotHandles)
        state.primarySlot = newPrimary

        val cachedForSlot = state.cached.filterKeys { it.slot == peer }.mapKeys { it.key.handle }
        val probeHandles = CameraListing.probes(peerHandles, cachedForSlot)
        val checkedForSlot = probeHandles.associateWith { handle ->
            val sh = CameraListing.SlotHandle(peer, handle)
            readHandleInfo(state.reader, session, attempt, sh)?.also { info ->
                state.answered[sh] = info
                inlineFetchFastThumb(context, session, state.address, state.raws, sh, info)
            }
        }
        if (CameraListing.trusted(checkedForSlot, cachedForSlot)) {
            cachedForSlot.forEach { (handle, item) ->
                state.answered[CameraListing.SlotHandle(peer, handle)] = item
            }
        }
        val unread = peerHandles.filter { handle -> CameraListing.SlotHandle(peer, handle) !in state.answered }
        Log.i(
            Prefs.TAG,
            "Deferred slot ${FujiPtp.slotLabel(peer)}: total=${peerHandles.size}, known=${peerHandles.size - unread.size}, unread=${unread.size}",
        )
        if (unread.isNotEmpty()) {
            val batchLimit = if (peer == state.primarySlot) CameraListing.INITIAL_LIST_BATCH else CameraListing.SECONDARY_INITIAL_BATCH
            if (unread.size > batchLimit) {
                val lastHandle = unread.last()
                val firstHandle = unread.first()
                val lastSh = CameraListing.SlotHandle(peer, lastHandle)
                val firstSh = CameraListing.SlotHandle(peer, firstHandle)
                val lastInfo = readHandleInfo(state.reader, session, attempt, lastSh)?.also { state.answered[lastSh] = it }
                val firstInfo = if (firstHandle != lastHandle) {
                    readHandleInfo(state.reader, session, attempt, firstSh)?.also { state.answered[firstSh] = it }
                } else {
                    lastInfo
                }
                val ordered = CameraListing.orderNewestFirst(unread, firstInfo?.captureDate, lastInfo?.captureDate)
                if (ordered.first() == firstHandle && firstInfo != null) {
                    inlineFetchFastThumb(context, session, state.address, state.raws, firstSh, firstInfo)
                }
                val (initialBatch, tail) = CameraListing.splitInitialBatch(ordered, batchLimit)
                for (handle in initialBatch) {
                    val sh = CameraListing.SlotHandle(peer, handle)
                    if (sh in state.answered) continue
                    readHandleInfo(state.reader, session, attempt, sh)?.let { info ->
                        state.answered[sh] = info
                        inlineFetchFastThumb(context, session, state.address, state.raws, sh, info)
                    }
                }
                val tailHandles = tail.map { CameraListing.SlotHandle(peer, it) }.filter { it !in state.answered }
                if (peer == state.primarySlot) {
                    tailHandles.asReversed().forEach { state.remaining.addFirst(it) }
                } else {
                    state.remaining.addAll(tailHandles)
                }
            } else {
                for (handle in unread.asReversed()) {
                    val sh = CameraListing.SlotHandle(peer, handle)
                    readHandleInfo(state.reader, session, attempt, sh)?.let { info ->
                        state.answered[sh] = info
                        inlineFetchFastThumb(context, session, state.address, state.raws, sh, info)
                    }
                }
            }
        }
        // Return to primarySlot so foreground tile/full-screen requests stay on the primary card.
        ensureSlot(session, state.primarySlot)
        return true
    }

    /**
     * Queries remaining older handles (and any deferred peer SD card slots) in
     * small chunks strictly below URGENT, PREVIEW, and IMPORT, yielding
     * immediately whenever a higher-priority job enters the worker queue.
     */
    private fun enqueueBackfill(context: Context, session: FujiPtp, attempt: Int, state: BackfillState) {
        if (attempt != generation || (state.remaining.isEmpty() && state.deferredPeerSlots.isEmpty())) return
        onWorker(BACKFILL) {
            if (attempt != generation || ptp !== session) return@onWorker
            var changedAny = false
            try {
                if (state.deferredPeerSlots.isNotEmpty() && worker.queue.isEmpty()) {
                    val peer = state.deferredPeerSlots.removeFirst()
                    changedAny = enumerateDeferredPeerSlot(context, session, attempt, state, peer)
                } else {
                    var queried = 0
                    while (queried < CameraListing.BACKFILL_CHUNK && state.remaining.isNotEmpty()) {
                        if (attempt != generation || ptp !== session) return@onWorker
                        // Yield immediately if visible tiles, a full-screen tap, or an import is waiting.
                        if (queried > 0 && worker.queue.isNotEmpty()) break
                        val target = state.remaining.removeFirst()
                        readHandleInfo(state.reader, session, attempt, target)?.let { info ->
                            state.answered[target] = info
                            inlineFetchFastThumb(context, session, state.address, state.raws, target, info)
                        }
                        queried++
                    }
                    changedAny = queried > 0
                }
            } catch (error: java.util.concurrent.CancellationException) {
                return@onWorker
            } catch (error: java.net.SocketTimeoutException) {
                throw error
            } catch (error: java.io.IOException) {
                Log.w(Prefs.TAG, "Background listing backfill stopped", error)
                return@onWorker
            }
            if (attempt != generation || ptp !== session) return@onWorker
            if (changedAny) {
                publishListing(context, state.address, state.handles, state.answered, state.primarySlot)
                adoptCopies(context)
                remember(context)
                main.post {
                    if (attempt != generation) return@post
                    if (held && importing == null && transfers == 0) scheduleRest()
                    changed()
                }
            }
            if (state.remaining.isNotEmpty() || state.deferredPeerSlots.isNotEmpty()) {
                enqueueBackfill(context, session, attempt, state)
            } else {
                deleteTrashed(context, session)
                adoptCopies(context)
                remember(context)
                pruneMissingLocalCopies(context, force = true)
                scheduleOrphanCacheCleanup(context)
                val totalMs = android.os.SystemClock.elapsedRealtime() - state.startedAtMs
                Diagnostics.note("Backfill complete in ${totalMs}ms (${state.answered.size} listed): ${state.reader.summary()}")
                main.post { if (attempt == generation) changed() }
            }
        }
    }

    private fun listingFile(context: Context, address: String): File =
        File(context.filesDir, PhotoCachePolicy.listingFileName(address))

    /**
     * The camera's list as it was, stored per camera MAC address so switching
     * cameras offline never mixes SD card listings across bodies.
     */
    private fun remember(context: Context) {
        val address = Prefs(context).cameraAddress
        val json = JSONObject()
        cameraPhotos.forEach { info ->
            json.put(
                key(address, info),
                JSONObject()
                    .put("name", info.filename)
                    .put("taken", taken(info.captureDate))
                    .put("size", info.size)
                    .put("slot", info.slot),
            )
        }
        writeFileAtomically(listingFile(context, address), json.toString().toByteArray())
    }

    private fun remembered(context: Context): List<Photo> {
        val address = Prefs(context).cameraAddress
        val perCamera = listingFile(context, address)
        val json = if (perCamera.exists()) {
            runCatching { JSONObject(perCamera.readText()) }.getOrNull()
        } else {
            // One-time migration from legacy global camera-listing.json: keep only keys belonging to this camera.
            val legacy = File(context.filesDir, LISTING_FILE)
            runCatching { JSONObject(legacy.readText()) }.getOrNull()?.let { old ->
                val filtered = JSONObject()
                old.keys().forEach { key ->
                    if (PhotoCachePolicy.keyBelongsToCamera(key, address)) {
                        filtered.put(key, old.getJSONObject(key))
                    }
                }
                if (address.isNotEmpty()) {
                    writeFileAtomically(perCamera, filtered.toString().toByteArray())
                }
                filtered
            }
        } ?: return emptyList()
        return json.keys().asSequence().map { key ->
            val entry = json.getJSONObject(key)
            Photo(
                key = key,
                handle = null,
                filename = entry.optString("name"),
                taken = takenOf(key, entry),
                uri = null,
                size = entry.optLong("size", 0L),
                slot = entry.optInt("slot", 0),
            )
        }.toList()
    }

    /** Union of all camera keys currently live or remembered across all paired cameras. */
    private fun allKnownCameraKeys(context: Context): Set<String> {
        val keys = HashSet<String>()
        val address = Prefs(context).cameraAddress
        if (state is State.Ready) {
            cameraPhotos.forEach { keys += key(address, it) }
        }
        context.filesDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name
            if (name == LISTING_FILE || (name.startsWith("camera-listing-") && name.endsWith(".json"))) {
                runCatching {
                    val json = JSONObject(file.readText())
                    json.keys().forEach { keys += it }
                }
            }
        }
        return keys
    }

    @Volatile private var lastGhostCheckMs = 0L

    /**
     * Verifies that MediaStore URIs recorded in [History] still exist on the phone.
     * Uses batched `_ID IN (...)` queries per collection (<10 ms) plus a per-URI
     * `openAssetFileDescriptor` confirmation for any suspected missing item so a
     * revoked permission or transient error can never cause false-positive pruning.
     *
     * Confirmed-deleted local photos are:
     * - Converted to `skipped` if still on the camera SD card (cleanly shown as "on camera" without re-importing)
     * - Removed from History completely if no longer on the camera (eliminating ghost black tiles)
     */
    private fun pruneMissingLocalCopies(context: Context, force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastGhostCheckMs != 0L && now - lastGhostCheckMs < PhotoCachePolicy.GHOST_VERIFY_INTERVAL_MS) return
        lastGhostCheckMs = now

        val history = History(context)
        val localEntries = history.all()
        if (localEntries.isEmpty()) return

        val resolver = context.contentResolver
        val suspectedMissing = mutableListOf<Pair<String, String>>()
        val byCollection = HashMap<String, MutableList<Triple<String, String, Long>>>()

        for ((key, entry) in localEntries) {
            val uriStr = entry.optString("uri").takeIf { it.isNotEmpty() } ?: continue
            val collection = PhotoCachePolicy.collectionUriFromItem(uriStr)
            val id = PhotoCachePolicy.mediaStoreIdFromUri(uriStr)
            if (collection != null && id != null) {
                byCollection.getOrPut(collection) { mutableListOf() } += Triple(key, uriStr, id)
            } else {
                suspectedMissing += key to uriStr
            }
        }

        for ((collectionStr, items) in byCollection) {
            val collectionUri = Uri.parse(collectionStr)
            items.chunked(200).forEach { chunk ->
                val foundIds = HashSet<Long>()
                val idsClause = chunk.joinToString(",") { it.third.toString() }
                val queriedOk = runCatching {
                    resolver.query(
                        collectionUri,
                        arrayOf(MediaStore.MediaColumns._ID),
                        "${MediaStore.MediaColumns._ID} IN ($idsClause)",
                        null,
                        null,
                    )?.use { cursor ->
                        while (cursor.moveToNext()) foundIds += cursor.getLong(0)
                        true
                    } ?: false
                }.getOrDefault(false)
                if (!queriedOk) return@forEach
                for ((key, uriStr, id) in chunk) {
                    if (id !in foundIds) suspectedMissing += key to uriStr
                }
            }
        }

        if (suspectedMissing.isEmpty()) return

        // Double-check every suspected missing URI via openAssetFileDescriptor: only FileNotFound/IllegalArgument confirms deletion.
        val confirmedMissing = mutableListOf<Pair<String, String>>()
        for ((key, uriStr) in suspectedMissing) {
            val uri = Uri.parse(uriStr)
            val confirmedGone = try {
                val fd = resolver.openAssetFileDescriptor(uri, "r")
                if (fd != null) {
                    fd.close()
                    false
                } else {
                    true
                }
            } catch (_: java.io.FileNotFoundException) {
                true
            } catch (_: IllegalArgumentException) {
                true
            } catch (_: SecurityException) {
                // Permission denied (e.g. READ_MEDIA_IMAGES revoked): keep safe, never prune.
                false
            } catch (_: Exception) {
                false
            }
            if (confirmedGone) confirmedMissing += key to uriStr
        }

        if (confirmedMissing.isEmpty()) return

        val onAnyCard = allKnownCameraKeys(context)
        val reconciled = history.reconcileMissing(confirmedMissing.map { it.first }, onAnyCard)
        confirmedMissing.forEach { (_, uriStr) -> PhotoCacheManager.evictLocalTile(context, uriStr) }
        if (reconciled > 0) {
            Diagnostics.note("Pruned $reconciled missing local gallery reference(s)")
            scheduleOrphanCacheCleanup(context)
        }
    }

    /** Launches background orphan & 256 MB LRU cache maintenance based on current live/remembered camera & local sets. */
    private fun scheduleOrphanCacheCleanup(context: Context) {
        val history = History(context)
        val localEntries = history.all()
        val importedKeys = localEntries.keys
        val validLocalUris = localEntries.values.mapNotNullTo(HashSet()) { it.optString("uri").takeIf { u -> u.isNotEmpty() } }
        val cameraKeys = allKnownCameraKeys(context)
        val unimportedCameraKeys = cameraKeys.filterTo(HashSet()) { it !in importedKeys }
        val allLiveKeys = HashSet<String>(cameraKeys.size + importedKeys.size).apply {
            addAll(cameraKeys)
            addAll(importedKeys)
        }
        PhotoCacheManager.pruneOrphans(
            context = context,
            unimportedCameraKeys = unimportedCameraKeys,
            validLocalUris = validLocalUris,
            allLiveKeys = allLiveKeys,
        )
    }

    /**
     * The phone's gallery has the last word on what was brought down before,
     * by this app or another, as after the app's data was cleared or with XApp.
     * A picture found there, by name and time, edited copies included, is not
     * brought down again; one missing there yet older than the newest found
     * was deleted from the phone on purpose, and is not brought back either.
     * Only what is newer is new.
     */
    private fun adoptCopies(context: Context) {
        val history = History(context)
        val address = Prefs(context).cameraAddress
        val unknown = cameraPhotos.filter { !history.knows(key(address, it)) }
        if (unknown.isEmpty()) return
        val window = CameraWifiPlan.adoptDateWindow(unknown.map { taken(it.captureDate) }, SAME_PICTURE_MS)
        val selection = window?.let { "${MediaStore.MediaColumns.DATE_TAKEN} >= ? AND ${MediaStore.MediaColumns.DATE_TAKEN} <= ?" }
        val selectionArgs = window?.let { arrayOf(it.first.toString(), it.last.toString()) }
        val onPhone = HashMap<String, MutableList<Copy>>()
        if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) listOf(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            // Where a raw goes that the pictures collection would not take, see insert.
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ).forEach { collection ->
            runCatching {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_TAKEN),
                    selection, selectionArgs, null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1) ?: continue
                        val uri = android.content.ContentUris.withAppendedId(collection, cursor.getLong(0))
                        onPhone.getOrPut(stem(name)) { mutableListOf() } += Copy(uri, name, cursor.getLong(2))
                    }
                }
            }.onFailure { Log.w(Prefs.TAG, "Could not look for the camera's pictures on the phone", it) }
        }
        val found = unknown.mapNotNull { info ->
            val taken = taken(info.captureDate)
            // DSCF2255.RAF and DSCF2255.JPG share a stem: a raw is found only as a raw, a JPEG never as one.
            val copy = onPhone[stem(info.filename)]
                ?.filter { it.taken > 0 && kotlin.math.abs(it.taken - taken) <= SAME_PICTURE_MS && FujiPtp.isRawName(it.name) == info.isRaw }
                // The original ahead of an edited copy, then the nearest in time.
                ?.minWithOrNull(compareBy<Copy> { !it.name.equals(info.filename, ignoreCase = true) }.thenBy { kotlin.math.abs(it.taken - taken) })
                ?: return@mapNotNull null
            History.Entry(key(address, info), copy.uri, info.filename, taken)
        }
        history.addAll(found)
        val newestOnPhone = found.maxOfOrNull { it.taken } ?: 0L
        // Raws listed for the first time would otherwise all be new, the whole card of them: only those after the newest picture already here are.
        val newestKnown = maxOf(newestOnPhone, history.all().values.maxOfOrNull { it.optLong("taken") } ?: 0L)
        val foundKeys = found.map { it.key }.toSet()
        val deletedHere = unknown
            .filter { key(address, it) !in foundKeys && taken(it.captureDate) <= if (it.isRaw) newestKnown else newestOnPhone }
            .map { History.Entry(key(address, it), null, it.filename, taken(it.captureDate)) }
        history.skipAll(deletedHere)
        Log.i(
            Prefs.TAG,
            "Of ${unknown.size} pictures unknown: ${found.size} on the phone already, " +
                "${deletedHere.size} deleted from it, ${unknown.size - found.size - deletedHere.size} new",
        )
    }

    private class Copy(val uri: Uri, val name: String, val taken: Long)

    private fun stem(name: String): String = CameraListing.stem(name)

    /** Whether a picture on the camera can be fetched now, without waiting on a camera that is off. */
    val reachable: Boolean
        get() = state is State.Ready || state is State.Busy || CameraLinkService.instance?.ready == true

    /** What was thrown away while the camera was off goes off its card now. */
    private fun deleteTrashed(context: Context, session: FujiPtp) {
        // The card is protected unless deleting from it was allowed in the settings.
        if (!Prefs(context).cameraDeleteAllowed) return
        val history = History(context)
        val trashed = history.toDelete()
        if (trashed.isEmpty()) return
        val address = Prefs(context).cameraAddress
        val gone = cameraPhotos.filter { key(address, it) in trashed }.sortedBy { it.slot }
        for ((index, info) in gone.withIndex()) {
            if (index % LIST_PROGRESS_EVERY == 0) {
                val detail = context.getString(R.string.photos_step_delete_count, index, gone.size)
                main.post { if (state is State.Busy) update(State.Busy(R.string.photos_step_list, detail)) }
            }
            val code = runCatching {
                if (!ensureSlot(session, info.slot)) return@runCatching null
                lastInfoTarget = null
                session.transact(FujiPtp.OC_DELETE_OBJECT, info.handle).code
            }.getOrNull()
            Log.i(Prefs.TAG, "Deleted ${info.filename} on the camera, thrown away before: ${code?.let { "0x%04X".format(it) }}")
            if (code == FujiPtp.RC_OK) history.offCard(key(address, info))
            if (code == FujiPtp.RC_OPERATION_NOT_SUPPORTED) {
                deleteRefused = true
                Log.i(Prefs.TAG, "The camera deletes nothing in this mode; ${gone.size - index - 1} more left on its card")
                break
            }
        }
        cameraPhotos = cameraPhotos - gone.toSet()
    }

    private fun ready(context: Context) {
        if (recovering) Diagnostics.note("Back on the camera's Wi-Fi, carrying on")
        val started = connectStartMs
        if (started > 0L) {
            val now = android.os.SystemClock.elapsedRealtime()
            val totalMs = now - started
            val joined = wifiJoinedAtMs
            if (joined >= started) {
                Diagnostics.note("Gallery ready in ${totalMs}ms (Wi-Fi ${joined - started}ms + PTP/list ${now - joined}ms)")
            } else {
                Diagnostics.note("Gallery ready in ${totalMs}ms")
            }
            connectStartMs = 0L
        }
        recovering = false
        update(State.Ready)
        val run = waiting
        waiting = mutableListOf()
        run.forEach { it.first() }
        scheduleRest()
    }

    private fun fail(reason: String) {
        Log.w(Prefs.TAG, "Camera pictures: $reason")
        Diagnostics.add("Failed: $reason")
        val dropped = waiting
        waiting = mutableListOf()
        endRecovery()
        release()
        update(State.Failed(reason))
        if (downloading) finishImport()
        dropped.forEach { it.second() }
    }

    /** A failure is old news once the camera is back over Bluetooth. */
    fun forgetFailure() {
        if (state is State.Failed) update(State.Idle)
    }

    /** Left on purpose, or at rest: never joined again on its own. */
    fun close() {
        if (state is State.Idle) return
        Diagnostics.add("Left the camera's Wi-Fi")
        val dropped = waiting
        waiting = mutableListOf()
        endRecovery()
        release()
        update(State.Idle)
        if (downloading) finishImport()
        dropped.forEach { it.second() }
    }

    /**
     * Releases the camera's Wi-Fi immediately when no download or recovery is active,
     * so leaving the gallery back to Remote Shutter wakes the camera and re-arms Bluetooth
     * right away without waiting for the rest timer.
     */
    fun closeIfIdle() {
        if (!downloading && transfers == 0 && !recovering) close()
    }

    private val stalled = Runnable { fail(appContext?.getString(R.string.photos_wifi_failed) ?: "") }

    /**
     * Main thread: what follows a transfer failing with [error], null for the
     * camera's Wi-Fi lost, in the session numbered [issued]. True when it goes
     * on in the next session, which is then on its way: the transfer only waits
     * for it with [connect]. The first to fail starts it, see [reconnect].
     */
    private fun carryOn(error: Throwable?, issued: Int, stoppable: Boolean): Boolean {
        if (appContext == null) return false
        val decision = CameraTransfer.afterFailure(
            error,
            stopped = stoppable && stopping,
            stale = issued != generation,
            sessionWanted = state is State.Busy || state is State.Ready,
            recovering = recovering,
            reconnects = reconnects,
        )
        if (decision is CameraTransfer.Decision.Reconnect) reconnect(decision, error)
        if (decision == CameraTransfer.Decision.GiveUp && error != null && issued == generation) {
            Diagnostics.note("Not joining again after ${describe(error)}, $reconnects of ${CameraTransfer.MAX_RECONNECTS} used")
        }
        return decision != CameraTransfer.Decision.GiveUp
    }

    /**
     * The dead session let go, keeping the phone awake and what waits for it,
     * then after a short pause started over from Bluetooth. Partial files stay.
     */
    private fun reconnect(decision: CameraTransfer.Decision.Reconnect, cause: Throwable?) {
        val app = appContext ?: return
        reconnects = decision.attempt
        recovering = true
        Diagnostics.note(
            "Camera link dropped (${cause?.let(::describe) ?: "Wi-Fi lost"}), joining again " +
                "${decision.attempt} of ${CameraTransfer.MAX_RECONNECTS} in ${decision.delayMs} ms",
        )
        release(dropped = true)
        val detail = app.getString(R.string.photos_step_reconnecting_count, decision.attempt, CameraTransfer.MAX_RECONNECTS)
        update(State.Busy(R.string.photos_step_reconnecting, detail))
        main.postDelayed(rejoin, decision.delayMs)
    }

    private fun endRecovery() {
        main.removeCallbacks(rejoin)
        wakeDeadline = 0L
        recovering = false
        reconnects = 0
    }

    private fun describe(error: Throwable): String = "${error.javaClass.simpleName}: ${error.message}"

    /**
     * [dropped] for a link being recovered from: the dead session is not said
     * goodbye to, which would wait out a reply, and the phone stays awake for
     * the pause before joining again.
     */
    private fun release(dropped: Boolean = false) {
        generation++
        cancelJoinRepoke()
        bleWifiPending = false
        joiningWifi = null
        joinAllowFallback = true
        connectStartMs = 0L
        wifiJoinedAtMs = 0L
        main.removeCallbacks(rest)
        val session = ptp
        ptp = null
        onWorker { if (dropped) session?.abort() else session?.close() }
        networkCallback?.let { callback ->
            runCatching { appContext?.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        network = null
        cameraPhotos = emptyList()
        activeSlot = 0
        lastInfoTarget = null
        progress = null
        if (!dropped) letGo()
    }

    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    /**
     * From joining the camera's Wi-Fi until leaving it: the radio kept out of its
     * power save, and the phone awake with the screen off for a long import.
     */
    private fun hold(context: Context) {
        if (wifiLock == null) wifiLock = runCatching {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION") android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            context.getSystemService(android.net.wifi.WifiManager::class.java).createWifiLock(mode, LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Log.w(Prefs.TAG, "No Wi-Fi lock", it) }.getOrNull()
        if (wakeLock == null) wakeLock = runCatching {
            context.getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG).apply {
                    setReferenceCounted(false)
                    acquire(WAKE_LIMIT_MS)
                }
        }.onFailure { Log.w(Prefs.TAG, "No wake lock", it) }.getOrNull()
    }

    private fun letGo() {
        wifiLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wifiLock = null
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
    }

    /** Set while the viewer is open: the camera stays on its Wi-Fi a while longer for the next picture. */
    var held = false
        set(value) {
            field = value
            if (state is State.Ready) scheduleRest()
        }

    /**
     * The camera stays black on its Wi-Fi until the session ends, and the phone
     * leaves its own Wi-Fi, and with it the internet, to join the camera's. So the
     * session ends soon after the last use, even with the viewer still open.
     */
    private fun scheduleRest() {
        main.removeCallbacks(rest)
        if (importing == null && transfers == 0 && !recovering) main.postDelayed(rest, if (held) HELD_REST_MS else REST_MS)
    }

    private fun update(new: State) {
        state = new
        // No step of getting connected takes this long; a silent camera is not waited for forever.
        main.removeCallbacks(stalled)
        if (new is State.Busy) main.postDelayed(stalled, CONNECT_LIMIT_MS)
        changed()
        // Over, the camera counts as on only for what Bluetooth says about it.
        if (!active) appContext?.let { FujifilmCamera.refresh(it) }
    }

    private fun changed() {
        onChange?.invoke()
        CameraLinkService.instance?.photosChanged()
        appContext?.let { CameraTransferService.sync(it, fromProgress = false) }
    }

    private fun progressed() {
        onProgress?.invoke()
        CameraLinkService.instance?.progressChanged()
        appContext?.let { CameraTransferService.sync(it, fromProgress = true) }
    }

    // endregion

    // region Pictures

    /** The camera's pictures with what was imported before, newest first. */
    fun photos(context: Context): List<Photo> {
        pruneMissingLocalCopies(context, force = false)
        val store = History(context)
        val address = Prefs(context).cameraAddress
        val listed = if (state is State.Ready) {
            cameraPhotos.map { info ->
                val key = key(address, info)
                Photo(key, info.handle, info.filename, taken(info.captureDate), store.uri(key), info.size, info.slot)
            }
        } else {
            remembered(context).map { it.copy(uri = store.uri(it.key)) }
        }
        val trashed = store.trashed()
        val onCamera = listed
            .filter { it.key !in trashed }
        val keys = onCamera.map { it.key }.toSet()
        val onlyHere = store.all()
            .filterKeys { it !in keys && PhotoCachePolicy.keyBelongsToCamera(it, address) }
            .map { (key, entry) ->
                Photo(key, null, entry.optString("name"), takenOf(key, entry), Uri.parse(entry.optString("uri")))
            }
        return (onCamera + onlyHere).sortedByDescending { it.taken }
    }

    /** Keys previously deleted on this phone so [importNew] will skip them. */
    fun skippedKeys(context: Context): Set<String> = History(context.applicationContext).skipped()

    /**
     * Imports every picture on the camera that was never imported, newest first.
     * [previewsFirst] for the gallery, which shows the previews while the
     * pictures come down; the shutter window's download wants only the pictures.
     */
    fun importNew(context: Context, previewsFirst: Boolean = false, done: (imported: Int, stopped: Boolean) -> Unit) {
        val app = context.applicationContext
        enqueue(app, previewsFirst, leave = true, done) { onCamera ->
            val deletedHere = History(app).skipped()
            onCamera.filter { it.uri == null && it.key !in deletedHere }.map { it.key }
        }
    }

    /**
     * Imports the pictures of [keys] still only on the camera, in that order,
     * as [importNew] does: one after the other, carried on over a dropped
     * link, with progress, and stopped by [stopImport]. The camera's Wi-Fi
     * is left at rest after, not at once, as the gallery is still open.
     */
    fun importKeys(context: Context, keys: List<String>, done: (imported: Int, stopped: Boolean) -> Unit) {
        enqueue(context.applicationContext, previewsFirst = false, leave = false, done) { onCamera ->
            CameraTransfer.pending(keys, onCamera.filter { it.uri == null }.map { it.key }.toSet())
        }
    }

    /**
     * One import at a time: what is asked for while one runs joins its end,
     * and is told when it is over. [choose] picks the keys from the pictures
     * on the camera once the session is open, as only then are they known.
     */
    private fun enqueue(
        app: Context,
        previewsFirst: Boolean,
        leave: Boolean,
        done: (Int, Boolean) -> Unit,
        choose: (List<Photo>) -> List<String>,
    ) {
        importDone += done
        batch?.let { run ->
            run.add(choose(photos(app).filter { it.handle != null }))
            run.leave = run.leave && leave
            changed()
            return
        }
        choosers += choose
        // Still joining the camera's Wi-Fi for an import asked for before: this one is taken in with it.
        if (downloading) {
            leaveAfter = leaveAfter && leave
            return
        }
        stopping = false
        downloading = true
        leaveAfter = leave
        appContext = app
        CameraTransferService.sync(app, fromProgress = false)
        connect(app, otherwise = { if (downloading) finishImport() }) {
            val onCamera = photos(app).filter { it.handle != null }
            val keys = choosers.flatMap { it(onCamera) }.distinct()
            choosers.clear()
            // Nothing left to bring down: the camera's Wi-Fi is left at once, giving the phone its own back,
            // unless the gallery still wants the previews of what is only on the camera; it leaves at rest.
            if (keys.isEmpty() || stopping) {
                val close = leaveAfter && (!previewsFirst || stopping)
                finishImport()
                if (close) close() else scheduleRest()
                return@connect
            }
            // Asked for here, the previews go ahead of the first picture; the grid asks only once laid out again.
            if (previewsFirst) {
                val wanted = keys.toSet()
                val siblings = CameraListing.siblings(onCamera)
                val batchId = nextPreviewBatch()
                onCamera.filter { it.key in wanted }.forEachIndexed { index, photo ->
                    thumbnail(app, photo, sibling = siblings[photo.key], batch = batchId, rank = index) {}
                }
            }
            val run = Batch(keys, leaveAfter)
            batch = run
            main.removeCallbacks(rest)
            importNext(app, run)
        }
    }

    /** An import under way, by key: what is left of it is found again in a new session, whose handles differ. */
    private class Batch(keys: List<String>, var leave: Boolean) {
        val keys = keys.toMutableList()
        var next = 0
        var imported = 0
        var newest = 0L
        var oldest = Long.MAX_VALUE

        fun add(more: List<String>) {
            val have = keys.toSet()
            keys += more.filter { it !in have }.distinct()
        }
    }

    private var batch: Batch? = null
    /** Main thread: imports asked for while the session for the first one opens. */
    private val choosers = mutableListOf<(List<Photo>) -> List<String>>()
    /** Whether the camera's Wi-Fi is left as soon as the import is over, rather than at rest. */
    private var leaveAfter = true

    /**
     * Main thread: one picture after the other, so a drop finds the import at a
     * known picture, carried on from its partial file once the Wi-Fi is back.
     * Pictures gone from the card meanwhile are passed over.
     */
    private fun importNext(app: Context, run: Batch) {
        if (batch !== run) return
        // A picture finished just as the link dropped: the rest wait for the camera's Wi-Fi to be back.
        if (state !is State.Ready) {
            connect(app) { importNext(app, run) }
            return
        }
        val address = Prefs(app).cameraAddress
        val listed = cameraPhotos.associateBy { key(address, it) }
        run.next = CameraTransfer.nextListed(run.keys, run.next, listed.keys)
        importing = run.next to run.keys.size
        if (run.next >= run.keys.size || stopping) {
            finishImport()
            if (run.leave || stopping) {
                close()
            } else {
                update(State.Ready)
                scheduleRest()
            }
            return
        }
        changed()
        val key = run.keys[run.next]
        val info = listed.getValue(key)
        val photo = Photo(key, info.handle, info.filename, taken(info.captureDate), null, info.size, info.slot)
        fetchOnWorker(app, photo, stoppable = true, priority = IMPORT, position = run.next to run.keys.size) { uri, retry ->
            if (batch !== run) return@fetchOnWorker
            if (retry) {
                connect(app) { importNext(app, run) }
                return@fetchOnWorker
            }
            if (uri != null) {
                run.imported++
                run.newest = maxOf(run.newest, photo.taken)
                run.oldest = minOf(run.oldest, photo.taken)
            }
            run.next++
            importNext(app, run)
        }
    }

    /**
     * Ends an import at the next 1 MiB chunk; the picture being read then is
     * dropped, those finished stay. The camera keeps the session in step,
     * since no transfer is cut in the middle.
     */
    fun stopImport() {
        if (!downloading) return
        stopping = true
        // Still starting the camera's Wi-Fi, joining it, or joining it again: nothing to finish, end it all.
        if (importing == null || recovering) {
            close()
            if (downloading) finishImport()
        }
    }

    /** From the tap on Download until the import is over, stopped or failed. */
    var downloading = false
        private set
    private val importDone = mutableListOf<(Int, Boolean) -> Unit>()

    /** Told once to each who asked, however the import ended: done, stopped, failed or left. */
    private fun finishImport() {
        val run = batch
        batch = null
        choosers.clear()
        leaveAfter = true
        if (run != null && run.imported > 0) appContext?.let { rememberSync(it, run.newest, run.oldest) }
        val done = importDone.toList()
        importDone.clear()
        downloading = false
        importing = null
        progress = null
        val stopped = stopping
        stopping = false
        changed()
        if (!held && run != null && run.imported > 0) {
            appContext?.let { CameraTransferService.notifyCompleted(it, run.imported, stopped) }
        }
        done.forEach { it(run?.imported ?: 0, stopped) }
    }

    @Volatile
    private var stopping = false

    /** An import that brought pictures down: when, and when the newest and the oldest of them were taken. */
    data class Sync(val at: Long, val newest: Long, val oldest: Long)

    /** The last few imports, the latest first. */
    fun syncs(context: Context): List<Sync> {
        val json = runCatching { org.json.JSONArray(File(context.filesDir, SYNCS_FILE).readText()) }.getOrNull() ?: return emptyList()
        return (0 until json.length()).mapNotNull { i ->
            json.optJSONObject(i)?.let { Sync(it.optLong("at"), it.optLong("newest"), it.optLong("oldest", it.optLong("newest"))) }
        }
    }

    private fun rememberSync(context: Context, newest: Long, oldest: Long) {
        val all = listOf(Sync(System.currentTimeMillis(), newest, oldest)) + syncs(context)
        val json = org.json.JSONArray()
        all.take(SYNCS_KEPT).forEach { json.put(JSONObject().put("at", it.at).put("newest", it.newest).put("oldest", it.oldest)) }
        runCatching { File(context.filesDir, SYNCS_FILE).writeText(json.toString()) }
    }

    /** The full picture into the gallery, unless it is there already; the result on the main thread. */
    fun fetch(context: Context, photo: Photo, done: (Uri?) -> Unit) =
        fetch(context, photo, onCanceled = null, done = done)

    /**
     * Fetches the full original of [photo] into the gallery. May be cleanly canceled
     * via [cancelFetch] at the next 1 MiB chunk boundary without tearing down Wi-Fi;
     * when canceled, [onCanceled] is invoked instead of [done] if provided.
     */
    fun fetch(
        context: Context,
        photo: Photo,
        onCanceled: (() -> Unit)? = null,
        done: (Uri?) -> Unit,
    ) {
        if (photo.uri != null) {
            done(photo.uri)
            return
        }
        val app = context.applicationContext
        if (!reachable) {
            done(null)
            return
        }
        val cancelToken = fetchCancels[photo.key]?.takeIf { !it.get() }
            ?: java.util.concurrent.atomic.AtomicBoolean(false).also { fetchCancels[photo.key] = it }

        fun finishFetch(uri: Uri?) {
            fetchCancels.remove(photo.key, cancelToken)
            if (uri == null && cancelToken.get()) {
                if (onCanceled != null) onCanceled() else done(null)
            } else {
                done(uri)
            }
        }

        connect(app, otherwise = { finishFetch(null) }) {
            if (cancelToken.get()) {
                finishFetch(null)
                return@connect
            }
            // Its handle always from this session: one from an earlier session, before the Wi-Fi dropped, may name another file now.
            val current = photos(app).firstOrNull { it.key == photo.key && it.handle != null }
                ?: return@connect finishFetch(null)
            fetchOnWorker(app, current, cancelled = { cancelToken.get() }) { uri, retry ->
                // Asked again once the camera's Wi-Fi is back, for the handle it has then.
                if (retry && !cancelToken.get()) return@fetchOnWorker fetch(app, photo, onCanceled, done)
                if (importing == null && state is State.Ready) update(State.Ready)
                scheduleRest()
                finishFetch(uri)
            }
        }
    }

    /**
     * Into the phone's trash, from which the gallery can still bring it back,
     * and off the camera's card for good. The camera's copy goes only while the
     * session is open; with the camera off just the phone's is thrown away.
     * With the card protected, see [Prefs.cameraDeleteAllowed], only the phone's
     * copy goes, and the original is never deleted later either; a picture only
     * on the camera is then left alone. False when nothing was thrown away.
     */
    fun trash(context: Context, photo: Photo): Boolean {
        val app = context.applicationContext
        val cardAllowed = Prefs(app).cameraDeleteAllowed
        if (!cardAllowed && photo.uri == null) return false
        // Below Android 11 there is no trash: the copy is deleted and cannot come back.
        val kept = photo.uri?.takeIf { uri ->
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
                    app.contentResolver.update(uri, values, null, null)
                    true
                } else {
                    app.contentResolver.delete(uri, null, null)
                    false
                }
            }.onFailure { Log.w(Prefs.TAG, "Could not trash ${photo.filename}", it) }.getOrDefault(false)
        }
        val handle = photo.handle
        // Remembered either way: not imported again, and off the card at the next session unless protected.
        History(app).trash(photo.key, photo.filename, photo.taken, kept, keepOnCard = !cardAllowed)
        if (cardAllowed && handle != null && state is State.Ready) {
            cameraPhotos = cameraPhotos.filter { !(it.handle == handle && it.slot == photo.slot) }
            val issued = generation
            // Never in a later session: the same handle may name another picture there.
            if (!deleteRefused) onWorker {
                if (issued != generation) return@onWorker
                val answer = runCatching {
                    val session = ptp ?: return@runCatching null
                    if (!ensureSlot(session, photo.slot)) return@runCatching null
                    session.transact(FujiPtp.OC_DELETE_OBJECT, handle).code
                }
                Log.i(Prefs.TAG, "Deleted ${photo.filename} on the camera: ${answer.getOrNull()?.let { "0x%04X".format(it) } ?: answer.exceptionOrNull()}")
                if (answer.getOrNull() == FujiPtp.RC_OK) History(app).offCard(photo.key)
                if (answer.getOrNull() == FujiPtp.RC_OPERATION_NOT_SUPPORTED) deleteRefused = true
            }
            scheduleRest()
        }
        update(state)
        return true
    }

    /** The pictures in the phone's trash that the app put there, newest first; ones the trash has emptied are forgotten. */
    fun trashed(context: Context): List<Photo> {
        val history = History(context)
        return history.trashedCopies().mapNotNull { (key, entry) ->
            val uri = Uri.parse(entry.optString("uri"))
            if (!inTrash(context, uri)) {
                history.remove(key)
                return@mapNotNull null
            }
            Photo(key, null, entry.optString("name"), takenOf(key, entry), uri)
        }.sortedByDescending { it.taken }
    }

    private fun inTrash(context: Context, uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val args = android.os.Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
        return runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), args, null)?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
    }

    /**
     * Out of the phone's trash and back among the pictures. The camera's copy
     * comes back only if it was still on the card; then it is simply not deleted.
     */
    fun restore(context: Context, photo: Photo) {
        val app = context.applicationContext
        val uri = photo.uri ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val done = runCatching {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 0) }
            app.contentResolver.update(uri, values, null, null) > 0
        }.onFailure { Log.w(Prefs.TAG, "Could not restore ${photo.filename}", it) }.getOrDefault(false)
        if (!done) return
        History(app).add(photo.key, uri, photo.filename, photo.taken)
        main.post { if (state is State.Ready) update(State.Ready) else changed() }
    }

    /**
     * An edited copy saved by the editor, listed with the camera's pictures
     * just ahead of its original.
     */
    fun addEdit(context: Context, uri: Uri, name: String, taken: Long) {
        History(context).add("$EDIT_PREFIX$uri", uri, name, taken + 1)
        main.post { if (state is State.Ready) update(State.Ready) else changed() }
    }

    /**
     * The camera's preview, cached, or null; the result on the main thread.
     * One cached the old way, small and lying on its side, stands in until the
     * camera can be asked for the larger one.
     *
     * A raw's own preview is the JPEG inside it, megabytes. For a tile, one
     * with a [sibling] JPEG, see [CameraListing.siblingJpeg], shows that
     * JPEG's instead: its copy on the phone, or the small preview at the
     * head of the camera's file. Only [urgent], for the raw full screen, or
     * with no JPEG beside it, is the raw's own read; kept under the raw's
     * key, it is what the raw shows from then on, tile or not.
     */
    private val previewBatchCounter = java.util.concurrent.atomic.AtomicLong()

    /** Allocates a monotonically increasing batch id for a screenful of grid tile requests. */
    fun nextPreviewBatch(): Long = previewBatchCounter.incrementAndGet()

    /**
     * Proactively starts fetching the first [limit] uncached camera thumbnails in
     * top-to-bottom order as soon as the session is ready, without waiting for
     * RecyclerView layout and bind passes to finish.
     */
    fun prefetch(
        context: Context,
        photos: List<Photo>,
        siblings: Map<String, Photo>,
        batch: Long = nextPreviewBatch(),
        limit: Int = PREFETCH_COUNT,
    ) {
        if (state !is State.Ready) return
        val app = context.applicationContext
        var queued = 0
        for (photo in photos) {
            if (queued >= limit) break
            if (photo.uri != null || photo.handle == null) continue
            val target = if (photo.isRaw && siblings[photo.key] != null) siblings.getValue(photo.key) else photo
            if (target.uri != null || target.handle == null) continue
            if (previewFile(app, target.key).exists()) continue
            if (fastTileFile(app, target.key).exists() || target.key in inlineThumbWriting) continue
            thumbnail(app, photo, urgent = false, sibling = siblings[photo.key], batch = batch, rank = queued) {}
            queued++
        }
    }

    /**
     * Fetches or reads a cached camera preview. Returns a cancellation callback
     * that unregisters [done]; if a non-urgent grid tile scrolls off-screen before
     * its PTP read begins, the worker skips it in 0 ms.
     */
    fun thumbnail(
        context: Context,
        photo: Photo,
        urgent: Boolean = false,
        sibling: Photo? = null,
        batch: Long = 0L,
        rank: Int = 0,
        done: (ByteArray?) -> Unit,
    ): () -> Unit {
        val app = context.applicationContext
        val fullFile = previewFile(app, photo.key)
        if (fullFile.exists()) {
            return readCachedOffMain(fullFile, done)
        }
        val fastGridTile = !urgent
        if (sibling != null && photo.isRaw && fastGridTile) {
            val local = sibling.uri
            return when {
                local != null -> localPreview(app, local, done)
                // Its preview cached or asked for under its own key, shared with its tile.
                previewFile(app, sibling.key).exists() || fastTileFile(app, sibling.key).exists() ||
                    (sibling.handle != null && state is State.Ready) ->
                    thumbnail(app, sibling, urgent = false, sibling = null, batch = batch, rank = rank, done = done)
                else -> readOldPreviewOffMain(app, photo.key, done)
            }
        }
        val tileFile = fastTileFile(app, photo.key)
        if (fastGridTile && tileFile.exists()) {
            return readCachedOffMain(tileFile, done)
        }
        if (urgent && !photo.isRaw && tileFile.exists()) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(tileFile.path, bounds)
            if (CameraListing.isFullQualityThumb(isRaw = false, bounds.outWidth, bounds.outHeight)) {
                return readCachedOffMain(tileFile, done)
            }
        }
        val handle = photo.handle
        if (handle == null || state !is State.Ready) {
            return readOldPreviewOffMain(app, photo.key, done)
        }
        val waitKey = if (fastGridTile) FAST_TILE_WAIT_PREFIX + photo.key else photo.key
        val alreadyQueued = synchronized(previewWaiters) {
            val existing = previewWaiters[waitKey]
            if (existing != null) {
                existing.add(done)
                // waitKey already separates non-urgent (PREVIEW) from urgent (URGENT), so any
                // existing entry has the exact same priority and must not queue a duplicate PTP read.
                true
            } else {
                previewWaiters[waitKey] = mutableListOf(done)
                false
            }
        }
        val cancel: () -> Unit = {
            synchronized(previewWaiters) {
                previewWaiters[waitKey]?.let { list ->
                    list.remove(done)
                    if (list.isEmpty()) previewWaiters.remove(waitKey)
                }
            }
        }
        if (alreadyQueued) return cancel
        val targetFile = if (fastGridTile) fastTileFile(app, photo.key) else fullFile
        val issued = generation
        onWorker(if (urgent) URGENT else PREVIEW, batch = batch, rank = rank) {
            // Skip non-urgent grid tiles that scrolled off-screen before the PTP socket reached them.
            if (!urgent && !hasPreviewWaiters(waitKey)) return@onWorker
            // An urgent request may come after a grid one for the same picture had it written.
            if (fullFile.exists()) {
                deliverCachedOnProcessor(fullFile, waitKey, issued)
                return@onWorker
            }
            if (fastGridTile && targetFile.exists()) {
                deliverCachedOnProcessor(targetFile, waitKey, issued)
                return@onWorker
            }
            // Pure PTP network I/O on the single socket thread; CPU decode/rotate/disk runs in parallel on previewProcessor.
            val raw = runCatching {
                ptp?.takeIf { issued == generation }?.let { fetchRawPreview(it, handle, photo.slot, urgent, photo.isRaw) }
            }.onFailure { if (it is java.net.SocketTimeoutException) throw it }.getOrNull()
            previewProcessor.execute {
                if (raw != null && !photo.isVideo) {
                    FilmSimulationIndex.recordFromBytes(app, photo.key, raw.bytes)
                }
                val bytes = raw?.let { processRawPreview(it) }
                if (bytes != null) {
                    val saveTo = if (raw.isFullPreview) fullFile else targetFile
                    if (!saveTo.exists()) {
                        writeFileAtomically(saveTo, bytes)
                        PhotoCacheManager.scheduleLruTrim(app)
                    }
                }
                main.post {
                    if (issued == generation && state is State.Ready && importing == null) scheduleRest()
                    drainPreviewWaiters(waitKey, bytes)
                }
            }
        }
        return cancel
    }

    private fun readCachedOffMain(file: File, done: (ByteArray?) -> Unit): () -> Unit {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        previewProcessor.execute {
            if (cancelled.get()) return@execute
            PhotoCacheManager.touch(file)
            val bytes = runCatching { file.readBytes() }.getOrNull()
            main.post { if (!cancelled.get()) done(bytes) }
        }
        return { cancelled.set(true) }
    }

    private fun readOldPreviewOffMain(context: Context, key: String, done: (ByteArray?) -> Unit): () -> Unit {
        val file = File(File(context.cacheDir, OLD_PREVIEWS_DIR), "${key.hashCode()}.jpg")
        if (!file.exists()) {
            done(null)
            return {}
        }
        return readCachedOffMain(file, done)
    }

    private fun deliverCachedOnProcessor(file: File, waitKey: String, issued: Int) {
        previewProcessor.execute {
            PhotoCacheManager.touch(file)
            val bytes = runCatching { file.readBytes() }.getOrNull()
            main.post {
                if (issued == generation && state is State.Ready && importing == null) scheduleRest()
                drainPreviewWaiters(waitKey, bytes)
            }
        }
    }

    private fun hasPreviewWaiters(waitKey: String): Boolean =
        synchronized(previewWaiters) { previewWaiters[waitKey]?.isNotEmpty() == true }

    private fun drainPreviewWaiters(waitKey: String, bytes: ByteArray?) {
        val callbacks = synchronized(previewWaiters) { previewWaiters.remove(waitKey)?.toList() }
        callbacks?.forEach { it(bytes) }
    }

    /**
     * A picture's own preview for the full screen, a raw's the JPEG inside it:
     * as [thumbnail] urgent, joining the camera's Wi-Fi for it first if need
     * be, as opening a picture always has. The result on the main thread.
     */
    fun preview(context: Context, photo: Photo, done: (ByteArray?) -> Unit) {
        val app = context.applicationContext
        if (state is State.Ready || !reachable || previewFile(app, photo.key).exists()) {
            thumbnail(app, photo, urgent = true, done = done)
            return
        }
        connect(app, otherwise = { done(null) }) {
            // Its handle from this session, as for fetch.
            val current = photos(app).firstOrNull { it.key == photo.key && it.handle != null } ?: return@connect done(null)
            thumbnail(app, current, urgent = true, done = done)
            scheduleRest()
        }
    }

    internal fun hasCachedPreview(context: Context, key: String): Boolean =
        File(File(context.cacheDir, PREVIEWS_DIR), "${key.hashCode()}.jpg").exists()

    internal fun cachedPreviewFile(context: Context, key: String): File =
        previewFile(context, key)

    private fun previewFile(context: Context, key: String) =
        File(File(context.cacheDir, PREVIEWS_DIR).apply { mkdirs() }, "${key.hashCode()}.jpg")

    private fun fastTileFile(context: Context, key: String) =
        File(File(context.cacheDir, FAST_TILES_DIR).apply { mkdirs() }, "${key.hashCode()}.jpg")

    /**
     * The gallery's small copy of a picture on the phone, as a preview: no
     * word with the camera at all. Off the main thread, the result on it.
     */
    private fun localPreview(context: Context, uri: Uri, done: (ByteArray?) -> Unit): () -> Unit {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        local.execute {
            if (cancelled.get()) return@execute
            val bytes = runCatching {
                val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.loadThumbnail(uri, android.util.Size(LOCAL_PREVIEW_SIDE, LOCAL_PREVIEW_SIDE), null)
                } else {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }?.let { decodeBounded(it, LOCAL_PREVIEW_SIDE) }
                }
                bitmap?.let { picture ->
                    java.io.ByteArrayOutputStream().use {
                        picture.compress(android.graphics.Bitmap.CompressFormat.JPEG, PREVIEW_QUALITY, it)
                        it.toByteArray()
                    }
                }
            }.onFailure { Log.w(Prefs.TAG, "No preview read from $uri", it) }.getOrNull()
            main.post { if (!cancelled.get()) done(bytes) }
        }
        return { cancelled.set(true) }
    }

    /** Previews of pictures on the phone, away from the camera's one thread. */
    private val local = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "camera-photos-local") }

    /** Guarded by synchronized(previewWaiters): who waits for the preview of each picture asked for. */
    private val previewWaiters = HashMap<String, MutableList<(ByteArray?) -> Unit>>()

    /** Raw network bytes fetched on the PTP thread, handed off to [previewProcessor] for CPU work. */
    private class RawPreview(
        val bytes: ByteArray,
        val info: FujiPtp.ObjectInfo?,
        val wholeJpeg: Boolean,
        val isVideo: Boolean,
        val isFullPreview: Boolean,
        val isFastThumb: Boolean = false,
    )

    /**
     * Pure PTP network stage: reads only what the camera must serve over Wi-Fi.
     *
     * For non-urgent grid tiles, pairs GetObjectInfo (0x1008) with standard PTP
     * GetThumb (0x100A) — matching official XApp's ImportImageModel.readImageInfoAndThumbnail
     * (reusing the active 0x1008 object when [lastInfoTarget] already matches). Falls back
     * to GetPartialObject (reusing the cached ObjectInfo) if a body refuses 0x100A;
     * full-screen viewer requests ([urgent] = true) always fetch the high-resolution
     * 640×480 / full embedded RAF preview into [PREVIEWS_DIR].
     */
    private fun fetchRawPreview(session: FujiPtp, handle: Int, slot: Int, urgent: Boolean, isRaw: Boolean = false): RawPreview? {
        if (!ensureSlot(session, slot)) return null
        val target = CameraListing.SlotHandle(slot, handle)
        var cachedInfo: FujiPtp.ObjectInfo? = null
        val canTryFastThumb = (fastThumbSuccess > 0 || fastThumbFailures < FAST_THUMB_MAX_FAILURES) &&
            (!urgent || (!isRaw && (fastThumbHighRes || fastThumbSuccess == 0)))
        if (canTryFastThumb) {
            if (CameraListing.needsObjectInfoBeforeThumb(lastInfoTarget, target)) {
                cachedInfo = readObjectInfo(session, handle, slot)
            }
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val fast = session.thumb(handle)
            if (fast != null) {
                fastThumbSuccess++
                val tookMs = android.os.SystemClock.elapsedRealtime() - startedAt
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(fast, 0, fast.size, bounds)
                val effectiveIsRaw = cachedInfo?.isRaw ?: isRaw
                val fullQuality = CameraListing.isFullQualityThumb(effectiveIsRaw, bounds.outWidth, bounds.outHeight)
                if (fullQuality) fastThumbHighRes = true
                if (!fastThumbLogged) {
                    fastThumbLogged = true
                    Diagnostics.note(
                        "First GetThumb (0x100A): ${bounds.outWidth}x${bounds.outHeight}, ${fast.size} B in ${tookMs}ms" +
                            if (fullQuality) " (promoted to full preview)" else "",
                    )
                }
                if (!urgent || fullQuality) {
                    return RawPreview(
                        bytes = fast,
                        info = cachedInfo,
                        wholeJpeg = false,
                        isVideo = false,
                        isFullPreview = fullQuality,
                        isFastThumb = true,
                    )
                }
            } else {
                fastThumbFailures++
                if (fastThumbSuccess == 0 && fastThumbFailures == FAST_THUMB_MAX_FAILURES) {
                    Diagnostics.note("GetThumb (0x100A) unavailable; falling back to GetObjectInfo + GetPartialObject")
                }
            }
        }
        // Not in the download's mode: the camera answers about half a second sooner. It serves
        // a file only once asked for its info, and leaves a read without it to time out.
        val info = cachedInfo ?: readObjectInfo(session, handle, slot)
        if (info.isRaw) {
            if (!urgent) {
                val head = FujiPtp.rafThumbnailHead(THUMBNAIL_HEAD) { offset, size -> session.partial(handle, offset, size) }
                if (head != null) {
                    return RawPreview(head, info = info, wholeJpeg = false, isVideo = false, isFullPreview = false)
                }
            }
            val jpeg = FujiPtp.rafJpeg(THUMBNAIL_HEAD) { offset, size -> session.partial(handle, offset, size) } ?: return null
            return RawPreview(jpeg, info = null, wholeJpeg = true, isVideo = false, isFullPreview = true)
        }
        val head = session.partial(handle, 0, THUMBNAIL_HEAD)
        return RawPreview(head, info = info, wholeJpeg = false, isVideo = info.isVideo, isFullPreview = true)
    }

    /** Parallel CPU stage on [previewProcessor]: extracts, orients, and crops without blocking PTP. */
    private fun processRawPreview(raw: RawPreview): ByteArray? {
        if (raw.isFastThumb) {
            return runCatching { upright(raw.bytes, raw.info, listOf(raw.bytes)) }.getOrNull()
                ?: runCatching { orientFastThumb(raw.bytes) }.getOrNull()
                ?: raw.bytes
        }
        if (raw.wholeJpeg) {
            return runCatching { upright(raw.bytes, null, listOf(raw.bytes)) }.getOrNull() ?: raw.bytes
        }
        if (raw.isVideo) return FujiPtp.embeddedJpeg(raw.bytes)
        return runCatching { upright(raw.bytes, raw.info) }.getOrNull() ?: FujiPtp.embeddedJpeg(raw.bytes)
    }

    /** Zero-decode passthrough for upright GetThumb JPEGs; rotates only when EXIF orientation != 0. */
    private fun orientFastThumb(bytes: ByteArray): ByteArray {
        val degrees = runCatching {
            androidx.exifinterface.media.ExifInterface(java.io.ByteArrayInputStream(bytes)).rotationDegrees
        }.getOrDefault(0)
        if (degrees % 360 == 0) return bytes
        val bitmap = decodeBounded(bytes, PREVIEW_SIDE) ?: return bytes
        val turned = android.graphics.Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height,
            android.graphics.Matrix().apply { setRotate(degrees.toFloat()) }, true,
        )
        return java.io.ByteArrayOutputStream().use {
            turned.compress(android.graphics.Bitmap.CompressFormat.JPEG, PREVIEW_QUALITY, it)
            it.toByteArray()
        }
    }

    /**
     * The largest preview in the head, fit for a big tile: next to the EXIF
     * thumbnail of 160×120 the camera keeps one of 640×480. Inspects dimensions
     * with inJustDecodeBounds first so smaller candidates are never decoded, and
     * skips Bitmap decode + JPEG re-encode completely when the preview is already
     * upright and matches the picture's aspect ratio (e.g. 4:3 GFX100S II shots).
     */
    private fun upright(
        head: ByteArray,
        info: FujiPtp.ObjectInfo?,
        previews: List<ByteArray> = FujiPtp.embeddedJpegs(head),
    ): ByteArray? {
        var bestBytes: ByteArray? = null
        var bestW = 0
        var bestH = 0
        for (candidate in previews) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(candidate, 0, candidate.size, bounds)
            if (bounds.outWidth > bestW && bounds.outHeight > 0) {
                bestBytes = candidate
                bestW = bounds.outWidth
                bestH = bounds.outHeight
            }
        }
        val chosen = bestBytes ?: return null
        val degrees = runCatching {
            androidx.exifinterface.media.ExifInterface(java.io.ByteArrayInputStream(head)).rotationDegrees
        }.getOrDefault(0)
        // Zero-decode fast path: upright, bounded, and matching aspect ratio (no black bars to crop).
        if (!CameraWifiPlan.needsBitmapTransform(bestW, bestH, info?.width ?: 0, info?.height ?: 0, degrees, PREVIEW_SIDE)) {
            return chosen
        }
        val preview = decodeBounded(chosen, PREVIEW_SIDE) ?: return null
        var crop = android.graphics.Rect(0, 0, preview.width, preview.height)
        // A raw's JPEG has no bars to cut: [info] is null for it.
        if (info != null && info.width > 0 && info.height > 0) {
            val ratio = info.width.toFloat() / info.height
            if (preview.width.toFloat() / preview.height < ratio) {
                val h = (preview.width / ratio).toInt()
                crop = android.graphics.Rect(0, (preview.height - h) / 2, preview.width, (preview.height + h) / 2)
            } else {
                val w = (preview.height * ratio).toInt()
                crop = android.graphics.Rect((preview.width - w) / 2, 0, (preview.width + w) / 2, preview.height)
            }
        }
        val turned = android.graphics.Bitmap.createBitmap(
            preview, crop.left, crop.top, crop.width(), crop.height(),
            android.graphics.Matrix().apply { setRotate(degrees.toFloat()) }, true,
        )
        return java.io.ByteArrayOutputStream().use {
            turned.compress(android.graphics.Bitmap.CompressFormat.JPEG, PREVIEW_QUALITY, it)
            it.toByteArray()
        }
    }

    /** Halved until no longer than [longest]: a raw's JPEG may be far larger than a tile. */
    private fun decodeBounded(bytes: ByteArray, longest: Int): android.graphics.Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > longest) sample *= 2
        return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /**
     * The JPEG inside a RAF on the phone, read by the offsets in its head, for
     * the decoder, which reads no raw; null for any other file. Off the main thread.
     */
    fun rafJpeg(context: Context, uri: Uri): ByteArray? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
            val channel = java.io.FileInputStream(descriptor.fileDescriptor).channel
            FujiPtp.rafJpeg(0) { offset, size ->
                val buffer = java.nio.ByteBuffer.allocate(size)
                while (buffer.hasRemaining() && channel.read(buffer, offset + buffer.position()) > 0) Unit
                buffer.array().copyOf(buffer.position())
            }
        }
    }.onFailure { Log.w(Prefs.TAG, "No JPEG read out of $uri", it) }.getOrNull()

    /**
     * The picture brought down on the worker; [done] on the main thread with
     * its copy, or with retry when it failed for a dropped link and goes on in
     * the next session. [position] is its place in an import, for the progress.
     */
    private fun fetchOnWorker(
        context: Context,
        photo: Photo,
        stoppable: Boolean = false,
        priority: Int = URGENT,
        position: Pair<Int, Int> = 0 to 1,
        cancelled: () -> Boolean = { false },
        done: (uri: Uri?, retry: Boolean) -> Unit,
    ) {
        val handle = photo.handle ?: return done(null, false)
        val issued = generation
        transfers++
        appContext = context.applicationContext
        CameraTransferService.sync(context, fromProgress = false)
        val finish = { uri: Uri?, error: Throwable? ->
            main.post {
                transfers = (transfers - 1).coerceAtLeast(0)
                progress = null
                if (uri != null && !recovering) reconnects = 0
                CameraTransferService.sync(context, fromProgress = false)
                done(uri, error != null && !cancelled() && carryOn(error, issued, stoppable))
            }
        }
        onWorker(priority) {
            // Whatever happens, finish is called once: the count of transfers depends on it.
            val result = runCatching {
                // Brought down meanwhile, as a picture opened during an import is.
                History(context).uri(photo.key)?.let { return@runCatching it }
                // Thrown away while it waited: not brought down at all.
                if (photo.key in History(context).trashed()) return@runCatching null
                if ((stoppable && stopping) || cancelled()) throw java.util.concurrent.CancellationException("stopped")
                // Its handle may name another picture in a later session.
                if (issued != generation) throw java.io.IOException("session ended")
                download(context, handle, photo.slot, stoppable, issued, position, cancelled)
            }
            result.exceptionOrNull()?.let {
                Log.w(Prefs.TAG, "Download of ${photo.filename} failed", it)
                Diagnostics.add("Download of ${photo.filename} failed: ${describe(it)}")
            }
            finish(result.getOrNull(), result.exceptionOrNull())
        }
    }

    /**
     * On the worker: the original, chunk by chunk, into a partial file kept
     * across a dropped Wi-Fi, then whole into MediaStore. A partial file left
     * from before is carried on from its last 512 byte boundary.
     */
    private fun download(
        context: Context,
        handle: Int,
        slot: Int,
        stoppable: Boolean,
        issued: Int,
        position: Pair<Int, Int>,
        cancelled: () -> Boolean = { false },
    ): Uri {
        val session = ptp ?: throw java.io.IOException("no session")
        if (!ensureSlot(session, slot)) throw FujiPtp.PtpException("Could not switch to card slot $slot")
        lastInfoTarget = null
        session.setProperty16(FujiPtp.DPC_COMPRESS, 2)
        try {
            val info = readObjectInfo(session, handle, slot)
            val prefs = Prefs(context)
            val taken = taken(info.captureDate)
            val fileKey = key(prefs.cameraAddress, info)
            val part = partFile(context, fileKey)
            try {
                java.io.RandomAccessFile(part, "rw").use { file ->
                    var offset = CameraTransfer.resumeOffset(file.length(), info.size)
                    file.setLength(offset)
                    file.seek(offset)
                    val resumedAt = offset
                    if (offset > 0) Diagnostics.note("Carrying on with ${info.filename} from $offset bytes")
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    val speed = CameraTransfer.Speed()
                    val throttle = CameraTransfer.Throttle(PROGRESS_EVERY_MS)
                    val report = { bytes: Long ->
                        val now = android.os.SystemClock.elapsedRealtime()
                        val rate = speed.add(now, bytes)
                        if (throttle.due(now)) {
                            val moved = TransferProgress(info.filename, bytes, info.size, rate, position.first, position.second, key = fileKey)
                            main.post {
                                if (issued != generation) return@post
                                progress = moved
                                progressed()
                            }
                        }
                    }
                    report(offset)
                    while (true) {
                        if ((stoppable && stopping) || cancelled()) throw java.util.concurrent.CancellationException("stopped")
                        val chunk = session.partial(handle, offset, FujiPtp.CHUNK)
                        file.write(chunk)
                        offset += chunk.size
                        report(offset)
                        when (CameraTransfer.afterChunk(info.isVideo, chunk.size, offset, info.size)) {
                            CameraTransfer.Next.MORE -> continue
                            CameraTransfer.Next.END -> break
                            // An IOException keeps the partial file and counts as a dropped link: resumed, never saved half.
                            CameraTransfer.Next.TRUNCATED -> throw java.io.IOException("Truncated transfer at $offset of ${info.size} bytes")
                            CameraTransfer.Next.PROBE -> {
                                // A short chunk is the end only if nothing comes after it; a camera that will not read past the end says so as an error.
                                val more = try {
                                    session.partial(handle, offset, FujiPtp.CHUNK)
                                } catch (error: FujiPtp.PtpException) {
                                    if (info.size > 0 && offset < info.size) {
                                        Log.w(Prefs.TAG, "${info.filename} refused past $offset of ${info.size} bytes, taken as its end", error)
                                    }
                                    null
                                }
                                // Refused by the camera: its end. Empty yet answered, short of the size: cut short.
                                if (more == null) break
                                if (more.isEmpty()) {
                                    if (info.size > 0 && offset < info.size) {
                                        throw java.io.IOException("Truncated transfer at $offset of ${info.size} bytes")
                                    }
                                    break
                                }
                                Log.i(Prefs.TAG, "${info.filename} went on past a short chunk at $offset bytes")
                                file.write(more)
                                offset += more.size
                                if (CameraTransfer.afterChunk(info.isVideo, more.size, offset, info.size) == CameraTransfer.Next.END) break
                            }
                        }
                    }
                    val seconds = (android.os.SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1) / 1000.0
                    Diagnostics.note(
                        "Imported ${info.filename}, $offset bytes, ${offset - resumedAt} of them in " +
                            String.format(Locale.ROOT, "%.1f s, %s/s", seconds, CameraTransfer.megabytes((offset - resumedAt) / seconds)),
                    )
                }
            } catch (error: java.util.concurrent.CancellationException) {
                part.delete()
                throw error
            }
            // Films into the same folder as the photos, the camera's own, as the video collection allows.
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, info.filename)
                put(MediaStore.MediaColumns.MIME_TYPE, FujiPtp.mimeType(info.filename))
                put(MediaStore.MediaColumns.RELATIVE_PATH, FujifilmCamera.picturesFolder(context))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (taken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, taken)
            }
            val resolver = context.contentResolver
            val uri = insert(context, info, values)
            try {
                resolver.openOutputStream(uri)!!.use { out -> part.inputStream().use { it.copyTo(out, FujiPtp.CHUNK) } }
                // Before the gallery sees it: its place put right where the camera's was stale. Never a raw's: ExifInterface would rewrite it.
                if (!info.isVideo && !info.isRaw) PhotoPlace.correct(context, uri, info.filename)
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (error: Exception) {
                resolver.delete(uri, null, null)
                throw error
            }
            part.delete()
            val key = key(prefs.cameraAddress, info)
            val history = History(context)
            if (key in history.trashed()) {
                // Thrown away while it came down: its copy goes to the trash too, not back among the pictures.
                val kept = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }, null, null)
                        true
                    } else {
                        resolver.delete(uri, null, null)
                        false
                    }
                }.getOrDefault(false)
                history.trash(key, info.filename, taken, uri.takeIf { kept }, keepOnCard = history.keepsOnCard(key))
            } else {
                history.add(key, uri, info.filename, taken)
            }
            PhotoCacheManager.evictCameraPreview(context, key)
            return uri
        } finally {
            lastInfoTarget = null
            runCatching { session.setProperty16(FujiPtp.DPC_COMPRESS, 0) }
        }
    }

    /**
     * Where a picture goes: a film among the films, a photo among the pictures.
     * A raw too, where the phone's MediaStore takes its type; one that refuses
     * it gets it in Download/<camera> instead.
     */
    private fun insert(context: Context, info: FujiPtp.ObjectInfo, values: ContentValues): Uri {
        val resolver = context.contentResolver
        if (info.isVideo) {
            return resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IllegalStateException("MediaStore refused ${info.filename}")
        }
        val pictures = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        if (!info.isRaw) return resolver.insert(pictures, values) ?: throw IllegalStateException("MediaStore refused ${info.filename}")
        val uri = try {
            resolver.insert(pictures, values)
        } catch (error: IllegalArgumentException) {
            Log.w(Prefs.TAG, "Pictures refused ${info.filename}: ${error.message}")
            null
        }
        if (uri != null) return uri
        Log.i(Prefs.TAG, "${info.filename} into Download instead")
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, FujifilmCamera.downloadsFolder(context))
        val downloads = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else pictures
        return resolver.insert(downloads, values)
            ?: throw IllegalStateException("MediaStore refused ${info.filename}")
    }

    /** Where a download is kept until whole; ones left over a week are given up. */
    private fun partFile(context: Context, key: String): File {
        val folder = File(context.cacheDir, PARTS_DIR).apply { mkdirs() }
        val old = System.currentTimeMillis() - PART_KEPT_MS
        folder.listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
        return File(folder, "${key.hashCode()}.part")
    }

    /** What makes a picture the same one again, as XApp keys it: date and file name, per camera. */
    private fun key(address: String, info: FujiPtp.ObjectInfo) = "$address|${info.captureDate}|${info.filename}"

    /**
     * "20261101T105400" in UTC: the camera's EXIF has the same moment in its
     * local time, with the offset beside it.
     */
    internal fun taken(captureDate: String): Long {
        // Read for every picture at every redraw of the gallery: no formatter made each time.
        if (captureDate.length < 15 || captureDate[8] != 'T') return 0L
        fun part(from: Int, to: Int) = captureDate.substring(from, to).toIntOrNull()
        val (year, month, day) = listOf(part(0, 4), part(4, 6), part(6, 8))
        val (hour, minute, second) = listOf(part(9, 11), part(11, 13), part(13, 15))
        if (listOf(year, month, day, hour, minute, second).any { it == null }) return 0L
        return runCatching {
            java.time.LocalDateTime.of(year!!, month!!, day!!, hour!!, minute!!, second!!).toEpochSecond(java.time.ZoneOffset.UTC) * 1000
        }.getOrDefault(0L)
    }

    /** From the camera's own date in the key where there is one: what was stored before was read as local time. */
    private fun takenOf(key: String, entry: JSONObject): Long =
        key.split('|').takeIf { it.size == 3 }?.get(1)?.let(::taken)?.takeIf { it > 0 } ?: entry.optLong("taken")

    /** What was imported, and where it went, so nothing is imported twice. */
    private class History(context: Context) {
        private val file = File(context.filesDir, "camera-photos.json")
        // Read off the main thread for the gallery too, never halfway through a write.
        private val json = runCatching { JSONObject(synchronized(CameraPhotos) { file.readText() }) }.getOrDefault(JSONObject())

        fun uri(key: String): Uri? =
            json.optJSONObject(key)?.takeUnless { it.optBoolean("trashed") }?.takeIf { it.has("uri") }?.optString("uri")?.let(Uri::parse)

        /** The copies on the phone. */
        fun all(): Map<String, JSONObject> = json.keys().asSequence().associateWith { json.getJSONObject(it) }
            .filterValues { !it.optBoolean("trashed") && it.has("uri") }

        /** Brought down once and deleted from the phone since: not brought down again by an import. */
        fun skipped(): Set<String> = json.keys().asSequence().filter { json.getJSONObject(it).optBoolean("skipped") }.toSet()

        fun skipAll(entries: List<Entry>) {
            if (entries.isEmpty()) return
            entries.forEach { json.put(it.key, JSONObject().put("skipped", true).put("name", it.name).put("taken", it.taken)) }
            synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }

        fun trashed(): Set<String> = json.keys().asSequence().filter { json.getJSONObject(it).optBoolean("trashed") }.toSet()

        /** Thrown away and to be deleted from the camera's card: not those thrown away while it was protected. */
        fun toDelete(): Set<String> = trashed().filterTo(HashSet()) { !keepsOnCard(it) }

        fun keepsOnCard(key: String): Boolean = json.optJSONObject(key)?.optBoolean("keepOnCard") == true

        /** [uri] is the copy in the phone's trash, kept so it can be restored; [keepOnCard] leaves the camera's original alone. */
        fun trash(key: String, name: String, taken: Long, uri: Uri?, keepOnCard: Boolean = false) {
            val entry = JSONObject().put("trashed", true).put("name", name).put("taken", taken)
            uri?.let { entry.put("uri", it.toString()) }
            if (keepOnCard) entry.put("keepOnCard", true)
            json.put(key, entry)
            synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }

        fun trashedCopies(): Map<String, JSONObject> = json.keys().asSequence().associateWith { json.getJSONObject(it) }
            .filterValues { it.optBoolean("trashed") && it.has("uri") }

        /** Deleted from the camera's card: still remembered while its copy is in the phone's trash. */
        fun offCard(key: String) {
            if (json.optJSONObject(key)?.has("uri") == true) return
            remove(key)
        }

        fun remove(key: String) {
            if (json.remove(key) != null) synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }

        /**
         * Reconciles History entries whose local MediaStore copy was deleted outside the app:
         * - Still on card -> mark skipped (removes broken URI so it shows as "on camera" without re-importing)
         * - Gone from card too -> remove completely so no ghost tile remains
         */
        fun reconcileMissing(missingKeys: List<String>, onAnyCard: Set<String>): Int {
            var changedCount = 0
            for (key in missingKeys) {
                val entry = json.optJSONObject(key) ?: continue
                if (entry.optBoolean("trashed")) continue
                when (PhotoCachePolicy.reconcileMissingLocal(key in onAnyCard)) {
                    PhotoCachePolicy.MissingLocalAction.MARK_SKIPPED -> {
                        val name = entry.optString("name")
                        val taken = entry.optLong("taken")
                        json.put(key, JSONObject().put("skipped", true).put("name", name).put("taken", taken))
                    }
                    PhotoCachePolicy.MissingLocalAction.REMOVE_HISTORY -> {
                        json.remove(key)
                    }
                }
                changedCount++
            }
            if (changedCount > 0) synchronized(CameraPhotos) { file.writeText(json.toString()) }
            return changedCount
        }

        class Entry(val key: String, val uri: Uri?, val name: String, val taken: Long)

        /** Imported, or thrown away: either way it is not imported again. */
        fun knows(key: String): Boolean = json.has(key)

        fun addAll(entries: List<Entry>) {
            if (entries.isEmpty()) return
            entries.forEach { json.put(it.key, JSONObject().put("uri", it.uri.toString()).put("name", it.name).put("taken", it.taken)) }
            synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }

        fun add(key: String, uri: Uri, name: String, taken: Long) {
            json.put(key, JSONObject().put("uri", uri.toString()).put("name", name).put("taken", taken))
            synchronized(CameraPhotos) { file.writeText(json.toString()) }
        }
    }

    // endregion

    /** Worker priorities, lowest first. */
    private const val URGENT = 0
    private const val PREVIEW = 1
    private const val IMPORT = 2
    private const val BACKFILL = 3

    private const val PRIMARY_JOIN_TIMEOUT_MS = 25_000
    private const val RETRY_JOIN_TIMEOUT_MS = 20_000
    private const val FALLBACK_JOIN_TIMEOUT_MS = 30_000
    private const val SAVED_JOIN_TIMEOUT_MS = 30_000
    private const val CONNECT_WINDOW_MS = 30_000L
    private const val REST_MS = 20_000L
    private const val HELD_REST_MS = 90_000L
    private const val LISTING_FILE = "camera-listing.json"
    private const val SYNCS_FILE = "camera-syncs.json"
    private const val SYNCS_KEPT = 3
    private const val THUMBNAIL_HEAD = 128 * 1024
    private const val PREFETCH_COUNT = 24
    private const val BACKFILL_START_DELAY_MS = 250L
    private const val FAST_THUMB_MAX_FAILURES = 3
    private const val PREVIEWS_DIR = "camera-previews"
    private const val FAST_TILES_DIR = "camera-fast-tiles"
    private const val FAST_TILE_WAIT_PREFIX = "fast-tile|"
    private const val OLD_PREVIEWS_DIR = "camera-thumbs"
    private const val PREVIEW_QUALITY = 88
    /** A tile's preview made from a copy on the phone: as large as the camera's own small one. */
    private const val LOCAL_PREVIEW_SIDE = 640
    /** The longest side a preview is decoded at. */
    private const val PREVIEW_SIDE = 2048
    private const val PARTS_DIR = "camera-partials"
    private const val EDIT_PREFIX = "edit|"
    private const val PART_KEPT_MS = 7 * 24 * 3600_000L
    private const val LOCK_TAG = "FFSync:camera"
    /** A wake lock that is never let go of still ends. */
    private const val WAKE_LIMIT_MS = 60 * 60_000L
    private const val CONNECT_LIMIT_MS = 90_000L
    private const val ACCEPT_TIMEOUT_MS = 60_000
    private const val REPLY_TIMEOUT_MS = 15_000
    private const val LIST_PROGRESS_EVERY = 25
    /** How long a rejoin waits for Bluetooth to wake the camera's Wi-Fi, and how often it looks. */
    private const val BLE_WAKE_WAIT_MS = 6_000L
    private const val BLE_WAKE_POLL_MS = 250L
    private const val PROGRESS_EVERY_MS = 300L
    /**
     * A copy on the phone with the camera's file name taken this close to the
     * camera's picture is that picture: wide enough for a copy whose time was
     * read in another zone, narrow enough for the camera's numbers coming round again.
     */
    private const val SAME_PICTURE_MS = 36 * 3600_000L
}
