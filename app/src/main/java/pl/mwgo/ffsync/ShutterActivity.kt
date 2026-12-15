package pl.mwgo.ffsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import pl.mwgo.ffsync.ui.SettingsController
import pl.mwgo.ffsync.ui.components.FloatingGlassNavBar
import pl.mwgo.ffsync.ui.components.FujiIcons
import pl.mwgo.ffsync.ui.components.NavItemSpec
import pl.mwgo.ffsync.ui.components.StatusPill
import pl.mwgo.ffsync.ui.screens.CameraSwitcherModal
import pl.mwgo.ffsync.ui.screens.FujiHubScreen
import pl.mwgo.ffsync.ui.screens.FujiSettingsScreen
import pl.mwgo.ffsync.ui.screens.FujiShutterScreen
import pl.mwgo.ffsync.ui.screens.RecentPhotosSnapshot
import pl.mwgo.ffsync.ui.screens.TelemetryModal
import pl.mwgo.ffsync.ui.shader.obsidianShaderBackground
import pl.mwgo.ffsync.ui.shader.rememberDeviceTilt
import pl.mwgo.ffsync.ui.shader.rememberShaderTime
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiLinkTheme
import pl.mwgo.ffsync.ui.theme.FujiMotion
import java.util.concurrent.Executors

/**
 * Flagship Obsidian Studio × Fujifilm Compose application shell.
 * Hosts three floating-glass tabs: Camera Hub, Machined Pro Shutter, and Minimalist Settings.
 */
class ShutterActivity : ScreenActivity() {

    private lateinit var settingsController: SettingsController

    private var stateTick by mutableIntStateOf(0)
    private var recentSnapshot by mutableStateOf(RecentPhotosSnapshot())
    private var disconnecting = false
    private var xappInstalled = false

    private val recentLoader = Executors.newSingleThreadExecutor { Thread(it, "home-recent") }
    private val main = Handler(Looper.getMainLooper())
    private var recentGeneration = 0

    private var afterMediaRead: (() -> Unit)? = null
    private val mediaReadRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            afterMediaRead?.invoke()
            afterMediaRead = null
            loadRecent()
        }

    private val wifiScanReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = bumpState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        if (savedInstanceState == null) FujifilmCamera.autoSelectSinglePaired(this)
        val prefs = Prefs(this)

        settingsController = SettingsController(this) { bumpState() }
        xappInstalled = packageManager.getLaunchIntentForPackage("com.fujifilm.xapp") != null

        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_CONNECT, false)) {
            CameraPhotos.connect(this) { bumpState() }
        }

        // Launched from the home screen with "Open gallery on launch" enabled.
        if (savedInstanceState == null && prefs.cameraAddress.isNotEmpty() && prefs.openGalleryFirst &&
            intent.action == Intent.ACTION_MAIN &&
            !intent.getBooleanExtra(EXTRA_CONNECT, false) && !intent.getBooleanExtra(EXTRA_SHUTTER, false)
        ) {
            withMediaRead {
                startActivity(
                    Intent(this, PhotoViewerActivity::class.java)
                        .putExtra(PhotoViewerActivity.EXTRA_GRID, true)
                        .putExtra(PhotoViewerActivity.EXTRA_HOME, true),
                )
                finish()
            }
            return
        }

        val initialTab = when {
            intent.getBooleanExtra(EXTRA_SHUTTER, false) -> 1
            prefs.cameraAddress.isEmpty() -> 2
            else -> 0
        }

        setContent {
            FujiLinkTheme {
                FujiLinkAppShell(
                    initialTab = initialTab,
                    stateTick = stateTick,
                    recent = recentSnapshot,
                    xappInstalled = xappInstalled,
                    settingsController = settingsController,
                    onOpenGallery = ::openGallery,
                    onOpenTrash = { startActivity(Intent(this, TrashActivity::class.java)) },
                    onPrimaryWifiAction = ::handlePrimaryWifiAction,
                    onConnectWifiDirectly = { CameraPhotos.connect(this) { bumpState() } },
                    onToggleBackgroundLink = ::toggleBackgroundLink,
                    onOpenXApp = { FujifilmCamera.openXApp(this) },
                    onCameraSwitched = { name ->
                        Toast.makeText(this, getString(R.string.switcher_switched, name), Toast.LENGTH_SHORT).show()
                        settingsController.refresh()
                        bumpState()
                        loadRecent()
                    },
                    onRefresh = { bumpState() },
                    onToast = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        CameraLinkService.onChange = { bumpState() }
        CameraLinkService.onSequenceChange = { bumpState() }
        CameraPhotos.onChange = { bumpState() }
        CameraPhotos.onProgress = { bumpState() }
        CameraAutoConnect.onStateChange = { bumpState() }
        FujifilmCamera.onCameraChanged = { _, _ ->
            settingsController.refresh()
            bumpState()
            loadRecent()
        }
        settingsController.onResume(autoScanNearby = false)
        if (!CameraLinkService.running) FujifilmCamera.refresh(this)
        CameraAutoConnect.startIfNeeded(this)
        ContextCompat.registerReceiver(
            this,
            wifiScanReceiver,
            IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
            ContextCompat.RECEIVER_EXPORTED,
        )
        @Suppress("DEPRECATION")
        if (FujifilmCamera.mayBeOnWifi(this)) runCatching { getSystemService(WifiManager::class.java)?.startScan() }
        bumpState()
        loadRecent()
    }

    override fun onPause() {
        super.onPause()
        runCatching { unregisterReceiver(wifiScanReceiver) }
        settingsController.onPause()
        CameraLinkService.onChange = null
        CameraLinkService.onSequenceChange = null
        CameraPhotos.onChange = null
        CameraPhotos.onProgress = null
        CameraAutoConnect.onStateChange = null
        FujifilmCamera.onCameraChanged = null
        CameraAutoConnect.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        settingsController.onDestroy()
        recentLoader.shutdownNow()
    }

    private fun bumpState() {
        if (disconnecting && !CameraPhotos.downloading) {
            disconnecting = false
            CameraPhotos.close()
        }
        stateTick++
    }

    private fun toggleBackgroundLink(checked: Boolean) {
        Prefs(this).cameraEnabled = checked
        if (checked && !settingsController.hasBluetooth()) settingsController.requestBluetooth()
        FujifilmCamera.watch(this)
        bumpState()
    }

    private fun openGallery(directSync: Boolean) {
        withMediaRead {
            val intent = Intent(this, PhotoViewerActivity::class.java)
                .putExtra(PhotoViewerActivity.EXTRA_GRID, true)
            if (directSync) intent.putExtra(PhotoViewerActivity.EXTRA_SYNC, true)
            startActivity(intent)
        }
    }

    private fun handlePrimaryWifiAction() {
        val wifiReachable = FujifilmCamera.mayBeOnWifi(this) && FujifilmCamera.wifiVisible(this)
        when {
            CameraPhotos.active -> disconnectWifi()
            CameraLinkService.instance?.ready == true || wifiReachable -> withMediaRead { importNew() }
            else -> Toast.makeText(this, R.string.dock_sync_offline, Toast.LENGTH_LONG).show()
        }
    }

    private fun importNew() {
        CameraPhotos.importNew(this) { count, stopped ->
            val folder = Prefs(this).cameraName.ifEmpty { getString(R.string.camera_default_name) }
            val message = when {
                stopped -> getString(R.string.photos_stopped, count)
                count == 0 -> getString(R.string.photos_nothing_new)
                else -> getString(R.string.photos_downloaded, count, folder)
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            bumpState()
            loadRecent()
        }
        bumpState()
    }

    private fun disconnectWifi() {
        if (CameraPhotos.downloading) {
            disconnecting = true
            CameraPhotos.stopImport()
        } else {
            CameraPhotos.close()
        }
        bumpState()
    }

    private fun withMediaRead(then: () -> Unit) {
        val prefs = Prefs(this)
        if (Permissions.hasMediaRead(this) || prefs.mediaReadAsked) {
            then()
            return
        }
        prefs.mediaReadAsked = true
        afterMediaRead = then
        mediaReadRequest.launch(Permissions.mediaRead)
    }

    private fun loadRecent() {
        val app = applicationContext
        val generation = ++recentGeneration
        recentLoader.execute {
            val local = runCatching { CameraPhotos.photos(app).filter { it.uri != null } }.getOrDefault(emptyList())
            val thumbs = local.asSequence()
                .take(RECENT_TRIES)
                .mapNotNull { photo -> photo.uri?.let { decodeThumb(app, it, RECENT_THUMB_PX) } }
                .take(RECENT_COUNT)
                .toList()
            main.post {
                if (generation != recentGeneration || isDestroyed) {
                    thumbs.forEach(Bitmap::recycle)
                    return@post
                }
                recentSnapshot = RecentPhotosSnapshot(count = local.size, thumbs = thumbs)
            }
        }
    }

    private fun decodeThumb(context: Context, uri: Uri, side: Int): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.contentResolver.loadThumbnail(uri, Size(side, side), null)
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= side) sample *= 2
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        }
    }.getOrNull()

    companion object {
        /** Opened to join the camera's Wi-Fi straight away. */
        const val EXTRA_CONNECT = "connect"
        /** Opened for the shutter itself, from the gallery: never sent on to the gallery. */
        const val EXTRA_SHUTTER = "shutter"
        private const val RECENT_COUNT = 4
        private const val RECENT_TRIES = 12
        private const val RECENT_THUMB_PX = 220
    }
}

@Composable
private fun FujiLinkAppShell(
    initialTab: Int,
    stateTick: Int,
    recent: RecentPhotosSnapshot,
    xappInstalled: Boolean,
    settingsController: SettingsController,
    onOpenGallery: (directSync: Boolean) -> Unit,
    onOpenTrash: () -> Unit,
    onPrimaryWifiAction: () -> Unit,
    onConnectWifiDirectly: () -> Unit,
    onToggleBackgroundLink: (Boolean) -> Unit,
    onOpenXApp: () -> Unit,
    onCameraSwitched: (String) -> Unit,
    onRefresh: () -> Unit,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { Prefs(context) }

    var currentTab by rememberSaveable { mutableIntStateOf(initialTab) }
    var showSwitcher by remember { mutableStateOf(false) }
    var showTelemetry by remember { mutableStateOf(false) }

    val tilt = rememberDeviceTilt()
    val shaderTime by rememberShaderTime()

    val status = remember(stateTick) { CameraStatus.current(context, prefs) }
    val activeName = remember(stateTick) { prefs.cameraName }
    val runningSeq = remember(stateTick) { CameraLinkService.currentSequenceState() as? ShutterSequence.State.Running }

    val (topText, topColor, topPulsing) = when (status) {
        CameraStatus.WIFI -> Triple(stringResource(R.string.pill_wifi), FujiColors.Emerald, false)
        CameraStatus.BLUETOOTH -> Triple(stringResource(R.string.pill_ble), FujiColors.Emerald, false)
        CameraStatus.CONNECTING, CameraStatus.SEARCHING -> Triple(stringResource(R.string.pill_linking), FujiColors.Amber, true)
        CameraStatus.FAILED -> Triple(stringResource(R.string.pill_error), FujiColors.Vermilion, false)
        CameraStatus.OFF -> Triple(stringResource(R.string.pill_off), FujiColors.TextMuted, false)
        CameraStatus.UNCHOSEN, CameraStatus.STANDBY -> Triple(stringResource(R.string.pill_offline), FujiColors.TextMuted, false)
    }

    val ambientAccent by animateColorAsState(
        targetValue = when (status) {
            CameraStatus.WIFI, CameraStatus.BLUETOOTH -> FujiColors.Emerald
            CameraStatus.CONNECTING, CameraStatus.SEARCHING -> FujiColors.Amber
            CameraStatus.FAILED -> FujiColors.Vermilion
            else -> FujiColors.Brass
        },
        animationSpec = FujiMotion.effectsDefault(),
        label = "ambientAccent",
    )
    val ambientIntensity by animateFloatAsState(
        targetValue = if (status.linked) 0.92f else 0.34f,
        animationSpec = FujiMotion.effectsDefault(),
        label = "ambientIntensity",
    )

    val shutterBadgeColor = when {
        runningSeq != null && runningSeq.shutterHeld -> FujiColors.VermilionBright
        runningSeq != null -> FujiColors.Emerald
        else -> null
    }
    val navItems = listOf(
        NavItemSpec(stringResource(R.string.tab_camera), FujiIcons.Camera),
        NavItemSpec(stringResource(R.string.tab_shutter), FujiIcons.Shutter, badgeColor = shutterBadgeColor),
        NavItemSpec(stringResource(R.string.tab_settings), FujiIcons.Sliders),
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .obsidianShaderBackground(
                accent = ambientAccent,
                intensity = ambientIntensity,
                tilt = tilt,
                time = shaderTime,
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            // Precision Fujifilm Brand Header + Quick Multi-Camera Switcher Pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { showSwitcher = true }
                        .padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (status.linked) FujiColors.Emerald else FujiColors.Vermilion),
                    )
                    Spacer(Modifier.width(8.dp))
                    if (activeName.isNotEmpty()) {
                        Text(
                            text = activeName,
                            color = FujiColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.brand_fuji),
                            color = FujiColors.Emerald,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 2.2.sp,
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.brand_link),
                            color = FujiColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 2.2.sp,
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = FujiIcons.ChevronDown,
                        contentDescription = stringResource(R.string.switcher_open),
                        tint = FujiColors.TextSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }

                Spacer(Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                StatusPill(text = topText, dotColor = topColor, pulsing = topPulsing)
            }

            // M3 Expressive Spring Tab Transitions
            AnimatedContent(
                targetState = currentTab,
                transitionSpec = {
                    val dir = if (targetState > initialState) 1 else -1
                    (fadeIn(FujiMotion.effectsFast()) +
                        slideInHorizontally(FujiMotion.spatialDefault()) { it / 14 * dir }) togetherWith
                        (fadeOut(FujiMotion.effectsFast()) +
                            slideOutHorizontally(FujiMotion.spatialDefault()) { -it / 16 * dir })
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                label = "fujiTabs",
            ) { tab ->
                when (tab) {
                    0 -> FujiHubScreen(
                        stateTick = stateTick,
                        recent = recent,
                        tilt = tilt,
                        shaderTime = shaderTime,
                        xappInstalled = xappInstalled,
                        onOpenTelemetry = { showTelemetry = true },
                        onOpenGallery = onOpenGallery,
                        onOpenShutterTab = { currentTab = 1 },
                        onOpenTrash = onOpenTrash,
                        onPrimaryWifiAction = onPrimaryWifiAction,
                        onConnectWifiDirectly = onConnectWifiDirectly,
                        onToggleBackgroundLink = onToggleBackgroundLink,
                        onOpenXApp = onOpenXApp,
                    )

                    1 -> FujiShutterScreen(
                        stateTick = stateTick,
                        tilt = tilt,
                        onToast = onToast,
                        onRefresh = onRefresh,
                    )

                    else -> FujiSettingsScreen(
                        stateTick = stateTick,
                        settings = settingsController.state,
                        onSelectCamera = settingsController::selectCamera,
                        onToggleAutoSwitch = settingsController::setAutoSwitch,
                        onToggleNearbyScan = settingsController::toggleNearbyScan,
                        onToggleShowAllNearby = settingsController::setShowAllNearby,
                        onPairNearby = settingsController::pairNearby,
                        onToggleGeo = settingsController::setGeoEnabled,
                        onSelectGeoInterval = settingsController::setGeoInterval,
                        onToggleRaw = settingsController::setRaw,
                        onToggleFastList = settingsController::setFastList,
                        onToggleGalleryFirst = settingsController::setGalleryFirst,
                        onToggleGalleryAutoConnect = settingsController::setGalleryAutoConnect,
                        onToggleCameraDelete = settingsController::setCameraDeleteAllowed,
                        onClearCache = settingsController::clearImageCache,
                        onRequestBluetooth = settingsController::requestBluetooth,
                        onRequestNotifications = settingsController::requestNotifications,
                        onRequestLocation = settingsController::requestLocation,
                        onRequestCompanion = settingsController::requestCompanion,
                        onCopyDiagnostics = settingsController::copyDiagnostics,
                    )
                }
            }
        }

        // Floating Liquid-Glass Spring Bottom Navigation Bar
        FloatingGlassNavBar(
            items = navItems,
            selectedIndex = currentTab,
            onSelect = { currentTab = it },
            tilt = tilt,
            time = shaderTime,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    if (showSwitcher) {
        CameraSwitcherModal(
            stateTick = stateTick,
            onSwitched = onCameraSwitched,
            onManageDevices = { currentTab = 2 },
            onDismiss = { showSwitcher = false },
        )
    }

    if (showTelemetry) {
        TelemetryModal(
            stateTick = stateTick,
            onOpenSettings = { currentTab = 2 },
            onRefresh = onRefresh,
            onDismiss = { showTelemetry = false },
        )
    }
}
