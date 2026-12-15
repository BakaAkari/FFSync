package pl.mwgo.ffsync

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import pl.mwgo.ffsync.databinding.ActivityShutterBinding
import java.util.concurrent.Executors

/**
 * The flagship home, and the screen the notification opens: the camera's
 * status, the way into the gallery with its newest photos, and a remote
 * shutter dial that, held down, holds the camera's shutter button down too.
 * The pro shutter, the Wi-Fi import and the settings are in the dock, each the
 * only way to its place on this screen; the hero card opens the GPS and clock.
 */
class ShutterActivity : ScreenActivity() {

    private lateinit var binding: ActivityShutterBinding
    private var pressed = false
    /** Leaving the camera's Wi-Fi asked for while an import still runs: done once it stops. */
    private var disconnecting = false
    private var proSheet: ProShutterSheet? = null
    private var telemetrySheet: TelemetrySheet? = null
    private var switcherSheet: CameraSwitcherSheet? = null
    private var currentHeroRes: Int = 0
    /** Decodes the filmstrip off the main thread, one load at a time. */
    private val recentLoader = Executors.newSingleThreadExecutor { Thread(it, "home-recent") }
    private val main = Handler(Looper.getMainLooper())
    /** Bumped per load, so an older load finishing late does not overwrite a newer one. */
    private var recentGeneration = 0

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShutterBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyStudioInsets()
        // A camera already paired in the system's settings is taken as it is, without the settings screen.
        if (savedInstanceState == null) FujifilmCamera.autoSelectSinglePaired(this)
        val prefs = Prefs(this)
        binding.header.versionChip.text = getString(R.string.studio_version, BuildConfig.VERSION_NAME.substringBefore('-'))

        showLinkSwitch(prefs.cameraEnabled)
        binding.header.cameraPicker.setOnClickListener { openCameraSwitcher() }
        binding.header.trashButton.setOnClickListener { startActivity(Intent(this, TrashActivity::class.java)) }

        val dial = binding.deck.shutterButton
        dial.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> press(view, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> press(view, false)
            }
            false
        }
        // Talkback and switch access use a click: one photo, or the end of a running sequence.
        dial.setOnClickListener {
            if (!pressed && it.isAccessibilityFocused && !stopRunningSequence(it)) {
                CameraLinkService.instance?.run { shutter(true); shutter(false) }
            }
        }
        binding.browseCard.root.setOnClickListener {
            withMediaRead {
                startActivity(
                    Intent(this, PhotoViewerActivity::class.java).putExtra(PhotoViewerActivity.EXTRA_GRID, true)
                )
            }
        }
        // Held, it also brings down at once what is still only on the camera.
        binding.browseCard.root.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            withMediaRead {
                startActivity(
                    Intent(this, PhotoViewerActivity::class.java)
                        .putExtra(PhotoViewerActivity.EXTRA_GRID, true)
                        .putExtra(PhotoViewerActivity.EXTRA_SYNC, true)
                )
            }
            true
        }
        binding.xappButton.setOnClickListener { FujifilmCamera.openXApp(this) }
        binding.bottomDock.dockProShutter.setOnClickListener { openProShutter() }
        binding.deck.sequenceBar.setOnClickListener { openProShutter() }
        binding.deck.sequenceStopButton.setOnClickListener { stopRunningSequence(it) }
        binding.hero.root.setOnClickListener { openTelemetry() }
        // While on the camera's Wi-Fi it leaves it, stopping an import first.
        binding.bottomDock.dockSync.setOnClickListener {
            val wifiReachable = FujifilmCamera.mayBeOnWifi(this) && FujifilmCamera.wifiVisible(this)
            when {
                CameraPhotos.active -> disconnect()
                CameraLinkService.instance?.ready == true || wifiReachable -> withMediaRead { importNew() }
                else -> Toast.makeText(this, R.string.dock_sync_offline, Toast.LENGTH_LONG).show()
            }
        }
        binding.bottomDock.dockSettings.setOnClickListener { openSettings() }
        binding.hero.cameraWifiButton.setOnClickListener { CameraPhotos.connect(this) { update() } }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_CONNECT, false)) {
            CameraPhotos.connect(this) { update() }
        }
        // Nothing to talk to yet: the first start goes straight to choosing the camera.
        if (savedInstanceState == null && prefs.cameraAddress.isEmpty()) openSettings()
        // Started from the launcher, the gallery may be the first screen instead; this one is
        // then reached from its back button, and Back from the tiles leaves the app.
        if (savedInstanceState == null && prefs.cameraAddress.isNotEmpty() && prefs.openGalleryFirst &&
            intent.action == Intent.ACTION_MAIN &&
            !intent.getBooleanExtra(EXTRA_CONNECT, false) && !intent.getBooleanExtra(EXTRA_SHUTTER, false)
        ) {
            withMediaRead {
                startActivity(
                    Intent(this, PhotoViewerActivity::class.java)
                        .putExtra(PhotoViewerActivity.EXTRA_GRID, true)
                        .putExtra(PhotoViewerActivity.EXTRA_HOME, true)
                )
                finish()
            }
        }
        binding.xappButton.visibility =
            if (packageManager.getLaunchIntentForPackage("com.fujifilm.xapp") != null) View.VISIBLE else View.GONE
    }

    /** Edge to edge: the header below the status bar, the dock above the navigation bar, both clear of a cutout. */
    private fun applyStudioInsets() {
        val header = binding.header.root
        val dock = binding.bottomDock.root
        val headerTop = header.paddingTop
        val dockBottom = dock.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = bars.left, right = bars.right)
            header.updatePadding(top = headerTop + bars.top)
            dock.updatePadding(bottom = dockBottom + bars.bottom)
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        CameraLinkService.onChange = { update() }
        CameraLinkService.onSequenceChange = { showSequence() }
        CameraPhotos.onChange = { update() }
        CameraPhotos.onProgress = { showTransfer() }
        CameraAutoConnect.onStateChange = { update() }
        FujifilmCamera.onCameraChanged = { _, _ ->
            applyActiveCamera(animateHero = true)
            update()
            loadRecent()
        }
        val prefs = Prefs(this)
        applyActiveCamera(animateHero = false)
        showLinkSwitch(prefs.cameraEnabled)
        if (!CameraLinkService.running) FujifilmCamera.refresh(this)
        // Opened with the camera on: found and connected now, not when the background scan gets to it.
        CameraAutoConnect.startIfNeeded(this)
        ContextCompat.registerReceiver(
            this,
            wifiScanReceiver,
            IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
            ContextCompat.RECEIVER_EXPORTED,
        )
        // A fresh scan, so the Wi-Fi button does not depend on one made minutes ago.
        @Suppress("DEPRECATION")
        if (FujifilmCamera.mayBeOnWifi(this)) runCatching { getSystemService(WifiManager::class.java)?.startScan() }
        update()
        loadRecent()
    }

    override fun onPause() {
        super.onPause()
        // The sheets are only views of the service; a run goes on without them.
        proSheet?.dismiss()
        telemetrySheet?.dismiss()
        switcherSheet?.dismiss()
        runCatching { unregisterReceiver(wifiScanReceiver) }
        if (pressed) press(binding.deck.shutterButton, false)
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
        recentLoader.shutdownNow()
    }

    /** Updates the header title, hero body silhouette and sensor spec plate to match the active camera. */
    private fun applyActiveCamera(animateHero: Boolean) {
        val prefs = Prefs(this)
        val rawName = prefs.cameraName
        val displayName = rawName.ifEmpty { getString(R.string.camera_default_name) }
        val profile = CameraModel.identify(rawName)
        binding.header.cameraTitle.text = displayName
        binding.hero.heroSpecLabel.text = profile.specLabel
        if (currentHeroRes != profile.heroRes) {
            currentHeroRes = profile.heroRes
            val heroImg = binding.hero.heroCameraImage
            if (animateHero) {
                heroImg.animate().cancel()
                heroImg.alpha = 0.25f
                heroImg.setImageResource(profile.heroRes)
                heroImg.animate().alpha(1f).setDuration(HERO_FADE_MS).start()
            } else {
                heroImg.setImageResource(profile.heroRes)
            }
        }
    }

    private fun openCameraSwitcher() {
        val sheet = switcherSheet ?: CameraSwitcherSheet(
            context = this,
            onSwitched = {
                applyActiveCamera(animateHero = true)
                showLinkSwitch(Prefs(this).cameraEnabled)
                update()
                loadRecent()
            },
            onDismiss = { switcherSheet = null },
        ).also { switcherSheet = it }
        sheet.show()
    }

    private fun openSettings() = startActivity(Intent(this, CameraActivity::class.java))

    /** The same switch as on the camera settings screen: off, nothing runs at all. */
    private val linkSwitched = android.widget.CompoundButton.OnCheckedChangeListener { _, checked ->
        Prefs(this).cameraEnabled = checked
        FujifilmCamera.watch(this)
        update()
    }

    /** Shown as the settings have it, without that counting as the user switching it. */
    private fun showLinkSwitch(on: Boolean) {
        val switch = binding.header.linkCheck
        switch.setOnCheckedChangeListener(null)
        switch.isChecked = on
        switch.setOnCheckedChangeListener(linkSwitched)
    }

    private var afterMediaRead: (() -> Unit)? = null
    private val mediaReadRequest =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) {
            afterMediaRead?.invoke()
            afterMediaRead = null
            loadRecent()
        }

    /** Asked once before the camera's pictures are compared with the phone's: refused, the app only knows its own copies. */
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

    // region Recent photos

    /** The newest photos on the phone as the gallery card's filmstrip, and their count in its subtitle. */
    private fun loadRecent() {
        val app = applicationContext
        val generation = ++recentGeneration
        recentLoader.execute {
            val local = runCatching { CameraPhotos.photos(app).filter { it.uri != null } }.getOrDefault(emptyList())
            // A raw or a film may have no small copy to give: the next one stands in.
            val thumbs = local.asSequence().take(RECENT_TRIES).mapNotNull { photo -> photo.uri?.let { decodeThumb(app, it, RECENT_THUMB_PX) } }
                .take(RECENT_COUNT).toList()
            main.post {
                if (generation != recentGeneration || isDestroyed) {
                    thumbs.forEach(Bitmap::recycle)
                    return@post
                }
                showRecent(local.size, thumbs)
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

    private fun showRecent(count: Int, thumbs: List<Bitmap>) {
        binding.browseCard.gallerySubtext.text = if (count > 0) {
            resources.getQuantityString(R.plurals.gallery_sub_count, count, count)
        } else {
            getString(R.string.gallery_sub_empty)
        }
        val strip = binding.browseCard.recentStrip
        strip.removeAllViews()
        strip.visibility = if (thumbs.isEmpty()) View.GONE else View.VISIBLE
        val gap = (RECENT_GAP_DP * resources.displayMetrics.density).toInt()
        // Always four slots, so one or two photos keep the frame size of four.
        repeat(RECENT_COUNT) { index ->
            val frame = SquareImageView(this).apply {
                setBackgroundResource(R.drawable.bg_studio_thumb)
                clipToOutline = true
                scaleType = ImageView.ScaleType.CENTER_CROP
                thumbs.getOrNull(index)?.let(::setImageBitmap) ?: run { visibility = View.INVISIBLE }
            }
            strip.addView(frame, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = gap
            })
        }
    }

    // endregion

    private val wifiScanReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = update()
    }

    // region Pro shutter and telemetry

    private fun openProShutter() {
        val sheet = proSheet ?: ProShutterSheet(this) { proSheet = null }.also { proSheet = it }
        sheet.show()
    }

    private fun openTelemetry() {
        val sheet = telemetrySheet ?: TelemetrySheet(this) { telemetrySheet = null }.also { telemetrySheet = it }
        sheet.show()
    }

    /** Stops a running sequence with a firm buzz, so the dial and a run never fight; false when none runs. */
    private fun stopRunningSequence(view: View): Boolean {
        val service = CameraLinkService.instance ?: return false
        if (service.sequenceState !is ShutterSequence.State.Running) return false
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        service.stopSequence()
        Toast.makeText(this, R.string.pro_emergency_stopped, Toast.LENGTH_SHORT).show()
        return true
    }

    /** The deck's live bar, the dock's badge and the open sheet, from the service's run. */
    private fun showSequence() {
        val state = CameraLinkService.currentSequenceState() as? ShutterSequence.State.Running
        val dockLabel = binding.bottomDock.dockShutterLabel
        val bar = binding.deck.sequenceBar
        bar.visibility = if (state != null) View.VISIBLE else View.GONE
        if (state == null) {
            dockLabel.setText(R.string.dock_pro_shutter)
            dockLabel.setTextColor(ContextCompat.getColor(this, R.color.studio_text_primary))
            proSheet?.refresh()
            return
        }
        val plan = state.plan
        val clock = NdCalculator.formatClock(state.remainingMs)
        val held = state.shutterHeld && plan.holdMs > ShutterSequence.TAP_MS
        val count = if (plan.shotCount > 0) "${state.shotIndex}/${plan.shotCount}" else getString(R.string.pro_shot_nth, state.shotIndex)
        val elapsed = NdCalculator.formatClock(state.phaseTotalMs - state.remainingMs, ceil = false)
        binding.deck.sequenceTimerText.text = when {
            plan.mode == ShutterSequence.Mode.INTERVAL -> getString(R.string.pro_bar_interval, count, clock)
            state.phase == ShutterSequence.Phase.COUNTDOWN && plan.mode == ShutterSequence.Mode.SELF_TIMER ->
                getString(R.string.pro_bar_countdown, clock)
            state.phase == ShutterSequence.Phase.COUNTDOWN -> getString(R.string.pro_bar_predelay, clock)
            plan.mode == ShutterSequence.Mode.BULB ->
                getString(R.string.pro_bar_bulb, elapsed, NdCalculator.formatClock(state.phaseTotalMs))
            else -> getString(R.string.pro_notify_firing)
        }
        dockLabel.text = when {
            plan.mode == ShutterSequence.Mode.INTERVAL -> count
            plan.mode == ShutterSequence.Mode.BULB && state.phase == ShutterSequence.Phase.EXPOSING ->
                getString(R.string.pro_badge_bulb, elapsed)
            else -> clock
        }
        // Crimson while the shutter is held open, emerald while waiting.
        val live = ContextCompat.getColor(this, if (held) R.color.studio_crimson else R.color.studio_emerald)
        dockLabel.setTextColor(live)
        binding.deck.sequenceDot.backgroundTintList = android.content.res.ColorStateList.valueOf(live)
        proSheet?.refresh()
    }

    // endregion

    private fun importNew() {
        CameraPhotos.importNew(this) { count, stopped ->
            val folder = Prefs(this).cameraName.ifEmpty { getString(R.string.camera_default_name) }
            val message = when {
                stopped -> getString(R.string.photos_stopped, count)
                count == 0 -> getString(R.string.photos_nothing_new)
                else -> getString(R.string.photos_downloaded, count, folder)
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            update()
            loadRecent()
        }
        update()
    }

    /** An import stops at the end of its chunk before the Wi-Fi is left: a cut mid-transfer upsets the camera. */
    private fun disconnect() {
        if (CameraPhotos.downloading) {
            disconnecting = true
            CameraPhotos.stopImport()
        } else {
            CameraPhotos.close()
        }
        update()
    }

    private fun press(view: View, down: Boolean) {
        if (down && stopRunningSequence(view)) return
        if (down && CameraPhotos.active) return
        val link = CameraLinkService.instance?.takeIf { it.ready } ?: return
        if (down == pressed) return
        pressed = down
        view.performHapticFeedback(if (down) HapticFeedbackConstants.VIRTUAL_KEY else HapticFeedbackConstants.VIRTUAL_KEY_RELEASE)
        // The dial gives under the finger like a machined button.
        view.animate().cancel()
        if (down) {
            view.animate().scaleX(PRESSED_SCALE).scaleY(PRESSED_SCALE).setDuration(PRESS_MS).start()
        } else {
            view.animate().scaleX(1f).scaleY(1f).setDuration(RELEASE_MS).start()
        }
        link.shutter(down)
    }

    private fun update() {
        if (disconnecting && !CameraPhotos.downloading) {
            disconnecting = false
            CameraPhotos.close()
        }
        val prefs = Prefs(this)
        val ready = CameraLinkService.instance?.ready == true
        // On its Wi-Fi the camera takes no shutter.
        val joined = CameraPhotos.active
        val shutter = binding.deck.shutterButton
        val sequenceRunning = CameraLinkService.currentSequenceState() is ShutterSequence.State.Running
        // A running sequence keeps the dial live: touched, it stops the run.
        shutter.isEnabled = (ready && !joined) || sequenceRunning
        // Still the machined dial when out of reach, only dimmed.
        shutter.alpha = if (shutter.isEnabled) 1f else DIAL_DISABLED_ALPHA
        val (availability, availabilityColor) = when {
            joined -> R.string.shutter_avail_wifi to R.color.studio_amber
            ready -> R.string.status_bluetooth to R.color.studio_emerald
            else -> R.string.shutter_avail_bluetooth to R.color.studio_text_secondary
        }
        showPill(binding.deck.shutterAvailability, availability, ready && !joined, availabilityColor)

        val photos = CameraPhotos.state
        val busy = transferBusy()
        val wifiReachable = FujifilmCamera.mayBeOnWifi(this) && FujifilmCamera.wifiVisible(this)
        // Offline the dock's import only explains itself when tapped.
        binding.bottomDock.dockSync.alpha = if (ready || joined || wifiReachable) 1f else DOCK_OFFLINE_ALPHA
        showTransfer()

        val hero = binding.hero
        // Offered while the camera's Wi-Fi is in range and Bluetooth does not reach it.
        val offerWifi = !ready && photos !is CameraPhotos.State.Ready && !busy && wifiReachable
        hero.cameraWifiButton.visibility = if (offerWifi) View.VISIBLE else View.GONE
        binding.header.statusDot.backgroundTintList =
            ContextCompat.getColorStateList(this, CameraStatus.current(this, prefs).color)
        // The last failure stays readable until the next try.
        hero.stateText.text = when {
            prefs.cameraAddress.isEmpty() -> getString(R.string.camera_state_unchosen)
            !prefs.cameraEnabled -> getString(R.string.status_off)
            photos is CameraPhotos.State.Failed -> photos.reason
            joined -> getString(R.string.status_wifi)
            ready -> getString(R.string.status_bluetooth)
            FujifilmCamera.isOn(this) -> getString(R.string.camera_sync_connecting)
            CameraAutoConnect.searching -> getString(R.string.camera_state_searching)
            CameraLinkService.running -> getString(R.string.camera_sync_connecting)
            else -> getString(R.string.camera_state_disconnected)
        }
        showPill(hero.chipGeo, R.string.chip_studio_geo, prefs.cameraGeoEnabled)
        showPill(hero.chipRaw, if (prefs.cameraRaw) R.string.chip_studio_raw else R.string.chip_studio_jpg, prefs.cameraRaw)
        showPill(
            hero.chipProtect,
            if (prefs.cameraDeleteAllowed) R.string.chip_studio_delete else R.string.chip_studio_protect,
            !prefs.cameraDeleteAllowed,
        )
        showSequence()
        telemetrySheet?.refresh()
        switcherSheet?.refresh()
    }

    /** A studio pill, lit emerald when [on]; otherwise muted, its text in [color]. */
    private fun showPill(pill: TextView, @StringRes text: Int, on: Boolean, color: Int = R.color.studio_text_secondary) {
        pill.setText(text)
        pill.setBackgroundResource(if (on) R.drawable.bg_studio_pill_emerald else R.drawable.bg_studio_pill)
        pill.setTextColor(ContextCompat.getColor(this, if (on) R.color.studio_emerald else color))
    }

    /** Getting connected, or connected again after a drop in the middle of an import. */
    private fun transferBusy(): Boolean =
        CameraPhotos.state is CameraPhotos.State.Busy && (CameraPhotos.importing == null || CameraPhotos.reconnecting)

    /** The ring around the dock's Wi-Fi icon, its label, and the hero's detail line: how far the import is, and at what speed. */
    private fun showTransfer() {
        val dock = binding.bottomDock
        val importing = CameraPhotos.importing?.takeUnless { CameraPhotos.reconnecting }
        val busy = transferBusy()
        val progress = CameraPhotos.progress
        val ring = dock.downloadProgress
        ring.visibility = if (importing != null || busy) View.VISIBLE else View.INVISIBLE
        if (importing != null) {
            ring.isIndeterminate = false
            val percent = progress?.let(CameraTransfer::overallPercent) ?: (importing.first * 100 / importing.second.coerceAtLeast(1))
            ring.setProgressCompat(percent, true)
        } else if (busy && !ring.isIndeterminate) {
            ring.visibility = View.INVISIBLE
            ring.isIndeterminate = true
            ring.visibility = View.VISIBLE
        }
        val speed = progress?.bytesPerSecond?.takeIf { it > 0 }?.let { "${CameraTransfer.megabytes(it)}/s" }
        dock.downloadText.text = when {
            importing != null -> listOfNotNull(getString(R.string.dock_progress, importing.first + 1, importing.second), speed)
                .joinToString(" · ")
            busy -> getString(R.string.status_connecting)
            CameraPhotos.downloading -> getString(R.string.empty_action_stop)
            CameraPhotos.active -> getString(R.string.dock_disconnect)
            else -> getString(R.string.dock_sync)
        }
        // Crimson while a tap would stop or leave, as the shutter's own stop colour.
        dock.downloadText.setTextColor(
            ContextCompat.getColor(this, if (CameraPhotos.active) R.color.studio_crimson else R.color.studio_text_primary)
        )
        dock.dockSync.contentDescription = getString(
            when {
                CameraPhotos.downloading -> R.string.photos_download_stop
                CameraPhotos.active -> R.string.photos_camera_disconnect
                else -> R.string.photos_download_new
            }
        )
        val prefs = Prefs(this)
        binding.hero.statusDetail.text = when {
            importing != null -> progress?.let(CameraTransfer::describeWithEta)
                ?: getString(R.string.photos_progress, importing.first + 1, importing.second)
            busy -> (CameraPhotos.state as CameraPhotos.State.Busy).let { it.detail ?: getString(it.step) }
            prefs.cameraAddress.isEmpty() -> getString(R.string.studio_detail_unchosen)
            !prefs.cameraEnabled -> getString(R.string.studio_detail_off)
            CameraPhotos.active -> getString(R.string.studio_detail_joined)
            CameraPhotos.state is CameraPhotos.State.Failed -> getString(R.string.studio_detail_retry)
            CameraLinkService.instance?.ready == true -> getString(R.string.studio_detail_ready)
            CameraAutoConnect.searching -> getString(R.string.studio_detail_searching)
            else -> getString(R.string.studio_detail_listening)
        }
    }

    companion object {
        /** Opened to join the camera's Wi-Fi straight away. */
        const val EXTRA_CONNECT = "connect"
        /** Opened for the shutter itself, from the gallery: never sent on to the gallery. */
        const val EXTRA_SHUTTER = "shutter"
        private const val DIAL_DISABLED_ALPHA = 0.45f
        private const val DOCK_OFFLINE_ALPHA = 0.48f
        private const val PRESSED_SCALE = 0.92f
        private const val PRESS_MS = 55L
        private const val RELEASE_MS = 110L
        private const val HERO_FADE_MS = 220L
        /** The filmstrip's frames, and how many of the newest photos are tried for them. */
        private const val RECENT_COUNT = 4
        private const val RECENT_TRIES = 12
        private const val RECENT_THUMB_PX = 220
        private const val RECENT_GAP_DP = 4
    }
}
