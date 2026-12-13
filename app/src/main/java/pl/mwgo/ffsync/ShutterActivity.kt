package pl.mwgo.ffsync

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.PopupMenu
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import pl.mwgo.ffsync.databinding.ActivityShutterBinding
import pl.mwgo.ffsync.databinding.ItemFilmBinding
import pl.mwgo.ffsync.databinding.SheetFilmHintBinding

/**
 * A remote shutter button for the Fujifilm camera, the app's first screen and
 * the one its notification opens. Held down, it holds the camera's shutter
 * button down too. The camera settings are behind the gear in the bar.
 */
class ShutterActivity : ScreenActivity() {

    private lateinit var binding: ActivityShutterBinding
    private var pressed = false
    /** Leaving the camera's Wi-Fi asked for while an import still runs: done once it stops. */
    private var disconnecting = false
    private var hintFix: Location? = null
    private var hintLocating: CancellationSignal? = null
    private var hintSheet: BottomSheetDialog? = null
    private var hintViews: SheetFilmHintBinding? = null
    private var hintSubject = FilmHint.Subject.LANDSCAPE

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityShutterBinding.inflate(layoutInflater)
        setContentView(binding.root)
        useToolbar(binding.toolbar, showUp = false)
        // Clear of the navigation bar, so the last card scrolls out from under it.
        padFromInsets(binding.scroll)
        val prefs = Prefs(this)
        binding.shutterVersion.text = getString(R.string.app_version, BuildConfig.VERSION_NAME)

        showLinkSwitch(prefs.cameraEnabled)

        binding.deck.shutterButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> press(view, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> press(view, false)
            }
            false
        }
        // Talkback and switch access use a click: one photo.
        binding.deck.shutterButton.setOnClickListener {
            if (!pressed && it.isAccessibilityFocused) {
                CameraLinkService.instance?.run { shutter(true); shutter(false) }
            }
        }
        // While on the camera's Wi-Fi the button leaves it, stopping an import first.
        binding.actions.downloadCard.setOnClickListener {
            if (CameraPhotos.active) disconnect() else withMediaRead { importNew() }
        }
        binding.actions.browseCard.setOnClickListener {
            withMediaRead {
                startActivity(
                    Intent(this, PhotoViewerActivity::class.java).putExtra(PhotoViewerActivity.EXTRA_GRID, true)
                )
            }
        }
        // Held, it also brings down at once what is still only on the camera.
        binding.actions.browseCard.setOnLongClickListener {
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
        listOf(
            binding.film.subjectLandscape to FilmHint.Subject.LANDSCAPE,
            binding.film.subjectPortrait to FilmHint.Subject.PORTRAIT,
            binding.film.subjectStreet to FilmHint.Subject.STREET,
            binding.film.subjectDetail to FilmHint.Subject.DETAIL,
            binding.film.subjectIndoor to FilmHint.Subject.INDOOR,
        ).forEach { (button, subject) -> button.setOnClickListener { openHint(subject) } }
        binding.status.cameraWifiButton.setOnClickListener { CameraPhotos.connect(this) { update() } }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_CONNECT, false)) {
            CameraPhotos.connect(this) { update() }
        }
        // Nothing to talk to yet: the first start goes straight to choosing the camera.
        if (savedInstanceState == null && prefs.cameraAddress.isEmpty()) openSettings()
        // Started from the launcher, the gallery may be the first screen instead; this one is
        // then reached from its header, and Back from the tiles leaves the app.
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

    override fun onResume() {
        super.onResume()
        CameraLinkService.onChange = { update() }
        CameraPhotos.onChange = { update() }
        CameraPhotos.onProgress = { showTransfer() }
        val prefs = Prefs(this)
        supportActionBar?.title = prefs.cameraName.ifEmpty { getString(R.string.camera_default_name) }
        showLinkSwitch(prefs.cameraEnabled)
        if (!CameraLinkService.running) FujifilmCamera.refresh(this)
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
        binding.root.post(hintTick)
    }

    override fun onPause() {
        super.onPause()
        binding.root.removeCallbacks(hintTick)
        hintLocating?.cancel()
        hintLocating = null
        hintSheet?.dismiss()
        runCatching { unregisterReceiver(wifiScanReceiver) }
        if (pressed) press(binding.deck.shutterButton, false)
        CameraLinkService.onChange = null
        CameraPhotos.onChange = null
        CameraPhotos.onProgress = null
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.shutter, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_settings -> {
            openSettings()
            true
        }
        R.id.action_trash -> {
            startActivity(Intent(this, TrashActivity::class.java))
            true
        }
        else -> super.onOptionsItemSelected(item)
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
        val switch = binding.status.linkCheck
        switch.setOnCheckedChangeListener(null)
        switch.isChecked = on
        switch.setOnCheckedChangeListener(linkSwitched)
    }

    private var afterMediaRead: (() -> Unit)? = null
    private val mediaReadRequest =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) {
            afterMediaRead?.invoke()
            afterMediaRead = null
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

    private val wifiScanReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = update()
    }

    // region Film hint

    /** The light changes by the minute; a fresh place is asked for every few. */
    private val hintTick = object : Runnable {
        override fun run() {
            locateForHint()
            showHint()
            binding.root.postDelayed(this, HINT_TICK_MS)
        }
    }

    private fun Location.ageMs() = (SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos) / 1_000_000

    @SuppressLint("MissingPermission")
    private fun locateForHint() {
        val manager = getSystemService(LocationManager::class.java) ?: return
        if (!Permissions.hasForegroundLocation(this) || !manager.isLocationEnabled) return
        val known = manager.allProviders
            .mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.elapsedRealtimeNanos }
        if (known != null && known.elapsedRealtimeNanos > (hintFix?.elapsedRealtimeNanos ?: 0L)) hintFix = known
        val stale = hintFix?.let { it.ageMs() > HINT_FRESH_MS } ?: true
        if (!stale || hintLocating != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val provider = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.hasProvider(LocationManager.FUSED_PROVIDER) ->
                LocationManager.FUSED_PROVIDER
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> LocationManager.GPS_PROVIDER
        }
        val signal = CancellationSignal().also { hintLocating = it }
        manager.getCurrentLocation(provider, signal, mainExecutor) { fix ->
            if (hintLocating === signal) hintLocating = null
            if (fix != null) {
                hintFix = fix
                showHint()
            }
        }
    }

    private fun openHint(subject: FilmHint.Subject) {
        hintSubject = subject
        val sheet = hintSheet ?: BottomSheetDialog(this).also { dialog ->
            val views = SheetFilmHintBinding.inflate(layoutInflater)
            dialog.setContentView(views.root)
            dialog.setOnDismissListener {
                hintSheet = null
                hintViews = null
            }
            hintSheet = dialog
            hintViews = views
        }
        showHint()
        sheet.show()
    }

    /** Fills the open sheet; with none open it only asks for what is missing, so the sheet opens complete. */
    private fun showHint() {
        val fix = hintFix
        if (fix != null) {
            val known = Surroundings.known(this, fix.latitude, fix.longitude)
            if (known.place == null || known.cloudCover == null) {
                Surroundings.lookUp(this, fix.latitude, fix.longitude) { if (!isFinishing && !isDestroyed) showHint() }
            }
        }
        val sheet = hintViews ?: return
        sheet.title.text = getString(hintSubject.label)
        val parts = listOf(sheet.tip, sheet.film.root, sheet.orLabel, sheet.alternative.root, sheet.placeButton)
        if (fix == null) {
            sheet.conditions.text = getString(R.string.film_hint_no_location)
            parts.forEach { it.visibility = View.GONE }
            return
        }
        parts.forEach { it.visibility = View.VISIBLE }
        val light = FilmHint.light(Sun.elevation(System.currentTimeMillis(), fix.latitude, fix.longitude))
        val known = Surroundings.known(this, fix.latitude, fix.longitude)
        val cell = Surroundings.cell(fix.latitude, fix.longitude)
        val place = placeOverride?.takeIf { it.first == cell }?.second ?: known.place
        val sky = FilmHint.sky(known.cloudCover)
        val choice = FilmHint.suggest(hintSubject, place, light, sky)
        val indoor = hintSubject == FilmHint.Subject.INDOOR
        val shown = if (indoor) listOf(light.label) else listOfNotNull(place?.label ?: R.string.place_unknown, light.label, sky?.label)
        sheet.conditions.text = shown
            .joinToString(" · ") { getString(it) }
            .replaceFirstChar { it.uppercase() }
        sheet.tip.text = getString(FilmHint.tip(hintSubject, light, sky))
        showFilm(sheet.film, choice.film)
        showFilm(sheet.alternative, choice.alternative)
        sheet.placeButton.text = place?.let { getString(R.string.film_hint_place, getString(it.label)) }
            ?: getString(R.string.film_hint_place_unknown)
        sheet.placeButton.setOnClickListener { choosePlace(it) }
        if (indoor) sheet.placeButton.visibility = View.GONE
    }

    private fun showFilm(row: ItemFilmBinding, film: FilmHint.Film) {
        row.badge.setImageDrawable(FilmBoxDrawable(film))
        row.name.text = film.title
        row.look.text = getString(film.look)
    }

    /** The surroundings recognised wrongly are put right for this spot. */
    private fun choosePlace(anchor: View) {
        val fix = hintFix ?: return
        val cell = Surroundings.cell(fix.latitude, fix.longitude)
        val recognised = Surroundings.known(this, fix.latitude, fix.longitude).place
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 0, 0, getString(R.string.place_auto, getString(recognised?.label ?: R.string.place_unknown)))
        FilmHint.Place.entries.forEach { place ->
            menu.menu.add(0, place.ordinal + 1, 0, getString(place.label).replaceFirstChar { it.uppercase() })
        }
        menu.setOnMenuItemClickListener { item ->
            placeOverride = FilmHint.Place.entries.getOrNull(item.itemId - 1)?.let { cell to it }
            showHint()
            true
        }
        menu.show()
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
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
            update()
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
        if (down && CameraPhotos.active) return
        val link = CameraLinkService.instance?.takeIf { it.ready } ?: return
        if (down == pressed) return
        pressed = down
        view.performHapticFeedback(if (down) HapticFeedbackConstants.VIRTUAL_KEY else HapticFeedbackConstants.VIRTUAL_KEY_RELEASE)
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
        shutter.isEnabled = ready && !joined
        // A tint of its own hides the disabled look, so it is faded here.
        shutter.alpha = if (shutter.isEnabled) 1f else DISABLED_ALPHA
        binding.deck.shutterAvailability.setText(
            when {
                joined -> R.string.shutter_avail_wifi
                ready -> R.string.shutter_ready
                else -> R.string.shutter_avail_bluetooth
            }
        )
        val photos = CameraPhotos.state
        val busy = transferBusy()
        val downloading = CameraPhotos.downloading
        val download = binding.actions
        download.downloadCard.isEnabled = ready || joined
        download.downloadCard.alpha = if (download.downloadCard.isEnabled) 1f else DISABLED_ALPHA
        // From the tap on, the green card is a red one that leaves the camera's Wi-Fi, its icon inside a ring of progress.
        val (accent, container) = when {
            joined || downloading -> R.color.camera_stop to R.color.camera_stop_container
            !download.downloadCard.isEnabled -> R.color.camera_off to R.color.camera_off_container
            else -> R.color.camera_download to R.color.camera_download_container
        }
        download.downloadCard.setCardBackgroundColor(ContextCompat.getColor(this, container))
        download.downloadIcon.backgroundTintList = ContextCompat.getColorStateList(this, accent)
        download.downloadIcon.setImageResource(
            when {
                downloading -> R.drawable.ic_stop
                joined -> R.drawable.ic_wifi_off
                else -> R.drawable.ic_download
            }
        )
        download.downloadCard.contentDescription = getString(
            when {
                downloading -> R.string.photos_download_stop
                joined -> R.string.photos_camera_disconnect
                else -> R.string.photos_download_new
            }
        )
        showTransfer()

        val status = binding.status
        // Offered while the camera's Wi-Fi is in range and Bluetooth does not reach it.
        val offerWifi = !ready && photos !is CameraPhotos.State.Ready && !busy &&
            FujifilmCamera.mayBeOnWifi(this) && FujifilmCamera.wifiVisible(this)
        status.cameraWifiButton.visibility = if (offerWifi) View.VISIBLE else View.GONE
        status.statusDot.backgroundTintList = ContextCompat.getColorStateList(this, CameraStatus.current(this, prefs).color)
        // The last failure stays readable until the next try.
        status.stateText.text = when {
            prefs.cameraAddress.isEmpty() -> getString(R.string.camera_state_unchosen)
            !prefs.cameraEnabled -> getString(R.string.shutter_link_off)
            photos is CameraPhotos.State.Failed -> photos.reason
            ready -> getString(R.string.shutter_ready)
            FujifilmCamera.isOn(this) -> getString(R.string.camera_sync_connecting)
            else -> getString(R.string.camera_state_disconnected)
        }
        status.cameraStatusSub.text = listOf(
            when {
                ready -> R.string.shutter_bt_ready
                CameraLinkService.running -> R.string.shutter_bt_connecting
                else -> R.string.shutter_bt_off
            },
            if (joined) R.string.shutter_wifi_joined else R.string.shutter_wifi_idle,
        ).joinToString(" · ") { getString(it) }
        status.chipGeo.setText(if (prefs.cameraGeoEnabled) R.string.chip_geo_on else R.string.chip_geo_off)
        status.chipRaw.setText(if (prefs.cameraRaw) R.string.chip_raw_jpg else R.string.chip_jpg_only)
        status.chipProtect.setText(if (prefs.cameraDeleteAllowed) R.string.chip_card_delete else R.string.chip_card_protected)
    }

    /** Getting connected, or connected again after a drop in the middle of an import. */
    private fun transferBusy(): Boolean =
        CameraPhotos.state is CameraPhotos.State.Busy && (CameraPhotos.importing == null || CameraPhotos.reconnecting)

    /** The ring around the download icon and the lines under it: how far the import is, and at what speed. */
    private fun showTransfer() {
        val download = binding.actions
        val importing = CameraPhotos.importing?.takeUnless { CameraPhotos.reconnecting }
        val busy = transferBusy()
        val progress = CameraPhotos.progress
        val ring = download.downloadProgress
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
        download.downloadText.text = when {
            importing != null -> getString(R.string.photos_progress, importing.first + 1, importing.second)
            busy -> (CameraPhotos.state as CameraPhotos.State.Busy).let { it.detail ?: getString(it.step) }
            CameraPhotos.active -> getString(R.string.photos_disconnect_short)
            else -> getString(R.string.shutter_download_title)
        }
        download.downloadSubtext.text = when {
            importing != null -> progress?.let(CameraTransfer::describe).orEmpty()
            busy -> ""
            CameraPhotos.active -> getString(R.string.shutter_download_sub_joined)
            CameraLinkService.instance?.ready == true -> getString(R.string.shutter_download_sub_ready)
            else -> getString(R.string.shutter_download_sub_offline)
        }
    }

    companion object {
        /** Opened to join the camera's Wi-Fi straight away. */
        const val EXTRA_CONNECT = "connect"
        /** Opened for the shutter itself, from the gallery: never sent on to the gallery. */
        const val EXTRA_SHUTTER = "shutter"
        private const val HINT_TICK_MS = 60_000L
        private const val DISABLED_ALPHA = 0.38f
        private const val HINT_FRESH_MS = 5 * 60_000L
        /** The surroundings set by hand, for the spot they were set at. */
        private var placeOverride: Pair<String, FilmHint.Place>? = null
    }
}
