package pl.mwgo.ffsync

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetDialog
import pl.mwgo.ffsync.databinding.ActivityShutterBinding
import pl.mwgo.ffsync.databinding.ItemFilmBinding
import pl.mwgo.ffsync.databinding.SheetFilmHintBinding
import java.util.concurrent.Executors

/**
 * The flagship home, and the screen the notification opens: the camera's
 * status, the way into the gallery with its newest photos, and a remote
 * shutter dial that, held down, holds the camera's shutter button down too.
 * The film suggestions, the Wi-Fi import and the settings are in the dock,
 * each the only way to its place on this screen.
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
        val prefs = Prefs(this)
        binding.header.versionChip.text = getString(R.string.studio_version, BuildConfig.VERSION_NAME.substringBefore('-'))

        showLinkSwitch(prefs.cameraEnabled)
        binding.header.trashButton.setOnClickListener { startActivity(Intent(this, TrashActivity::class.java)) }

        val dial = binding.deck.shutterButton
        dial.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> press(view, true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> press(view, false)
            }
            false
        }
        // Talkback and switch access use a click: one photo.
        dial.setOnClickListener {
            if (!pressed && it.isAccessibilityFocused) {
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
        binding.bottomDock.dockFilm.setOnClickListener { openHint() }
        // While on the camera's Wi-Fi it leaves it, stopping an import first.
        binding.bottomDock.dockSync.setOnClickListener {
            when {
                CameraPhotos.active -> disconnect()
                CameraLinkService.instance?.ready == true -> withMediaRead { importNew() }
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
        CameraPhotos.onChange = { update() }
        CameraPhotos.onProgress = { showTransfer() }
        val prefs = Prefs(this)
        val name = prefs.cameraName.ifEmpty { getString(R.string.camera_default_name) }
        binding.header.cameraTitle.text = name
        binding.hero.heroSpecLabel.setText(if (name.contains("GFX", ignoreCase = true)) R.string.hero_spec_gfx else R.string.hero_spec_generic)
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
        loadRecent()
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

    override fun onDestroy() {
        super.onDestroy()
        recentLoader.shutdownNow()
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

    /** The film sheet, on the subject chosen last; the subject is switched inside it. */
    private fun openHint() {
        val sheet = hintSheet ?: BottomSheetDialog(this).also { dialog ->
            val views = SheetFilmHintBinding.inflate(layoutInflater)
            dialog.setContentView(views.root)
            dialog.setOnDismissListener {
                hintSheet = null
                hintViews = null
            }
            val subjects = mapOf(
                views.subjectLandscape.id to FilmHint.Subject.LANDSCAPE,
                views.subjectPortrait.id to FilmHint.Subject.PORTRAIT,
                views.subjectStreet.id to FilmHint.Subject.STREET,
                views.subjectDetail.id to FilmHint.Subject.DETAIL,
                views.subjectIndoor.id to FilmHint.Subject.INDOOR,
            )
            subjects.entries.firstOrNull { it.value == hintSubject }?.let { views.subjects.check(it.key) }
            views.subjects.setOnCheckedStateChangeListener { _, checked ->
                subjects[checked.firstOrNull()]?.let {
                    hintSubject = it
                    showHint()
                }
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
        shutter.isEnabled = ready && !joined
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
        // Offline the dock's import only explains itself when tapped.
        binding.bottomDock.dockSync.alpha = if (ready || joined) 1f else DOCK_OFFLINE_ALPHA
        showTransfer()

        val hero = binding.hero
        // Offered while the camera's Wi-Fi is in range and Bluetooth does not reach it.
        val offerWifi = !ready && photos !is CameraPhotos.State.Ready && !busy &&
            FujifilmCamera.mayBeOnWifi(this) && FujifilmCamera.wifiVisible(this)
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
            else -> getString(R.string.camera_state_disconnected)
        }
        showPill(hero.chipGeo, R.string.chip_studio_geo, prefs.cameraGeoEnabled)
        showPill(hero.chipRaw, if (prefs.cameraRaw) R.string.chip_studio_raw else R.string.chip_studio_jpg, prefs.cameraRaw)
        showPill(
            hero.chipProtect,
            if (prefs.cameraDeleteAllowed) R.string.chip_studio_delete else R.string.chip_studio_protect,
            !prefs.cameraDeleteAllowed,
        )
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
            else -> getString(R.string.studio_detail_listening)
        }
    }

    companion object {
        /** Opened to join the camera's Wi-Fi straight away. */
        const val EXTRA_CONNECT = "connect"
        /** Opened for the shutter itself, from the gallery: never sent on to the gallery. */
        const val EXTRA_SHUTTER = "shutter"
        private const val HINT_TICK_MS = 60_000L
        private const val DIAL_DISABLED_ALPHA = 0.45f
        private const val DOCK_OFFLINE_ALPHA = 0.48f
        private const val PRESSED_SCALE = 0.92f
        private const val PRESS_MS = 55L
        private const val RELEASE_MS = 110L
        /** The filmstrip's frames, and how many of the newest photos are tried for them. */
        private const val RECENT_COUNT = 4
        private const val RECENT_TRIES = 12
        private const val RECENT_THUMB_PX = 220
        private const val RECENT_GAP_DP = 4
        private const val HINT_FRESH_MS = 5 * 60_000L
        /** The surroundings set by hand, for the spot they were set at. */
        private var placeOverride: Pair<String, FilmHint.Place>? = null
    }
}
