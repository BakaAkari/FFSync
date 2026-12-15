package pl.mwgo.ffsync

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.children
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.ChangeBounds
import androidx.transition.TransitionManager
import com.google.android.material.snackbar.Snackbar
import pl.mwgo.ffsync.databinding.ActivityPhotoViewerBinding
import pl.mwgo.ffsync.databinding.IncludeLinkPillBinding
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * The camera's pictures, newest first, one per screen: swipe for older ones,
 * pinch or double tap to zoom, drag down to throw one away, drag up for its
 * details. Pinched in past its
 * whole size, a picture gives way to tiles under their dates, two, four or six
 * to a row.
 * A picture not imported yet shows the camera's preview, a raw the JPEG inside
 * it; the original, tens of megabytes for a JPEG and a hundred or two for a
 * raw, comes down only when asked to, by its button or the action bar.
 * A tap shows or hides the bars above and below the picture.
 */
class PhotoViewerActivity : ScreenActivity() {

    private lateinit var binding: ActivityPhotoViewerBinding
    private val pages = Pages()
    private val tiles = Tiles()
    private val decoder = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors().coerceIn(3, 6))
    /** Bumped on each new viewport/scroll so visible tiles load top-to-bottom ahead of older off-screen batches. */
    private var previewBatch = CameraPhotos.nextPreviewBatch()
    /** Lighter copies made to share, one after the other, out of the decoder's way. */
    private val exporter = Executors.newSingleThreadExecutor()
    private val lister = Executors.newSingleThreadExecutor()
    private var listing = false
    private var listAgain = false
    /** Tiles' pictures by key, counted in kilobytes: the camera's previews are larger than the gallery's. */
    private val thumbs = object : LruCache<String, Bitmap>(THUMB_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }
    private var observedCacheGeneration = PhotoCacheManager.clearGeneration.get()
    private val pageLayout by lazy { LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false) }
    private val gridLayout by lazy { GridLayoutManager(this, if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) LANDSCAPE_TILES else TILES) }
    /** The pictures shown, pages and tiles alike: [listed] through the [filter]. */
    private var photos: List<CameraPhotos.Photo> = emptyList()
    /** Every picture as last listed, before the filter. */
    private var listed: List<CameraPhotos.Photo> = emptyList()
    private var galleryFilter = GalleryFilter.State()
    private var filmByKey: Map<String, String> = emptyMap()
    private var offeredFilters: List<PhotoFilter> = emptyList()
    private var offeredSlots: List<Int> = emptyList()
    private var offeredFilms: List<GalleryFilter.FilmOption> = emptyList()
    private var renderedFilterSignature: Triple<List<PhotoFilter>, List<Int>, Boolean>? = null
    /** Each raw's JPEG of the same shot, by the raw's key: its tile shows that one's small preview. */
    private var siblings: Map<String, CameraPhotos.Photo> = emptyMap()
    private var syncs: List<CameraPhotos.Sync> = emptyList()
    /** Keys already deleted on this phone, excluded from the "Import N" badge just like [CameraPhotos.importNew]. */
    private var skippedKeys: Set<String> = emptySet()
    private var syncOnOpen = false
    /** Auto-connect in fast browse mode once per gallery visit; never loops after a cancel or failure. */
    private var autoConnectTried = false
    /** Set when the user explicitly disconnects or cancels; keeps auto-connect quiet until they ask again. */
    private var userDisconnected = false
    /** Thrown away but still undoable; out of every list meanwhile. */
    private var pendingTrash: CameraPhotos.Photo? = null
    private var undo: Snackbar? = null
    /** Whether the bars over a single picture are shown; a tap toggles them. */
    private var chromeShown = true
    /** Whether the camera is on, so its status is shown. */
    private var linkOn = false
    /** The app's first screen, with nothing under it: the shutter is opened, not gone back to. */
    private var home = false
    /** Window insets: status bar or cutout above, navigation bar below and at the sides. */
    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0
    /** A picture the editor wrote over: shown again from its file, not from memory. */
    private var stale: String? = null

    /** The film being brought down from the camera to be played, so a redraw does not offer to play it again. */
    private var fetchingVideo: String? = null
    /** Pictures being brought down on their own, asked for with their button or the action bar. */
    private val fetchingKeys = mutableSetOf<String>()
    private val editor = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        val written = result.data?.data ?: return@registerForActivityResult
        photos.firstOrNull { it.uri == written }?.let { overwritten ->
            stale = overwritten.key
            FilmSimulationIndex.invalidate(overwritten.key)
            thumbs.remove(overwritten.key)
            thumbs.remove(overwritten.key + LARGE_SUFFIX)
            overwritten.uri?.let { tileFile(it).delete() }
            pages.notifyDataSetChanged()
            tiles.notifyDataSetChanged()
        }
    }
    /** Keys of the tiles picked by a long press and taps after it; empty when not selecting. */
    private val selected = linkedSetOf<String>()
    private var selecting = false
    /** The selected pictures are coming down, as an import of their own, see [downloadSelection]. */
    private var downloadingSelection = false
    private var selectionTotal = 0
    /** A long press that keeps moving selects every tile it passes, from where it began. */
    private var dragAnchor = RecyclerView.NO_POSITION
    private var dragLast = RecyclerView.NO_POSITION
    private var dragSelects = true
    private var dragBase: Set<String> = emptySet()
    private val leaveSelection = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = endSelection()
    }
    /** Which way the picture under the finger is being dragged: up for details, down to the trash, 0 not at all. */
    private var dragWay = 0
    /** How far the details are pulled up, 0 to 1, and the picture they are of. */
    private var infoProgress = 0f
    private var infoImage: ZoomImageView? = null
    private var infoAnimator: android.animation.ValueAnimator? = null
    /** On its way into the trash: a redraw meanwhile must not stop it there. */
    private var droppingImage: View? = null
    private var trashArmed: CameraPhotos.Photo? = null
    private var trashTint: android.content.res.ColorStateList? = null
    /** A refresh put off while a picture was being dragged, done once it is let go. */
    private var refreshWaiting = false
    private val leaveInfo = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeInfo()
    }
    /** Opened on the tiles: they go back to where they were left, once the pictures are in. */
    private var restoreTiles = false

    /** Back from one picture goes to the tiles; only from those does it leave. */
    private val leavePicture = object : androidx.activity.OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = showGrid()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPhotoViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideStatusBar()
        // Room for the photos to be lit past plain white, as the phone's gallery does.
        if (Build.VERSION.SDK_INT >= 34) window.colorMode = ActivityInfo.COLOR_MODE_HDR
        if (Build.VERSION.SDK_INT >= 35) window.desiredHdrHeadroom = LIFT

        binding.pager.layoutManager = pageLayout
        binding.pager.adapter = pages
        PagerSnapHelper().attachToRecyclerView(binding.pager)
        binding.pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(view: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_IDLE) updateCaption()
            }
        })

        gridLayout.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (tiles.isFullWidth(position)) gridLayout.spanCount else 1
        }
        binding.grid.layoutManager = gridLayout
        binding.grid.adapter = tiles
        binding.grid.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(view: RecyclerView, event: MotionEvent): Boolean {
                if (dragAnchor == RecyclerView.NO_POSITION) return false
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    dragAnchor = RecyclerView.NO_POSITION
                    return false
                }
                return event.actionMasked == MotionEvent.ACTION_MOVE
            }

            override fun onTouchEvent(view: RecyclerView, event: MotionEvent) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> dragTo(event.x, event.y)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragAnchor = RecyclerView.NO_POSITION
                }
            }
        })
        onBackPressedDispatcher.addCallback(this, leavePicture)
        onBackPressedDispatcher.addCallback(this, leaveSelection)
        onBackPressedDispatcher.addCallback(this, leaveInfo)
        binding.infoScrim.setOnClickListener { closeInfo() }
        home = intent.getBooleanExtra(EXTRA_HOME, false)
        applyInsets()
        wireChrome()
        // While the selection comes down, the cross stops that at the end of the chunk being read.
        binding.selectionClose.setOnClickListener { if (downloadingSelection) CameraPhotos.stopImport() else endSelection() }
        binding.selectionDownload.setOnClickListener { confirmTransfer(share = false) { jpegOnly -> downloadSelection(skipRaw = jpegOnly) } }
        binding.selectionShare.setOnClickListener { confirmTransfer(share = true) { jpegOnly -> shareSelection(jpegOnly) } }
        binding.selectionAll.setOnClickListener { toggleAll() }
        binding.selectionDelete.setOnClickListener { confirmDeleteSelection() }
        syncOnOpen = savedInstanceState == null && intent.getBooleanExtra(EXTRA_SYNC, false)
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_GRID, false)) {
            binding.grid.visibility = View.VISIBLE
            binding.pager.visibility = View.INVISIBLE
            binding.pager.alpha = 0f
            leavePicture.isEnabled = false
            restoreTiles = true
        }
        binding.grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) = updateToNewest()
            override fun onScrollStateChanged(view: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING || newState == RecyclerView.SCROLL_STATE_IDLE) {
                    previewBatch = CameraPhotos.nextPreviewBatch()
                }
            }
        })
        binding.toNewest.setOnClickListener { scrollToNewest() }
        // The tiles start below the header, whatever its height with or without the filters.
        binding.gridTopBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) layoutGridRoom()
        }
        binding.viewerBottomBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) layoutBottomRoom()
        }
        binding.selectionBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) layoutBottomRoom()
        }
        updateChrome(animate = false)
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var total = 1f
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                total = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                total *= detector.scaleFactor
                // Pinching in makes the tiles smaller, one step at a time; spreading, larger.
                val step = TILE_SIZES.indexOf(gridLayout.spanCount)
                when {
                    total < PINCH_SMALLER && step < TILE_SIZES.lastIndex -> setSpan(TILE_SIZES[step + 1])
                    total > PINCH_LARGER && step > 0 -> setSpan(TILE_SIZES[step - 1])
                    else -> return true
                }
                total = 1f
                return true
            }
        })
        binding.grid.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(view: RecyclerView, event: MotionEvent): Boolean {
                pinch.onTouchEvent(event)
                return event.pointerCount > 1
            }

            override fun onTouchEvent(view: RecyclerView, event: MotionEvent) {
                pinch.onTouchEvent(event)
            }
        })

    }

    override fun onResume() {
        super.onResume()
        val cacheGen = PhotoCacheManager.clearGeneration.get()
        if (cacheGen != observedCacheGeneration) {
            observedCacheGeneration = cacheGen
            thumbs.evictAll()
            if (photos.isNotEmpty()) {
                tiles.notifyDataSetChanged()
                pages.notifyDataSetChanged()
            }
        }
        CameraPhotos.onChange = { refresh() }
        CameraPhotos.onProgress = { showTransfer() }
        CameraLinkService.onChange = { updateCameraLink() }
        CameraAutoConnect.onStateChange = { updateCameraLink() }
        CameraAutoConnect.startIfNeeded(this)
        main.post(linkCheck)
        CameraPhotos.held = true
        refresh()
        // Held open from the shutter window: what is still only on the camera comes down at once.
        if (syncOnOpen) {
            syncOnOpen = false
            autoConnectTried = true
            userDisconnected = false
            importRemaining()
        } else {
            tryAutoConnect()
        }
    }

    override fun onPause() {
        super.onPause()
        CameraPhotos.onChange = null
        CameraPhotos.onProgress = null
        CameraLinkService.onChange = null
        CameraAutoConnect.onStateChange = null
        CameraAutoConnect.stop()
        main.removeCallbacks(linkCheck)
        CameraPhotos.held = false
        // Leaving is not undoing.
        undo?.dismiss()
        commitTrash()
        rememberTiles()
    }

    /** Where the tiles are, for the next time the gallery opens on them. */
    private fun rememberTiles() {
        val first = gridLayout.findFirstVisibleItemPosition().takeIf { it != RecyclerView.NO_POSITION } ?: return
        val day = tiles.isDay(first)
        val anchor = if (day) first + 1 else first
        val photo = tiles.photoAt(anchor) ?: return
        val top = gridLayout.findViewByPosition(first)?.top ?: 0
        Prefs(this).galleryTop = Triple(photo.key, top - binding.grid.paddingTop, day)
    }

    private fun restoreTilesPlace() {
        val (key, offset, day) = Prefs(this).galleryTop ?: return
        val position = tiles.positionOf(key) ?: return
        gridLayout.scrollToPositionWithOffset(if (day && tiles.isDay(position - 1)) position - 1 else position, offset)
        binding.grid.post { updateToNewest() }
    }

    /** Shown once the tiles are a screen or more away from the newest. */
    private fun updateToNewest() {
        val away = binding.grid.visibility == View.VISIBLE && binding.grid.computeVerticalScrollOffset() > binding.grid.height
        fade(binding.toNewest, away)
    }

    private fun scrollToNewest() {
        // From far down a jump first, so the glide up takes no longer than from a few screens.
        val near = gridLayout.spanCount * NEWEST_GLIDE_ROWS
        if (gridLayout.findFirstVisibleItemPosition() > near) gridLayout.scrollToPosition(near)
        binding.grid.smoothScrollToPosition(0)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) CameraPhotos.closeIfIdle()
        binding.pager.children.forEach { (binding.pager.getChildViewHolder(it) as? Page)?.releaseRegion() }
        decoder.shutdownNow()
        exporter.shutdown()
        lister.shutdown()
    }

    /** The picture is the whole screen; the status bar comes back with a swipe from the top. */
    private fun hideStatusBar() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /**
     * The list is read off the main thread: on a full card it takes a good part
     * of a second, and an import asks for it after every picture. Asked again
     * while it is read, it is read once more when that is done.
     */
    private fun refresh() {
        if (listing) {
            listAgain = true
            return
        }
        listing = true
        val app = applicationContext
        lister.execute {
            val all = runCatching { CameraPhotos.photos(app) }
                .onFailure { android.util.Log.w(Prefs.TAG, "Could not list the pictures", it) }.getOrNull()
            val syncs = CameraPhotos.syncs(app)
            val skipped = runCatching { CameraPhotos.skippedKeys(app) }.getOrDefault(emptySet())
            main.post {
                listing = false
                if (isDestroyed) return@post
                all?.let { show(it, syncs, skipped) }
                if (listAgain) {
                    listAgain = false
                    refresh()
                }
            }
        }
    }

    private fun show(
        all: List<CameraPhotos.Photo>,
        syncs: List<CameraPhotos.Sync> = this.syncs,
        skipped: Set<String> = this.skippedKeys,
    ) {
        // A redraw would take the picture from under the finger, or from the corner over its details.
        if (dragWay != 0 || droppingImage != null || infoImage != null) {
            refreshWaiting = true
            return
        }
        refreshWaiting = false
        val current = currentPhoto()?.key
        listed = all
        skippedKeys = skipped
        val fresh = all.filter { it.key != pendingTrash?.key }
        filmByKey = FilmSimulationIndex.snapshot(this)
        FilmSimulationIndex.indexAsync(this, fresh) {
            if (!isDestroyed) show(listed)
        }
        val offered = PhotoFilter.offered(fresh)
        val slots = GalleryFilter.offeredSlots(fresh)
        val films = GalleryFilter.offeredFilms(fresh, filmByKey)
        val slotBadgesChanged = (slots.size >= 2) != (offeredSlots.size >= 2)
        galleryFilter = GalleryFilter.sanitize(galleryFilter, fresh, filmByKey)
        val shown = GalleryFilter.apply(galleryFilter, fresh, filmByKey)
        siblings = CameraListing.siblings(fresh)
        // Unchanged, the pages are left alone: rebinding one shows its spinner again while it decodes.
        if (shown != photos || syncs != this.syncs || slotBadgesChanged) {
            if (shown != photos) pages.notifyDataSetChanged()
            photos = shown
            this.syncs = syncs
            offeredSlots = slots
            previewBatch = CameraPhotos.nextPreviewBatch()
            if (CameraPhotos.state is CameraPhotos.State.Ready && photos.isNotEmpty()) {
                CameraPhotos.prefetch(this, photos, siblings, batch = previewBatch)
            }
            tiles.build(photos, syncs)
            if (restoreTiles && photos.isNotEmpty()) {
                restoreTiles = false
                restoreTilesPlace()
            }
        }
        current?.let { key -> photos.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.let(pageLayout::scrollToPosition) }
        showFilters(offered, slots, films)
        showNote()
        if (selecting) {
            selected.retainAll(photos.map { it.key }.toSet())
            updateSelectionBar()
        }
        updateCameraLink()
        // Which picture shows is known only once the list is laid out.
        binding.pager.post { updateCaption() }
    }

    /** Getting connected, failed, or how far the picture coming down is. */
    private fun showNote() {
        val note = when (val state = CameraPhotos.state) {
            is CameraPhotos.State.Busy -> state.detail ?: getString(state.step)
            is CameraPhotos.State.Failed -> state.reason
            else -> CameraPhotos.progress?.let { progress ->
                val described = CameraTransfer.describe(progress)
                when {
                    progress.fileCount > 1 ->
                        getString(R.string.photos_transfer_note, progress.fileIndex + 1, progress.fileCount, described)
                    else -> "${progress.filename} · $described"
                }
            }
        }
        binding.emptyScroll.visibility = if (photos.isEmpty()) View.VISIBLE else View.GONE
        val prefs = Prefs(this)
        binding.emptyText.text = note ?: getString(
            when {
                listed.isNotEmpty() && galleryFilter.isActive -> R.string.photos_filter_empty
                prefs.cameraAddress.isEmpty() -> R.string.photos_empty_hint_unchosen
                CameraPhotos.state is CameraPhotos.State.Ready -> R.string.photos_camera_empty
                nextEmptyAction(prefs) == null -> R.string.empty_hint_camera_off
                else -> R.string.photos_empty_hint
            },
        )
        binding.stateText.visibility = if (note != null && photos.isNotEmpty()) View.VISIBLE else View.GONE
        binding.stateText.text = note
    }

    /** A few times a second while a picture comes down: only the note and the ring, not the whole list. */
    private fun showTransfer() {
        showNote()
        updateCameraLink()
        if (downloadingSelection) updateSelectionBar()
        showDownloads()
    }

    /**
     * The camera's Wi-Fi joined or left by hand, since while joined the phone
     * is off its own Wi-Fi. Shown only with the camera on.
     */
    private fun importRemaining() {
        if (CameraPhotos.downloading) return
        CameraPhotos.importNew(this, previewsFirst = true) { _, stopped ->
            if (stopped) CameraPhotos.close()
            refresh()
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** The camera notification comes and goes with no word to this screen; looked at now and then. */
    private val linkCheck: Runnable = object : Runnable {
        override fun run() {
            updateCameraLink()
            main.postDelayed(this, LINK_CHECK_MS)
        }
    }

    /**
     * Automatically joins the camera's Wi-Fi in fast browse/thumbnail mode when opening the gallery
     * (or as soon as Bluetooth comes ready), without bulk-downloading full originals.
     */
    private fun tryAutoConnect() {
        val prefs = Prefs(this)
        val bleReady = CameraLinkService.instance?.ready == true
        val savedWifiVisible = !bleReady && FujifilmCamera.mayBeOnWifi(this) && FujifilmCamera.wifiVisible(this)
        val sequenceRunning = CameraLinkService.currentSequenceState() is ShutterSequence.State.Running
        if (!GalleryAutoConnect.shouldConnect(
                autoConnectEnabled = prefs.galleryAutoConnect,
                cameraEnabled = prefs.cameraEnabled,
                cameraConfigured = prefs.cameraAddress.isNotEmpty(),
                bleReady = bleReady,
                savedWifiVisible = savedWifiVisible,
                wifiAlreadyActive = CameraPhotos.active,
                alreadyTriedThisVisit = autoConnectTried,
                userDisconnected = userDisconnected,
                sequenceRunning = sequenceRunning,
                syncOnOpen = syncOnOpen,
            )
        ) return
        autoConnectTried = true
        CameraPhotos.connect(this) { refresh() }
    }

    private fun updateCameraLink() {
        tryAutoConnect()
        val state = CameraPhotos.state
        // On as the camera notification says, though Bluetooth may lag after a session on Wi-Fi.
        linkOn = CameraLinkService.instance?.ready == true || CameraPhotos.active ||
            (FujifilmCamera.isWatched(this) && FujifilmCamera.isOn(this)) ||
            (FujifilmCamera.mayBeOnWifi(this) && FujifilmCamera.wifiVisible(this))

        val transfer = CameraPhotos.importing?.takeIf { !CameraPhotos.reconnecting }
        val moving = CameraPhotos.progress?.takeIf { !CameraPhotos.reconnecting }
        val unimported = listed.count { it.handle != null && it.uri == null && it.key !in skippedKeys }
        val label = when {
            CameraPhotos.reconnecting -> getString(R.string.photos_link_reconnecting)
            transfer != null && transfer.second > 1 -> {
                val rate = moving?.takeIf { it.bytesPerSecond > 0 }?.let { "${CameraTransfer.megabytes(it.bytesPerSecond)}/s" }
                listOfNotNull("${transfer.first + 1}/${transfer.second}", rate).joinToString(" · ")
            }
            moving != null -> CameraTransfer.describeWithEta(moving)
            state is CameraPhotos.State.Busy -> getString(R.string.photos_link_connecting)
            state is CameraPhotos.State.Ready && unimported > 0 -> getString(R.string.photos_link_import_count, unimported)
            state is CameraPhotos.State.Ready -> getString(R.string.photos_link_connected)
            else -> getString(R.string.photos_link_connect)
        }
        // The whole import, the picture under way counted by its part, so a long one does not leave the ring standing.
        val overall = transfer?.let { (index, count) ->
            val part = moving?.let(CameraTransfer::percent) ?: 0
            ((index + part / 100.0) * 100 / count).toInt().coerceIn(0, 100)
        }
        val ring = when {
            overall != null -> LinkRing.Filling(overall)
            state is CameraPhotos.State.Busy || moving != null ->
                LinkRing.Filling(moving?.takeIf { it.totalBytes > 0 }?.let(CameraTransfer::percent))
            else -> LinkRing.Off
        }
        bindLinkPill(binding.gridLink, state, label, ring)
        bindLinkPill(binding.cameraLinkBox, state, label, ring)

        val line = binding.transferProgressBar
        when {
            moving == null -> line.visibility = View.INVISIBLE
            transfer != null && transfer.second > 1 && overall != null -> indicate(line, overall)
            else -> indicate(line, moving.takeIf { it.totalBytes > 0 }?.let(CameraTransfer::percent))
        }
        updateDashboard()
        updateChrome()
    }

    /** The ring around the Wi-Fi icon: out of sight, or filling to a percent, or turning without one. */
    private sealed interface LinkRing {
        data object Off : LinkRing
        data class Filling(val percent: Int?) : LinkRing
    }

    /** The same status in the header over the tiles and over one picture. */
    private fun bindLinkPill(pill: IncludeLinkPillBinding, state: CameraPhotos.State, label: String, ring: LinkRing) {
        val joined = state is CameraPhotos.State.Ready || state is CameraPhotos.State.Busy
        pill.cameraLink.setImageResource(if (joined) R.drawable.ic_wifi else R.drawable.ic_wifi_off)
        pill.cameraLink.imageTintList = android.content.res.ColorStateList.valueOf(
            if (state is CameraPhotos.State.Ready) LINK_ACCENT else android.graphics.Color.WHITE,
        )
        pill.root.contentDescription = getString(if (joined) R.string.photos_camera_disconnect else R.string.photos_camera_connect)
        pill.cameraLinkLabel.text = label
        when (ring) {
            is LinkRing.Filling -> indicate(pill.cameraLinkProgress, ring.percent)
            LinkRing.Off -> pill.cameraLinkProgress.visibility = View.INVISIBLE
        }
        pill.cameraLink.visibility = if (pill.cameraLinkProgress.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
    }

    private fun disconnectWifi(showToast: Boolean = false) {
        userDisconnected = true
        if (CameraPhotos.downloading) {
            CameraPhotos.stopImport()
        } else {
            CameraPhotos.close()
        }
        if (showToast) {
            android.widget.Toast.makeText(this, R.string.photos_link_disconnected_toast, android.widget.Toast.LENGTH_SHORT).show()
        }
        refresh()
    }

    /**
     * Idle/Failed: joins in fast browse mode without forcing a bulk import.
     * Busy: cancels the connection cleanly.
     * Ready: imports remaining unimported camera shots (or disconnects when everything is imported;
     * long-press always disconnects immediately).
     */
    private fun onLinkPill() {
        val state = CameraPhotos.state
        val unimported = listed.count { it.handle != null && it.uri == null && it.key !in skippedKeys }
        when {
            // Stopped at the end of the chunk being read, then left; a cut mid-transfer upsets the camera.
            CameraPhotos.downloading -> {
                userDisconnected = true
                CameraPhotos.stopImport()
            }
            state is CameraPhotos.State.Busy -> {
                disconnectWifi()
                return
            }
            state is CameraPhotos.State.Ready && unimported > 0 -> {
                userDisconnected = false
                importRemaining()
            }
            state is CameraPhotos.State.Ready -> {
                disconnectWifi()
                return
            }
            else -> {
                userDisconnected = false
                autoConnectTried = true
                CameraPhotos.connect(this) { refresh() }
            }
        }
        refresh()
    }

    /**
     * The empty card's one button, from pairing to stopping a transfer; none
     * while the camera is merely switched off, as nothing here can help that.
     */
    private enum class EmptyAction(@param:androidx.annotation.StringRes val label: Int, @param:androidx.annotation.DrawableRes val icon: Int) {
        RESET_FILTERS(R.string.photos_filter_reset, R.drawable.ic_close),
        PAIR(R.string.empty_action_pair, R.drawable.ic_settings),
        ENABLE(R.string.empty_action_enable, R.drawable.ic_stat_camera),
        STOP(R.string.empty_action_stop, R.drawable.ic_stop),
        CANCEL(R.string.photos_cancel_connect, R.drawable.ic_stop),
        BROWSE(R.string.empty_action_browse, R.drawable.ic_wifi),
        WIFI(R.string.empty_action_wifi, R.drawable.ic_wifi),
    }

    private var emptyAction: EmptyAction? = null

    /** The header's title and count, and the dashboard shown while there is nothing to show. */
    private fun updateDashboard() {
        val prefs = Prefs(this)
        val name = prefs.cameraName.ifEmpty { getString(R.string.app_name) }
        val status = CameraStatus.current(this, prefs)
        binding.gridTitle.setText(R.string.shutter_browse_title)
        binding.gridSubtitle.text = when {
            photos.isNotEmpty() -> "$name · ${resources.getQuantityString(R.plurals.photos_count, photos.size, photos.size)}"
            else -> "$name · ${getString(status.label)}"
        }
        if (photos.isNotEmpty()) return

        val color = androidx.core.content.ContextCompat.getColorStateList(this, status.color)
        binding.emptyStatusDot.backgroundTintList = color
        binding.emptyCameraName.text = if (prefs.cameraAddress.isEmpty()) {
            getString(R.string.empty_title)
        } else {
            getString(R.string.empty_title_camera, name)
        }
        binding.emptyStatusBadge.text = getString(status.label)
        binding.emptyStatusBadge.setTextColor(color)
        binding.emptyChipRaw.setText(if (prefs.cameraRaw) R.string.chip_studio_raw else R.string.chip_studio_jpg)
        binding.emptyChipProtect.setText(if (prefs.cameraDeleteAllowed) R.string.chip_card_delete else R.string.chip_card_protected)
        binding.emptyChipFast.visibility = if (prefs.cameraFastList) View.VISIBLE else View.GONE

        val action = nextEmptyAction(prefs)
        emptyAction = action
        binding.emptyPrimaryAction.visibility = if (action == null) View.GONE else View.VISIBLE
        if (action != null) {
            binding.emptyPrimaryAction.setText(action.label)
            binding.emptyPrimaryAction.setIconResource(action.icon)
        }
    }

    private fun nextEmptyAction(prefs: Prefs): EmptyAction? = when {
        listed.isNotEmpty() && galleryFilter.isActive -> EmptyAction.RESET_FILTERS
        prefs.cameraAddress.isEmpty() -> EmptyAction.PAIR
        !prefs.cameraEnabled -> EmptyAction.ENABLE
        CameraPhotos.downloading -> EmptyAction.STOP
        CameraPhotos.state is CameraPhotos.State.Busy -> EmptyAction.CANCEL
        CameraPhotos.state is CameraPhotos.State.Ready -> null
        CameraPhotos.reachable || CameraLinkService.instance?.ready == true -> EmptyAction.BROWSE
        prefs.cameraWifi.isNotEmpty() -> EmptyAction.WIFI
        else -> null
    }

    private fun runEmptyAction() {
        when (emptyAction) {
            EmptyAction.RESET_FILTERS -> {
                galleryFilter = GalleryFilter.State()
                show(listed)
                return
            }
            EmptyAction.PAIR -> openSettings()
            EmptyAction.ENABLE -> {
                Prefs(this).cameraEnabled = true
                FujifilmCamera.watch(this)
                userDisconnected = false
                updateCameraLink()
            }
            EmptyAction.STOP -> {
                userDisconnected = true
                CameraPhotos.stopImport()
            }
            EmptyAction.CANCEL -> {
                disconnectWifi()
                return
            }
            EmptyAction.BROWSE, EmptyAction.WIFI -> {
                userDisconnected = false
                autoConnectTried = true
                CameraPhotos.connect(this) { refresh() }
            }
            null -> return
        }
        refresh()
    }

    /** Shown filling to [percent], or turning without one; the mode is changed only while out of sight, as the indicator demands. */
    private fun indicate(indicator: com.google.android.material.progressindicator.BaseProgressIndicator<*>, percent: Int?) {
        val indeterminate = percent == null
        if (indicator.isIndeterminate != indeterminate) {
            indicator.visibility = View.INVISIBLE
            indicator.isIndeterminate = indeterminate
        }
        indicator.visibility = View.VISIBLE
        if (percent != null) indicator.setProgressCompat(percent, true)
    }

    private fun currentPhoto(): CameraPhotos.Photo? {
        val position = pageLayout.findFirstCompletelyVisibleItemPosition().takeIf { it >= 0 }
            ?: pageLayout.findFirstVisibleItemPosition()
        return photos.getOrNull(position)
    }

    private fun updateCaption() {
        val photo = currentPhoto()
        val date = photo?.takeIf { it.taken > 0 }?.let {
            DateUtils.formatDateTime(this, it.taken, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
        }
        binding.caption.text = listOfNotNull(photo?.filename?.substringBeforeLast('.'), date).joinToString(" · ")
        updateViewerBar()
        updateChrome()
    }

    /** A tap on the picture: the bars above and below it, and the camera's status, fade in or out together. */
    fun toggleViewerChrome() {
        chromeShown = !chromeShown
        updateChrome()
    }

    // region Bars and insets

    private val single: Boolean get() = binding.grid.visibility != View.VISIBLE

    /** Clear of the status bar, the punch hole and the navigation bar, whichever way the phone is held. */
    private fun applyInsets() {
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            insetTop = bars.top
            insetBottom = bars.bottom
            insetLeft = bars.left
            insetRight = bars.right
            binding.viewerTopBar.updatePadding(left = bars.left + dp(4), top = bars.top, right = bars.right + dp(4))
            binding.gridTopBar.updatePadding(left = bars.left, top = bars.top, right = bars.right)
            binding.viewerBottomBar.updatePadding(left = bars.left + dp(4), right = bars.right + dp(4), bottom = bars.bottom + dp(4))
            binding.selectionBar.updatePadding(left = bars.left + dp(8), right = bars.right + dp(8), bottom = bars.bottom + dp(6))
            (binding.cameraLinkBox.root.layoutParams as ViewGroup.MarginLayoutParams).let {
                it.topMargin = bars.top + dp(8)
                it.marginEnd = bars.right + dp(8)
                binding.cameraLinkBox.root.layoutParams = it
            }
            (binding.transferProgressBar.layoutParams as ViewGroup.MarginLayoutParams).let {
                it.topMargin = bars.top
                binding.transferProgressBar.layoutParams = it
            }
            binding.grid.updatePadding(left = bars.left, right = bars.right)
            layoutGridRoom()
            layoutBottomRoom()
            insets
        }
    }

    /** Back to the home screen: releases idle Wi-Fi immediately so Remote Shutter re-arms fast. */
    private fun openHome() {
        CameraPhotos.closeIfIdle()
        if (home) {
            startActivity(android.content.Intent(this, ShutterActivity::class.java).putExtra(ShutterActivity.EXTRA_SHUTTER, true))
        } else {
            finish()
        }
    }

    private fun wireChrome() {
        binding.viewerBack.setOnClickListener { showGrid() }
        binding.viewerDownload.setOnClickListener { currentPhoto()?.let { downloadOne(it) } }
        binding.viewerShare.setOnClickListener { shareCurrent() }
        binding.viewerEdit.setOnClickListener { editCurrent() }
        binding.viewerInfo.setOnClickListener { openInfoForCurrent() }
        binding.viewerDelete.setOnClickListener { deleteCurrent() }
        binding.navBack.setOnClickListener { openHome() }
        binding.navSettings.setOnClickListener { openSettings() }
        listOf(binding.gridLink, binding.cameraLinkBox).forEach { pill ->
            pill.root.setOnClickListener { onLinkPill() }
            pill.root.setOnLongClickListener { view ->
                if (!CameraPhotos.active) return@setOnLongClickListener false
                view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                disconnectWifi(showToast = true)
                true
            }
        }
        binding.emptyPrimaryAction.setOnClickListener { runEmptyAction() }
        binding.emptyFooter.text = getString(R.string.app_version, BuildConfig.VERSION_NAME)
    }

    private fun openSettings() = startActivity(android.content.Intent(this, CameraActivity::class.java))

    /**
     * Over one picture the bars and the camera's status follow the tap, and
     * give way to a drag or the details; over the tiles the header stays.
     */
    private fun updateChrome(animate: Boolean = true) {
        val onPicture = single
        val bars = onPicture && chromeShown && dragWay == 0 && infoImage == null && currentPhoto() != null
        fade(binding.viewerTopBar, bars, animate)
        fade(binding.viewerBottomBar, bars, animate)
        fade(binding.gridTopBar, !onPicture, animate, hidden = View.INVISIBLE)
        // Over the tiles the status sits in their header, over one picture in its corner: never over the buttons.
        fade(binding.cameraLinkBox.root, linkOn && bars, animate)
        fade(binding.gridLink.root, linkOn, animate)
        layoutBottomRoom()
    }

    /** In or out of sight; [hidden] is what it becomes once out, INVISIBLE to keep its room. */
    private fun fade(view: View, show: Boolean, animate: Boolean = true, hidden: Int = View.GONE) {
        val showing = view.visibility == View.VISIBLE && view.tag != HIDING
        if (show == showing) return
        view.animate().cancel()
        if (show) {
            view.tag = null
            if (view.visibility != View.VISIBLE) {
                view.alpha = if (animate) 0f else 1f
                view.visibility = View.VISIBLE
            }
            if (animate) view.animate().alpha(1f).setDuration(ANIMATION_MS).start() else view.alpha = 1f
        } else if (animate) {
            view.tag = HIDING
            view.animate().alpha(0f).setDuration(ANIMATION_MS).withEndAction {
                view.visibility = hidden
                view.tag = null
            }.start()
        } else {
            view.tag = null
            view.alpha = 0f
            view.visibility = hidden
        }
    }

    /** The first tiles and the button back to the newest just below the header. */
    private fun layoutGridRoom() {
        val room = binding.gridTopBar.height.takeIf { it > 0 } ?: (insetTop + dp(HEADER_DP))
        if (binding.grid.paddingTop != room) binding.grid.updatePadding(top = room)
        binding.toNewest.translationY = room.toFloat()
        binding.emptyScroll.updatePadding(
            left = insetLeft,
            top = room + dp(EMPTY_GAP_DP),
            right = insetRight,
            bottom = insetBottom + dp(EMPTY_GAP_DP),
        )
    }

    /** What the bars at the bottom cover, the navigation bar included. */
    private fun bottomRoom(): Int {
        val bottomBar = binding.viewerBottomBar
        return when {
            single && bottomBar.visibility == View.VISIBLE && bottomBar.tag != HIDING -> maxOf(bottomBar.height, insetBottom)
            !single && selecting -> maxOf(binding.selectionBar.height, insetBottom)
            else -> insetBottom
        }
    }

    /** The note, the trash and the download button above whatever covers the bottom; the last tiles can be scrolled out from under it. */
    private fun layoutBottomRoom() {
        val room = bottomRoom().toFloat()
        if (binding.stateText.translationY != -room) binding.stateText.animate().translationY(-room).setDuration(ANIMATION_MS).start()
        binding.trashTarget.translationY = -insetBottom.toFloat()
        val gridBottom = if (selecting) maxOf(binding.selectionBar.height, insetBottom) else insetBottom
        if (binding.grid.paddingBottom != gridBottom) binding.grid.updatePadding(bottom = gridBottom)
        binding.pager.children.forEach { (binding.pager.getChildViewHolder(it) as? Page)?.liftAbove(room) }
    }

    /** What the action bar offers for the picture shown. */
    private fun updateViewerBar() {
        val photo = currentPhoto()
        val remote = photo != null && photo.uri == null && !photo.isVideo
        enable(binding.viewerDownload, remote && photo?.key !in fetchingKeys)
        enable(binding.viewerShare, photo != null && (photo.uri != null || CameraPhotos.reachable))
        enable(binding.viewerEdit, photo?.uri != null && !photo.isRaw && !photo.isVideo)
        enable(binding.viewerInfo, photo != null)
        // Always tappable: on a protected card it says why a picture only on the camera stays.
        enable(binding.viewerDelete, photo != null)
    }

    private fun enable(view: View, on: Boolean) {
        view.isEnabled = on
        view.alpha = if (on) 1f else DISABLED_ALPHA
    }

    /** At the bottom of the screen, above a bar shown there. */
    private fun snack(text: CharSequence, length: Int = Snackbar.LENGTH_LONG): Snackbar =
        Snackbar.make(binding.root, text, length).apply {
            // A tap may hide the bar meanwhile: the snackbar follows it down.
            isAnchorViewLayoutListenerEnabled = true
            when {
                single && binding.viewerBottomBar.visibility == View.VISIBLE -> anchorView = binding.viewerBottomBar
                !single && selecting -> anchorView = binding.selectionBar
            }
        }

    private fun pageFor(key: String?): Page? = binding.pager.children
        .mapNotNull { binding.pager.getChildViewHolder(it) as? Page }
        .firstOrNull { it.boundKey == key }

    /** The details sheet for the picture shown, as dragging it up opens it. */
    private fun openInfoForCurrent() {
        val photo = currentPhoto() ?: return
        val page = pageFor(photo.key) ?: return
        if (infoAnimator?.isRunning == true || infoImage != null) return
        prepareInfo(page.image, photo)
        updateChrome()
        binding.infoPanel.post { animateInfo(page.image, 1f) }
    }

    private fun editCurrent() {
        val photo = currentPhoto()?.takeUnless { it.isVideo || it.isRaw } ?: return
        val uri = photo.uri ?: return
        editor.launch(PhotoEditorActivity.intent(this, uri))
    }

    /** One picture to another app, brought down first if it is only on the camera. */
    private fun shareCurrent() {
        val photo = currentPhoto() ?: return
        val uri = photo.uri
        when {
            uri != null -> shareChoosing(listOf(photo))
            CameraPhotos.reachable -> downloadOne(photo) { fetched -> shareChoosing(listOf(photo.copy(uri = fetched))) }
            else -> snack(getString(R.string.photos_switch_camera_on)).show()
        }
    }

    /** Into the trash with an undo, as dragging it down does; a picture only on a protected card stays. */
    private fun deleteCurrent() {
        val photo = currentPhoto() ?: return
        if (!canThrowAway(photo)) return
        throwAway(photo)
    }

    /** False, and says why, for a picture only on the camera while its card is protected. */
    private fun canThrowAway(photo: CameraPhotos.Photo): Boolean {
        if (photo.uri != null || Prefs(this).cameraDeleteAllowed) return true
        snack(getString(R.string.photos_card_protected)).show()
        return false
    }

    /**
     * The original of one picture, on its own: several may be asked for, each
     * with its button showing how far it has come. [then] with its copy.
     */
    private fun downloadOne(photo: CameraPhotos.Photo, then: ((Uri) -> Unit)? = null) {
        if (photo.uri != null) {
            then?.invoke(photo.uri)
            return
        }
        if (photo.key in fetchingKeys) return
        if (!CameraPhotos.reachable) {
            snack(getString(R.string.photos_switch_camera_on)).show()
            return
        }
        fetchingKeys += photo.key
        showDownloads()
        CameraPhotos.fetch(this, photo) { fetched ->
            fetchingKeys -= photo.key
            if (isDestroyed) return@fetch
            showDownloads()
            if (fetched != null) {
                refresh()
                then?.invoke(fetched)
            } else {
                snack(getString(if (CameraPhotos.reachable) R.string.photos_download_failed else R.string.photos_switch_camera_on)).show()
            }
        }
    }

    private fun showDownloads() {
        binding.pager.children.forEach {
            (binding.pager.getChildViewHolder(it) as? Page)?.let { page ->
                page.showFullDownload()
                page.showVideoDownload()
            }
        }
        updateViewerBar()
    }

    // endregion

    // region Trash

    /** Out of sight at once; gone for real only once the undo has passed. */
    private fun throwAway(photo: CameraPhotos.Photo) {
        commitTrash()
        pendingTrash = photo
        val reload = refreshWaiting
        show(listed)
        if (reload) refresh()
        undo = snack(getString(R.string.photos_trashed))
            .setAction(R.string.photos_undo) {
                pendingTrash = null
                show((listed.filter { it.key != photo.key } + photo).sortedByDescending { it.taken })
                refresh()
                photos.indexOfFirst { it.key == photo.key }.takeIf { it >= 0 }?.let(pageLayout::scrollToPosition)
            }
            .addCallback(object : Snackbar.Callback() {
                override fun onDismissed(bar: Snackbar, event: Int) {
                    if (event != DISMISS_EVENT_ACTION) commitTrash()
                }
            })
            .also { it.show() }
    }

    private fun commitTrash() {
        val photo = pendingTrash ?: return
        pendingTrash = null
        CameraPhotos.trash(this, photo)
    }

    // endregion

    // region Dragging a picture

    /** The picture follows the finger, up into the corner over its details or down towards the trash. */
    private fun dragPicture(image: ZoomImageView, photo: CameraPhotos.Photo?, dy: Float): Boolean {
        if (photo == null || infoAnimator?.isRunning == true) return false
        if (dragWay == 0) {
            dragWay = if (dy < 0) UP else DOWN
            if (dragWay == UP) prepareInfo(image, photo)
            updateChrome()
        }
        if (dragWay == UP) {
            setInfoProgress(image, (-dy / infoDistance()).coerceIn(0f, 1f))
            return true
        }
        return pullToTrash(image, photo, maxOf(0f, dy))
    }

    private fun releasePicture(image: ZoomImageView, dy: Float, velocity: Float, cancelled: Boolean) {
        val way = dragWay
        dragWay = 0
        // A picture only on a protected card is not thrown away: it goes back, and the reason is told.
        val toTrash = trashArmed.takeUnless { cancelled }?.takeIf(::canThrowAway)
        setTrashArmed(null)
        if (way != UP) updateChrome()
        if (way == UP) {
            animateInfo(image, if (infoProgress > INFO_OPEN_AT || velocity < -INFO_FLING) 1f else 0f)
        } else if (way == DOWN && toTrash != null) {
            dropIntoTrash(image, toTrash)
        } else if (way == DOWN) {
            if (refreshWaiting) refresh()
            // Not over the trash: back into place, without carrying on the finger's speed.
            image.animate().translationY(0f).scaleX(1f).scaleY(1f).alpha(1f).setDuration(ANIMATION_MS).start()
            binding.trashTarget.animate().alpha(0f).scaleX(TRASH_TARGET_SMALL).scaleY(TRASH_TARGET_SMALL).setDuration(ANIMATION_MS).start()
        }
    }

    /**
     * The further the picture goes, the harder it pulls back, until it is over
     * the trash; it drops in only when the finger lifts there, and dragged back
     * out it is kept.
     */
    private fun pullToTrash(image: ZoomImageView, photo: CameraPhotos.Photo, dy: Float): Boolean {
        val snapAt = binding.root.height * TRASH_SNAP
        val progress = (dy / snapAt).coerceIn(0f, 1f)
        val travel = snapAt * TRASH_TRAVEL
        image.translationY = travel * (1f - kotlin.math.exp(-dy / travel))
        val shrink = 1f - TRASH_SHRINK * progress
        image.scaleX = shrink
        image.scaleY = shrink
        binding.trashTarget.apply {
            alpha = progress
            val grow = TRASH_TARGET_SMALL + (1f - TRASH_TARGET_SMALL) * progress
            scaleX = grow
            scaleY = grow
        }
        // A little way back before it lets go, so a finger resting at the edge does not flicker.
        val over = progress >= 1f || trashArmed != null && progress > TRASH_LEAVE
        if (over != (trashArmed != null)) {
            setTrashArmed(photo.takeIf { over })
            image.performHapticFeedback(
                if (over) android.view.HapticFeedbackConstants.CONFIRM else android.view.HapticFeedbackConstants.CLOCK_TICK,
            )
        }
        image.alpha = if (over) TRASH_OVER_ALPHA else 1f
        return true
    }

    /** The picture to drop in when the finger lifts, the trash red while there is one. */
    private fun setTrashArmed(photo: CameraPhotos.Photo?) {
        val target = binding.trashTarget
        if (trashTint == null) trashTint = target.backgroundTintList
        trashArmed = photo
        target.backgroundTintList = if (photo != null) android.content.res.ColorStateList.valueOf(TRASH_RED) else trashTint
    }

    private fun dropIntoTrash(image: ZoomImageView, photo: CameraPhotos.Photo) {
        droppingImage = image
        val target = binding.trashTarget
        target.backgroundTintList = android.content.res.ColorStateList.valueOf(TRASH_RED)
        val targetX = target.x + target.width / 2f - image.width / 2f
        val targetY = target.y + target.height / 2f - image.height / 2f
        image.animate()
            .translationX(targetX).translationY(targetY)
            .scaleX(TRASH_GONE).scaleY(TRASH_GONE).alpha(0.4f)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .setDuration(TRASH_DROP_MS)
            .withEndAction {
                image.animate().setInterpolator(null)
                droppingImage = null
                resetPicture(image)
                target.animate().scaleX(TRASH_TARGET_BUMP).scaleY(TRASH_TARGET_BUMP).setDuration(TRASH_DROP_MS / 2).withEndAction {
                    target.animate().alpha(0f).scaleX(TRASH_TARGET_SMALL).scaleY(TRASH_TARGET_SMALL).setDuration(ANIMATION_MS)
                        .withEndAction { if (trashArmed == null) target.backgroundTintList = trashTint }.start()
                }.start()
                throwAway(photo)
            }
            .start()
    }

    private fun resetPicture(image: View) {
        image.animate().cancel()
        image.translationX = 0f
        image.translationY = 0f
        image.scaleX = 1f
        image.scaleY = 1f
        image.alpha = 1f
    }

    private fun infoDistance() = binding.root.height * INFO_DISTANCE

    /** The details read, the sheet laid out below the screen ready to come up. */
    private fun prepareInfo(image: ZoomImageView, photo: CameraPhotos.Photo) {
        infoImage = image
        binding.infoRows.removeAllViews()
        addInfoRow(getString(R.string.info_name), photo.filename)
        photo.takeIf { it.taken > 0 }?.let {
            addInfoRow(getString(R.string.info_taken), DateUtils.formatDateTime(this, it.taken, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME))
        }
        showHistogram(image)
        if (photo.slot in 1..2) {
            addInfoRow(getString(R.string.info_slot), getString(R.string.photos_filter_slot, photo.slot))
        }
        val uri = photo.uri
        if (uri == null) {
            addInfoRow(getString(R.string.info_where), getString(R.string.info_on_camera))
            FilmSimulationIndex.filmOf(this, photo.key)?.let { addInfoRow(getString(R.string.info_film), it) }
        } else {
            runCatching {
                decoder.execute {
                    val details = runCatching { PhotoDetails.read(this, uri) }.getOrNull()
                    binding.root.post { if (infoImage === image && details != null) showDetails(photo, details) }
                }
            }
        }
        val insets = androidx.core.view.ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        binding.infoRows.updatePadding(bottom = dp(12) + (insets?.bottom ?: 0))
        binding.infoLayer.visibility = View.VISIBLE
        fitInfoPanel(image)
        binding.infoPanel.translationY = binding.root.height.toFloat()
    }

    /** The levels of the picture shown, small or a camera's preview alike, worked out on a copy a few hundred pixels across. */
    private fun showHistogram(image: ZoomImageView) {
        val view = binding.infoHistogram
        view.visibility = View.GONE
        val shown = (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: return
        runCatching {
            decoder.execute {
                val histogram = runCatching { histogramOf(shown) }.getOrNull() ?: return@execute
                main.post {
                    if (infoImage !== image || isDestroyed) return@post
                    view.show(histogram)
                    view.visibility = View.VISIBLE
                    refitInfo()
                }
            }
        }
    }

    private fun histogramOf(bitmap: Bitmap): Exposure.Histogram {
        val (w, h) = ShareExport.fitDimensions(bitmap.width, bitmap.height, HISTOGRAM_SIDE)
        var small = if (w != bitmap.width || bitmap.config == Bitmap.Config.HARDWARE) Bitmap.createScaledBitmap(bitmap, w, h, true) else bitmap
        if (small.config == Bitmap.Config.HARDWARE) small = small.copy(Bitmap.Config.ARGB_8888, false)
        return Exposure.apply(small, null, 0)
    }

    /** Grown by what was read later: refitted, and kept at the same place in its travel. */
    private fun refitInfo() {
        infoImage?.let(::fitInfoPanel)
        binding.infoPanel.post { infoImage?.let { setInfoProgress(it, infoProgress) } }
    }

    private fun showDetails(photo: CameraPhotos.Photo, details: PhotoDetails) {
        details.camera?.let { addInfoRow(getString(R.string.info_camera), it) }
        details.lens?.let { addInfoRow(getString(R.string.info_lens), it) }
        details.filmSimulation?.let {
            FilmSimulationIndex.record(this, photo.key, it)
            addInfoRow(getString(R.string.info_film), it)
        }
        details.dynamicRange?.takeIf { it != "DR100" }?.let { addInfoRow(getString(R.string.info_dynamic_range), it) }
        details.exposure?.let { addInfoRow(getString(R.string.info_exposure), it) }
        details.focal?.let { focal ->
            addInfoRow(getString(R.string.info_focal), details.focal35?.let { getString(R.string.info_focal_equivalent, focal, it) } ?: focal)
        }
        details.size?.let { addInfoRow(getString(R.string.info_size), it) }
        details.location?.let { (lat, lon) ->
            val text = String.format(java.util.Locale.US, "%.5f, %.5f", lat, lon)
            addInfoRow(getString(R.string.info_location), text, R.drawable.ic_place) { openMap(lat, lon, photo.filename) }
        }
        refitInfo()
    }

    private fun addInfoRow(label: String, value: String, icon: Int? = null, onClick: (() -> Unit)? = null) {
        val row = layoutInflater.inflate(R.layout.item_info, binding.infoRows, false)
        row.findViewById<TextView>(R.id.label).text = label
        row.findViewById<TextView>(R.id.value).apply {
            text = value
            if (onClick != null) setTextColor(LINK_BLUE)
        }
        row.findViewById<ImageView>(R.id.icon).apply {
            visibility = if (icon != null) View.VISIBLE else View.GONE
            icon?.let(::setImageResource)
        }
        if (onClick != null) {
            row.isClickable = true
            row.isFocusable = true
            row.contentDescription = getString(R.string.info_location_open)
            row.setOnClickListener { onClick() }
        } else {
            row.background = null
        }
        binding.infoRows.addView(row)
    }

    /** The sheet no taller than the room below the small picture in the corner. */
    private fun fitInfoPanel(image: ZoomImageView) {
        val room = binding.root.height - miniBottom(image) - dp(12)
        binding.infoPanel.layoutParams = binding.infoPanel.layoutParams.apply {
            binding.infoContent.measure(
                View.MeasureSpec.makeMeasureSpec(binding.root.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            height = if (binding.infoContent.measuredHeight > room) room.toInt() else ViewGroup.LayoutParams.WRAP_CONTENT
        }
    }

    private fun miniScale(bounds: android.graphics.RectF) = dp(INFO_MINI_DP) / maxOf(bounds.width(), bounds.height(), 1f)

    private fun miniTop(): Float {
        val insets = androidx.core.view.ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.displayCutout())
        return (insets?.top ?: 0) + dp(16).toFloat()
    }

    private fun miniBottom(image: ZoomImageView): Float {
        val bounds = image.shownBounds() ?: return miniTop()
        return miniTop() + bounds.height() * miniScale(bounds)
    }

    /**
     * Partway between the whole picture and a small one in the top right
     * corner, with the details coming up from the bottom as far.
     */
    private fun setInfoProgress(image: ZoomImageView, progress: Float) {
        infoProgress = progress
        val bounds = image.shownBounds() ?: android.graphics.RectF(0f, 0f, image.width.toFloat(), image.height.toFloat())
        val mini = miniScale(bounds)
        val scale = 1f + (mini - 1f) * progress
        val width = image.width / 2f
        val height = image.height / 2f
        val toX = image.width - dp(16) - bounds.width() * mini / 2
        val toY = miniTop() + bounds.height() * mini / 2
        val x = bounds.centerX() + (toX - bounds.centerX()) * progress
        val y = bounds.centerY() + (toY - bounds.centerY()) * progress
        image.pivotX = width
        image.pivotY = height
        image.scaleX = scale
        image.scaleY = scale
        image.translationX = x - width - (bounds.centerX() - width) * scale
        image.translationY = y - height - (bounds.centerY() - height) * scale
        val panel = binding.infoPanel
        panel.translationY = (1f - progress) * (panel.height.takeIf { it > 0 } ?: binding.root.height)
    }

    private fun animateInfo(image: ZoomImageView, to: Float) {
        infoAnimator?.cancel()
        infoAnimator = android.animation.ValueAnimator.ofFloat(infoProgress, to).apply {
            duration = (INFO_ANIMATION_MS * kotlin.math.abs(to - infoProgress)).toLong().coerceAtLeast(1)
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { setInfoProgress(image, it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (to == 0f) {
                        binding.infoLayer.visibility = View.GONE
                        resetPicture(image)
                        infoImage = null
                        updateChrome()
                        if (refreshWaiting) refresh()
                    }
                    leaveInfo.isEnabled = to == 1f
                }
            })
            start()
        }
    }

    private fun closeInfo() {
        infoImage?.let { animateInfo(it, 0f) } ?: run {
            binding.infoLayer.visibility = View.GONE
            updateChrome()
        }
    }

    /** The place on the phone's map app, or on the web map without one. */
    private fun openMap(lat: Double, lon: Double, label: String) {
        val point = String.format(java.util.Locale.US, "%.6f,%.6f", lat, lon)
        val geo = Uri.parse("geo:$point?q=$point(${Uri.encode(label)})")
        runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, geo)) }.onFailure {
            runCatching {
                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=$point")))
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    // endregion

    // region Selection

    private fun startSelection(photo: CameraPhotos.Photo) {
        beginSelecting()
        toggle(photo)
    }

    private fun beginSelecting() {
        selecting = true
        leaveSelection.isEnabled = true
        showFilters()
        binding.root.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
    }

    /** Ticks and day buttons redrawn, and the bar's count. */
    private fun refreshSelection() {
        tiles.notifyItemRangeChanged(0, tiles.itemCount, SELECTION)
        updateSelectionBar()
    }

    /** Every picture shown under the filter, or none when all of them already are. */
    private fun toggleAll() {
        if (downloadingSelection) return
        val keys = photos.map { it.key }
        if (keys.isNotEmpty() && selected.containsAll(keys)) {
            endSelection()
            return
        }
        selected.addAll(keys)
        refreshSelection()
    }

    /** A day's pictures, from its header: all selected, or all let go when they already were. */
    private fun toggleDay(day: Long) {
        if (downloadingSelection) return
        val keys = tiles.photosOf(day).map { it.key }
        if (keys.isEmpty()) return
        if (selecting && selected.containsAll(keys)) {
            selected.removeAll(keys.toSet())
            if (selected.isEmpty()) {
                endSelection()
                return
            }
        } else {
            if (!selecting) beginSelecting()
            selected.addAll(keys)
        }
        refreshSelection()
    }

    private fun toggle(photo: CameraPhotos.Photo) {
        if (!selected.remove(photo.key)) selected.add(photo.key)
        if (selected.isEmpty() && !downloadingSelection) {
            endSelection()
            return
        }
        refreshSelection()
    }

    /** Begins a drag selection from the tile at [position], selecting or deselecting as it did. */
    private fun startDrag(position: Int, photo: CameraPhotos.Photo) {
        dragAnchor = position
        dragLast = position
        dragSelects = photo.key in selected
        dragBase = selected.toSet()
    }

    private fun dragTo(x: Float, y: Float) {
        // Near the top or bottom edge the grid scrolls on by itself.
        val edge = resources.displayMetrics.density * 64
        when {
            y < edge -> binding.grid.scrollBy(0, -(edge - y).toInt() / 3)
            y > binding.grid.height - edge -> binding.grid.scrollBy(0, (y - binding.grid.height + edge).toInt() / 3)
        }
        val child = binding.grid.findChildViewUnder(x, y) ?: return
        val position = binding.grid.getChildAdapterPosition(child)
        if (position == RecyclerView.NO_POSITION || position == dragLast) return
        dragLast = position
        val range = (minOf(dragAnchor, position)..maxOf(dragAnchor, position)).mapNotNull { tiles.photoAt(it)?.key }
        selected.clear()
        selected.addAll(if (dragSelects) dragBase + range else dragBase - range.toSet())
        refreshSelection()
    }

    private fun endSelection() {
        selecting = false
        selected.clear()
        leaveSelection.isEnabled = false
        showFilters()
        tiles.notifyItemRangeChanged(0, tiles.itemCount, SELECTION)
        updateSelectionBar()
    }

    private fun updateSelectionBar() {
        binding.selectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        // The last tiles can still be scrolled out from under the bar.
        binding.selectionBar.post { layoutBottomRoom() }
        val busy = downloadingSelection
        val importing = CameraPhotos.importing
        val moving = CameraPhotos.progress
        val chosen = selectedPhotos()
        binding.selectionCount.text = when {
            !busy -> chosen.sumOf { it.size.coerceAtLeast(0L) }.takeIf { it > 0 }
                ?.let { getString(R.string.photos_selected_size, selected.size, CameraTransfer.formatBytes(it)) }
                ?: getString(R.string.photos_selected, selected.size)
            importing != null && moving != null && moving.fileCount == importing.second ->
                getString(R.string.photos_selection_downloading_detail, importing.first + 1, importing.second, CameraTransfer.describe(moving))
            importing != null -> getString(R.string.photos_selection_downloading, importing.first + 1, importing.second)
            // Still joining the camera's Wi-Fi.
            else -> getString(R.string.photos_selection_downloading, 1, selectionTotal)
        }
        binding.selectionClose.contentDescription = getString(if (busy) R.string.photos_selection_stop else R.string.photos_selection_close)
        binding.selectionAll.visibility = if (busy) View.GONE else View.VISIBLE
        val everything = photos.isNotEmpty() && selected.containsAll(photos.map { it.key })
        binding.selectionAll.setText(if (everything) R.string.photos_deselect_all else R.string.photos_select_all)
        binding.selectionDownload.isEnabled = !busy && CameraPhotos.reachable && chosen.any { it.uri == null }
        binding.selectionShare.isEnabled = !busy && chosen.any { it.uri != null || CameraPhotos.reachable }
        binding.selectionDelete.isEnabled = !busy && chosen.isNotEmpty()
        listOf(binding.selectionDownload, binding.selectionShare, binding.selectionDelete).forEach { it.alpha = if (it.isEnabled) 1f else 0.38f }
    }

    private fun selectedPhotos() = photos.filter { it.key in selected }

    /**
     * The selected pictures not on the phone yet, as an import of their own:
     * one after the other, carried on over a dropped link, stopped by the
     * cross or the camera button. [then] once all are down, not when stopped.
     */
    private fun downloadSelection(skipRaw: Boolean = false, then: (() -> Unit)? = null) {
        val wanted = selectedPhotos().filter { it.uri == null && !(skipRaw && it.isRaw) }
        if (wanted.isEmpty()) {
            then?.invoke()
            return
        }
        downloadingSelection = true
        selectionTotal = wanted.size
        updateSelectionBar()
        updateCameraLink()
        CameraPhotos.importKeys(this, wanted.map { it.key }) { _, stopped ->
            downloadingSelection = false
            if (isDestroyed) return@importKeys
            updateCameraLink()
            endSelection()
            refresh()
            if (!stopped) then?.invoke()
        }
    }

    /**
     * The selected pictures to another app. Those still only on the camera
     * come down first while it is reachable; otherwise they are left out.
     */
    private fun shareSelection(jpegOnly: Boolean = false) {
        val keys = selected.toList()
        val share = {
            // Read again: the ones just brought down have their files only now.
            val chosen = CameraPhotos.photos(this).filter { it.key in keys && !(jpegOnly && it.isRaw) }
            val ready = chosen.filter { it.uri != null }
            if (ready.size < chosen.size) {
                Snackbar.make(binding.root, getString(R.string.photos_share_skipped, chosen.size - ready.size), Snackbar.LENGTH_LONG).show()
            }
            if (ready.isNotEmpty()) shareChoosing(ready)
        }
        if (CameraPhotos.reachable) downloadSelection(skipRaw = jpegOnly, then = share) else share()
    }

    /**
     * Before the selected pictures come down: with RAFs among them, a hundred
     * and more megabytes each, beside JPEGs or many on their own, the choice
     * to leave them on the camera. [go] with whether to.
     */
    private fun confirmTransfer(share: Boolean, go: (jpegOnly: Boolean) -> Unit) {
        val chosen = selectedPhotos()
        val remote = chosen.filter { it.uri == null }.takeIf { !share || CameraPhotos.reachable }.orEmpty()
        val jpegs = remote.filter { !it.isRaw && !it.isVideo }
        val raws = remote.filter { it.isRaw }
        val rawBytes = raws.sumOf { it.size.coerceAtLeast(0L) }
        if (raws.isEmpty() || jpegs.isEmpty() && rawBytes < RAW_ASK_BYTES) {
            go(false)
            return
        }
        val jpegBytes = jpegs.sumOf { it.size.coerceAtLeast(0L) }
        val message = if (jpegs.isNotEmpty()) {
            getString(R.string.photos_choice_breakdown, jpegs.size, CameraTransfer.formatBytes(jpegBytes), raws.size, CameraTransfer.formatBytes(rawBytes))
        } else {
            getString(R.string.photos_choice_raf_only, raws.size, CameraTransfer.formatBytes(rawBytes))
        }
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(if (share) R.string.photos_share_choice_title else R.string.photos_download_choice_title)
            .setMessage(message)
            .setPositiveButton(R.string.photos_choice_all) { _, _ -> go(false) }
            .setNegativeButton(R.string.photos_cancel, null)
        // Leaving the RAFs behind leaves something only when there is a JPEG to take.
        if (chosen.any { !it.isRaw && !it.isVideo }) dialog.setNeutralButton(R.string.photos_choice_jpeg_only) { _, _ -> go(true) }
        dialog.show()
    }

    /**
     * Pictures on the phone to another app: with a JPEG among them, as they
     * are or as lighter copies for chat apps, framed or not; films and raws
     * go as they are.
     */
    private fun shareChoosing(chosen: List<CameraPhotos.Photo>) {
        val ready = chosen.filter { it.uri != null }
        if (ready.isEmpty()) return
        if (ready.none { !it.isRaw && !it.isVideo }) {
            share(ready.mapNotNull { it.uri }, ready)
            return
        }
        val modes = listOf(
            ShareExport.Mode.ORIGINAL to choice(R.string.share_mode_original, R.string.share_mode_original_detail),
            ShareExport.Mode.HD to choice(R.string.share_mode_hd, R.string.share_mode_hd_detail),
            ShareExport.Mode.FRAME to choice(R.string.share_mode_frame, R.string.share_mode_frame_detail),
        )
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.share_mode_title)
            .setItems(modes.map { it.second }.toTypedArray()) { _, which ->
                when (val mode = modes[which].first) {
                    ShareExport.Mode.ORIGINAL -> share(ready.mapNotNull { it.uri }, ready)
                    else -> exportAndShare(ready, mode)
                }
            }
            .setNegativeButton(R.string.photos_cancel, null)
            .show()
    }

    /** A choice's name over a line saying what it is for, smaller and dimmer. */
    private fun choice(title: Int, detail: Int): CharSequence = android.text.SpannableStringBuilder(getString(title)).apply {
        append("\n")
        val start = length
        append(getString(detail))
        setSpan(android.text.style.RelativeSizeSpan(0.82f), start, length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(android.text.style.ForegroundColorSpan(CHOICE_DETAIL), start, length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /**
     * Each JPEG's lighter copy made off the main thread, then all shared at
     * once; a copy that cannot be made goes as its original.
     */
    private fun exportAndShare(chosen: List<CameraPhotos.Photo>, mode: ShareExport.Mode) {
        val jpegs = chosen.count { !it.isRaw && !it.isVideo }
        val waiting = snack(getString(R.string.share_preparing, jpegs), Snackbar.LENGTH_INDEFINITE).also { it.show() }
        val app = applicationContext
        runCatching {
            exporter.execute {
                var made = 0
                val uris = chosen.mapNotNull { photo ->
                    val uri = photo.uri ?: return@mapNotNull null
                    if (photo.isRaw || photo.isVideo) return@mapNotNull uri
                    val file = runCatching {
                        val text = if (mode == ShareExport.Mode.FRAME) frameText(app, uri) else null
                        ShareExport.export(app, uri, photo.filename, mode, text)
                    }.onFailure { android.util.Log.w(Prefs.TAG, "No copy to share of ${photo.filename}", it) }.getOrNull()
                    file?.let { made++; ShareExport.uriFor(app, it) } ?: uri
                }
                main.post {
                    waiting.dismiss()
                    if (isDestroyed) return@post
                    if (made == 0) {
                        snack(getString(R.string.share_failed)).show()
                        return@post
                    }
                    share(uris, chosen)
                }
            }
        }
    }

    private fun frameText(context: android.content.Context, uri: Uri): ShareExport.FrameText {
        val details = runCatching { PhotoDetails.read(context, uri) }.getOrNull()
        return ShareExport.FrameText(
            camera = details?.camera,
            lens = details?.lens,
            caption = details?.let { ShareExport.formatCaption(it.focalMm, it.fNumber, it.exposureSeconds, it.iso) },
            film = details?.filmSimulation,
        )
    }

    private fun share(uris: List<Uri>, shared: List<CameraPhotos.Photo>) {
        val type = when {
            shared.all { it.isVideo } -> "video/*"
            // A RAF beside JPEGs: any image, or the apps that take only JPEGs are offered a raw.
            shared.none { it.isVideo } -> if (shared.any { it.isRaw }) "image/*" else "image/jpeg"
            else -> "*/*"
        }
        val intent = if (uris.size == 1) {
            android.content.Intent(android.content.Intent.ACTION_SEND).putExtra(android.content.Intent.EXTRA_STREAM, uris[0])
        } else {
            android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, ArrayList(uris))
        }
        intent.type = type
        // Each picture readable by the app chosen, which the clip data carries for a list of them.
        intent.clipData = android.content.ClipData.newRawUri(null, uris[0]).apply {
            uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) }
        }
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(android.content.Intent.createChooser(intent, null))
    }

    /**
     * Asked first: off the camera's card there is no undo. With the card
     * protected only the phone's copies go, and the dialog says so; pictures
     * only on the camera are left out.
     */
    private fun confirmDeleteSelection() {
        val chosen = selectedPhotos()
        if (chosen.isEmpty()) return
        val protectedCard = !Prefs(this).cameraDeleteAllowed
        val deletable = if (protectedCard) chosen.filter { it.uri != null } else chosen
        if (deletable.isEmpty()) {
            snack(getString(R.string.photos_card_protected)).show()
            return
        }
        val kept = chosen.size - deletable.size
        val message = if (protectedCard) {
            listOfNotNull(
                getString(R.string.photos_delete_message_protected),
                kept.takeIf { it > 0 }?.let { getString(R.string.photos_delete_kept_on_camera, it) },
            ).joinToString("\n\n")
        } else {
            getString(R.string.photos_delete_message)
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.photos_delete_title, deletable.size))
            .setMessage(message)
            .setNegativeButton(R.string.photos_cancel, null)
            .setPositiveButton(R.string.photos_delete) { _, _ ->
                endSelection()
                deletable.forEach { CameraPhotos.trash(this, it) }
            }
            .show()
    }

    // endregion

    // region Single picture and grid

    /** From the picture to the tiles, the tiles growing into place around it. */
    private fun showGrid() {
        if (binding.grid.visibility == View.VISIBLE) return
        val key = currentPhoto()?.key
        // On its side the screen is wide enough for four tiles from the start.
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && gridLayout.spanCount != LANDSCAPE_TILES) {
            gridLayout.spanCount = LANDSCAPE_TILES
            tiles.notifyItemRangeChanged(0, tiles.itemCount)
        }
        leavePicture.isEnabled = false
        // Where the tiles were left, unless the picture shown now is out of sight there.
        tiles.positionOf(key)?.takeUnless { it in gridLayout.findFirstCompletelyVisibleItemPosition()..gridLayout.findLastCompletelyVisibleItemPosition() }
            ?.let { gridLayout.scrollToPositionWithOffset(it, binding.root.height / 3) }
        binding.grid.apply {
            alpha = 0f
            scaleX = 1.3f
            scaleY = 1.3f
            visibility = View.VISIBLE
            animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(ANIMATION_MS).start()
        }
        binding.pager.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setDuration(ANIMATION_MS)
            .withEndAction { binding.pager.visibility = View.INVISIBLE }.start()
        showFilters()
        updateCaption()
        layoutBottomRoom()
        binding.grid.post { updateToNewest() }
    }

    /** Back to one picture, [photo] or the one the grid was opened from. */
    private fun showPage(photo: CameraPhotos.Photo?) {
        photo?.let { chosen ->
            val index = photos.indexOfFirst { it.key == chosen.key }.takeIf { it >= 0 } ?: return@let
            pageLayout.scrollToPosition(index)
            // Chosen again, a picture not on the phone yet is asked for again.
            if (chosen.uri == null) {
                stale = chosen.key
                pages.notifyItemChanged(index)
            }
        }
        leavePicture.isEnabled = true
        binding.pager.apply {
            visibility = View.VISIBLE
            animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(ANIMATION_MS).start()
        }
        // The bars come back with a picture chosen, whatever a tap left them as.
        chromeShown = true
        binding.grid.animate().alpha(0f).scaleX(1.3f).scaleY(1.3f).setDuration(ANIMATION_MS)
            .withEndAction {
                binding.grid.visibility = View.GONE
                updateToNewest()
                updateChrome()
            }.start()
        binding.pager.post { updateCaption() }
    }

    private sealed interface FilterTag {
        data class Kind(val kind: PhotoFilter) : FilterTag
        data class Slot(val slot: Int) : FilterTag
        data object Film : FilterTag
    }

    /**
     * The filter pills in the header over the tiles: media kind, dual SD card slot
     * (when photos span multiple slots), and Fujifilm film simulation picker (when indexed).
     */
    private fun showFilters(
        offered: List<PhotoFilter> = offeredFilters,
        slots: List<Int> = offeredSlots,
        films: List<GalleryFilter.FilmOption> = offeredFilms,
    ) {
        val bar = binding.filterBar
        val signature = Triple(offered, slots, films.isNotEmpty())
        val structureChanged = signature != renderedFilterSignature
        offeredFilters = offered
        offeredSlots = slots
        offeredFilms = films
        renderedFilterSignature = signature

        val hasAny = offered.isNotEmpty() || slots.isNotEmpty() || films.isNotEmpty()
        if (structureChanged) {
            bar.removeAllViews()
            var groups = 0
            fun addDividerIfNeeded() {
                if (groups++ == 0) return
                bar.addView(
                    View(this).apply { setBackgroundColor(0x33FFFFFF) },
                    LinearLayout.LayoutParams(dp(1), dp(18)).apply {
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        marginEnd = dp(8)
                    },
                )
            }
            fun makePill(tag: FilterTag, label: CharSequence, onClick: () -> Unit): TextView = TextView(this).apply {
                this.tag = tag
                text = label
                contentDescription = getString(R.string.photos_filter_shown, label)
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                minHeight = dp(36)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setBackgroundResource(R.drawable.bg_pill)
                setOnClickListener { onClick() }
            }
            val pillLp = {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
            }

            if (offered.isNotEmpty()) {
                addDividerIfNeeded()
                offered.forEach { kind ->
                    bar.addView(makePill(FilterTag.Kind(kind), getString(kind.label)) { chooseFilter(kind) }, pillLp())
                }
            }
            if (slots.isNotEmpty()) {
                addDividerIfNeeded()
                slots.forEach { slot ->
                    bar.addView(
                        makePill(FilterTag.Slot(slot), getString(R.string.photos_filter_slot, slot)) { toggleSlotFilter(slot) },
                        pillLp(),
                    )
                }
            }
            if (films.isNotEmpty()) {
                addDividerIfNeeded()
                bar.addView(makePill(FilterTag.Film, filmPillLabel()) { openFilmPicker() }, pillLp())
            }
        }

        bar.children.forEach { view ->
            val pill = view as? TextView ?: return@forEach
            val on = when (val t = pill.tag) {
                is FilterTag.Kind -> t.kind == galleryFilter.kind
                is FilterTag.Slot -> t.slot == galleryFilter.slot
                FilterTag.Film -> {
                    pill.text = filmPillLabel()
                    pill.contentDescription = getString(R.string.photos_filter_shown, pill.text)
                    galleryFilter.film != null
                }
                else -> false
            }
            pill.isSelected = on
            pill.backgroundTintList = android.content.res.ColorStateList.valueOf(if (on) PILL_ON else PILL_OFF)
            pill.setTextColor(if (on) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
        // Kept in its room while selecting, so the tiles do not jump; the way home and the settings likewise.
        binding.filterScroll.visibility = when {
            !hasAny -> View.GONE
            selecting -> View.INVISIBLE
            else -> View.VISIBLE
        }
        val nav = if (selecting) View.INVISIBLE else View.VISIBLE
        binding.navBack.visibility = nav
        binding.navSettings.visibility = nav
    }

    private fun filmPillLabel(): String {
        val active = galleryFilter.film ?: return getString(R.string.photos_filter_film)
        return getString(R.string.photos_filter_film_active, GalleryFilter.shortFilmName(active))
    }

    private fun chooseFilter(kind: PhotoFilter) {
        if (kind == galleryFilter.kind) return
        galleryFilter = galleryFilter.copy(kind = kind)
        applyGalleryFilter()
    }

    private fun toggleSlotFilter(slot: Int) {
        val next = if (galleryFilter.slot == slot) null else slot
        galleryFilter = galleryFilter.copy(slot = next)
        applyGalleryFilter()
    }

    private fun openFilmPicker() {
        val options = offeredFilms
        if (options.isEmpty()) return
        val labels = Array(options.size + 1) { index ->
            if (index == 0) {
                getString(R.string.photos_filter_film_all)
            } else {
                val opt = options[index - 1]
                getString(R.string.photos_filter_film_item, opt.name, opt.count)
            }
        }
        val checked = galleryFilter.film?.let { active ->
            options.indexOfFirst { it.name == active }.takeIf { it >= 0 }?.plus(1)
        } ?: 0
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.photos_filter_film_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val chosen = if (which <= 0) null else options.getOrNull(which - 1)?.name
                dialog.dismiss()
                if (chosen != galleryFilter.film) {
                    galleryFilter = galleryFilter.copy(film = chosen)
                    applyGalleryFilter()
                }
            }
            .setNegativeButton(R.string.photos_cancel, null)
            .show()
    }

    private fun applyGalleryFilter() {
        show(listed)
        gridLayout.scrollToPosition(0)
        binding.grid.post { updateToNewest() }
    }

    private fun setSpan(columns: Int) {
        TransitionManager.beginDelayedTransition(binding.grid, ChangeBounds().setDuration(ANIMATION_MS))
        gridLayout.spanCount = columns
        tiles.notifyItemRangeChanged(0, tiles.itemCount)
    }

    // endregion

    private inner class Pages : RecyclerView.Adapter<Page>() {
        override fun getItemCount() = photos.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Page =
            Page(LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false))

        override fun onBindViewHolder(holder: Page, position: Int) = holder.bind(photos[position])

        override fun onViewRecycled(holder: Page) = holder.recycled()
    }

    private inner class Page(view: View) : RecyclerView.ViewHolder(view) {
        val image: ZoomImageView = view.findViewById(R.id.image)
        private val progress: ProgressBar = view.findViewById(R.id.progress)
        private val note: TextView = view.findViewById(R.id.note)
        private val onCamera: View = view.findViewById(R.id.onCamera)
        private val play: View = view.findViewById(R.id.play)
        private val videoDownloadCard: View = view.findViewById(R.id.videoDownloadCard)
        private val videoDownloadTitle: TextView = view.findViewById(R.id.videoDownloadTitle)
        private val videoDownloadBar: com.google.android.material.progressindicator.LinearProgressIndicator = view.findViewById(R.id.videoDownloadBar)
        private val videoDownloadStats: TextView = view.findViewById(R.id.videoDownloadStats)
        private val videoDownloadCancel: com.google.android.material.button.MaterialButton = view.findViewById(R.id.videoDownloadCancel)
        private val fullDownload: com.google.android.material.button.MaterialButton = view.findViewById(R.id.fullDownload)
        private var key: String? = null
        private var full = false
        /** The preview was asked for; a refresh need not ask again. */
        private var requested = false
        /** The original behind a large local JPEG shown scaled down, read piece by piece when zoomed in. */
        private var region: RegionSource? = null
        /** Bumped by every new request and release: a piece read for an older one is dropped. */
        @Volatile private var regionToken = 0
        private var detailSample = 0

        val boundKey: String? get() = key

        init {
            image.onTap = { toggleViewerChrome() }
            image.onPinchOut = { showGrid() }
            // Held, a picture on the phone opens in the editor; a film does not, nor a raw, which it cannot save.
            image.onLongPress = {
                photos.firstOrNull { it.key == key }?.takeUnless { it.isVideo || it.isRaw }?.uri?.let { uri ->
                    image.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    editor.launch(PhotoEditorActivity.intent(this@PhotoViewerActivity, uri))
                }
            }
            image.onVerticalDrag = { dy -> dragPicture(image, photos.firstOrNull { it.key == key }, dy) }
            image.onVerticalRelease = { dy, velocity, cancelled -> releasePicture(image, dy, velocity, cancelled) }
            image.onViewportChanged = { visible, _, viewW, viewH -> requestDetail(visible, viewW, viewH) }
        }

        /** Taken out of the pager: bound again, even to the same picture, it is read anew. */
        fun recycled() {
            releaseRegion()
            key = null
        }

        fun releaseRegion() {
            regionToken++
            region?.close()
            region = null
            detailSample = 0
            image.setDetailRegion(null, null)
        }

        /** A local JPEG much larger than its bitmap: zoomed in, the original's own pixels are read over it. */
        private fun useRegion(photo: CameraPhotos.Photo, uri: Uri, decoded: Decoded) {
            releaseRegion()
            if (photo.isRaw || photo.isVideo) return
            val (fullW, _) = RegionMath.uprightSize(decoded.rawW, decoded.rawH, decoded.orientation)
            if (fullW <= decoded.bitmap.width * REGION_WORTH) return
            region = RegionSource(uri, decoded.rawW, decoded.rawH, decoded.orientation, decoded.bitmap.width, decoded.bitmap.height)
            image.fullWidth = fullW
        }

        /**
         * The part zoomed into, read from the original as finely as the screen
         * shows it, on the [decoder]; dropped if the picture has moved on meanwhile.
         */
        private fun requestDetail(visible: RectF, viewW: Int, viewH: Int) {
            val source = region ?: return
            val forKey = key ?: return
            val plan = RegionMath.plan(
                RegionMath.Box(visible.left, visible.top, visible.right, visible.bottom),
                source.baseW, source.baseH, source.rawW, source.rawH, source.orientation, viewW, viewH,
            ) ?: return
            // Already over it, as sharp: nothing to read.
            if (plan.sample == detailSample && image.detailRect?.contains(visible) == true) return
            val token = ++regionToken
            val resolver = contentResolver
            runCatching {
                decoder.execute {
                    if (token != regionToken) return@execute
                    val piece = runCatching { source.decode(resolver, plan.raw, plan.sample) }
                        .onFailure { android.util.Log.w(Prefs.TAG, "Could not read a region of $forKey", it) }.getOrNull()
                        ?: return@execute
                    val upright = lifted(Upright.apply(piece, source.orientation))
                    main.post {
                        if (key != forKey || token != regionToken || region !== source) return@post
                        detailSample = plan.sample
                        image.setDetailRegion(upright, RectF(plan.inBase.left, plan.inBase.top, plan.inBase.right, plan.inBase.bottom))
                    }
                }
            }
        }

        /** The badge and the download button kept above the action bar, or the navigation bar without it. */
        fun liftAbove(room: Float) {
            if (fullDownload.translationY != -room) fullDownload.animate().translationY(-room).setDuration(ANIMATION_MS).start()
            if (onCamera.translationY != -room) onCamera.animate().translationY(-room).setDuration(ANIMATION_MS).start()
        }

        fun bind(photo: CameraPhotos.Photo) {
            if (photo.key == stale) {
                stale = null
                key = null
            }
            if (key == photo.key && (full || requested && photo.uri == null)) {
                showFullDownload()
                showVideoDownload()
                return
            }
            releaseRegion()
            if (key != photo.key) image.setImageDrawable(null)
            key = photo.key
            full = false
            requested = false
            if (infoImage !== image && droppingImage !== image) resetPicture(image)
            fullDownload.translationY = -bottomRoom().toFloat()
            onCamera.translationY = fullDownload.translationY
            note.visibility = View.GONE
            progress.visibility = View.VISIBLE
            onCamera.visibility = if (photo.uri == null) View.VISIBLE else View.GONE
            play.visibility = View.GONE
            videoDownloadCard.visibility = View.GONE
            fullDownload.visibility = View.GONE
            if (photo.isVideo) {
                bindVideo(photo)
                return
            }
            val uri = photo.uri
            if (uri != null) {
                show(photo, uri)
                return
            }
            bindRemote(photo)
        }

        /**
         * A photo on the camera shows its tile's preview at once, then the
         * camera's own preview, a raw's the JPEG inside it, sharp enough to judge
         * focus. The original, tens of megabytes or a hundred and more for a raw,
         * comes down only with its button: never on a swipe. Decoded off the main
         * thread, so a swipe does not stutter.
         */
        private fun bindRemote(photo: CameraPhotos.Photo) {
            if (image.drawable == null) thumbs.get(photo.key)?.let(image::setImageBitmap)
            showFullDownload()
            val shown = { bytes: ByteArray?, sharper: Boolean ->
                if (key == photo.key) decodeOff(bytes) { bitmap ->
                    if (key != photo.key) return@decodeOff
                    progress.visibility = View.GONE
                    // An earlier, smaller preview never covers a sharper one already shown.
                    if (bitmap != null && (sharper || image.drawable == null)) {
                        image.setImageBitmap(bitmap)
                    } else if (bitmap == null && image.drawable == null) {
                        note.visibility = View.VISIBLE
                        note.setText(if (CameraPhotos.reachable) R.string.photos_download_failed else R.string.photos_switch_camera_on)
                    }
                }
            }
            // Behind the grid only the tile's light preview: the picture's own is read once the page is shown, see showPage.
            if (binding.pager.visibility != View.VISIBLE) {
                CameraPhotos.thumbnail(this@PhotoViewerActivity, photo, sibling = siblings[photo.key]) { bytes -> shown(bytes, false) }
                return
            }
            requested = true
            CameraPhotos.preview(this@PhotoViewerActivity, photo) { bytes -> shown(bytes, true) }
        }

        /** The original's button: its size, how far it has come down, or gone once it is on the phone. */
        fun showFullDownload() {
            val photo = photos.firstOrNull { it.key == key }?.takeIf { it.uri == null && !it.isVideo }
            if (photo == null || full) {
                fullDownload.visibility = View.GONE
                return
            }
            // Coming down on its own, or as part of an import.
            val moving = CameraPhotos.progress?.takeIf { it.filename == photo.filename }
            val raw = photo.isRaw
            fullDownload.visibility = View.VISIBLE
            fullDownload.text = when {
                moving != null -> getString(
                    if (raw) R.string.photos_raw_downloading else R.string.photos_full_downloading,
                    CameraTransfer.describeWithEta(moving),
                )
                photo.key in fetchingKeys -> getString(if (raw) R.string.photos_raw_waiting else R.string.photos_full_waiting)
                photo.size > 0 -> getString(
                    if (raw) R.string.photos_raw_download_size else R.string.photos_full_download_size,
                    CameraTransfer.megabytes(photo.size.toDouble()),
                )
                else -> getString(if (raw) R.string.photos_raw_download else R.string.photos_full_download)
            }
            fullDownload.setOnClickListener { downloadOne(photo) }
        }

        /** A film shows its preview under a play button, and is brought down only when asked to play, here in the app. */
        private fun bindVideo(photo: CameraPhotos.Photo) {
            full = photo.uri != null
            progress.visibility = View.GONE
            play.setOnClickListener { playVideo(photo) }
            showVideoDownload()
            val uri = photo.uri
            if (uri != null) {
                runCatching {
                    decoder.execute {
                        val bitmap = runCatching { videoFrame(uri, MAX_SIDE) }.getOrNull()
                        image.post { if (key == photo.key && bitmap != null) image.setImageBitmap(bitmap) }
                    }
                }
            } else {
                CameraPhotos.thumbnail(this@PhotoViewerActivity, photo, urgent = true) { bytes ->
                    if (key == photo.key && image.drawable == null) decodeOff(bytes) { bitmap ->
                        if (key == photo.key && image.drawable == null && bitmap != null) image.setImageBitmap(bitmap)
                    }
                }
            }
        }

        /** Live download progress bar, speed/ETA telemetry, and Cancel button for a large camera video. */
        fun showVideoDownload() {
            val photo = photos.firstOrNull { it.key == key }
            if (photo == null || !photo.isVideo) {
                videoDownloadCard.visibility = View.GONE
                return
            }
            val moving = CameraPhotos.progress?.takeIf {
                it.key == photo.key || (it.key.isEmpty() && it.filename == photo.filename)
            }
            val isSingleFetch = fetchingVideo == photo.key || CameraPhotos.isFetching(photo.key)
            val active = photo.uri == null && (isSingleFetch || moving != null)
            if (!active) {
                videoDownloadCard.visibility = View.GONE
                play.visibility = View.VISIBLE
                return
            }
            play.visibility = View.GONE
            progress.visibility = View.GONE
            note.visibility = View.GONE
            videoDownloadCard.visibility = View.VISIBLE
            val canceling = CameraPhotos.isFetchCanceling(photo.key)
            videoDownloadTitle.text = if (canceling) {
                getString(R.string.photos_video_canceling)
            } else {
                photo.filename.ifEmpty { getString(R.string.photos_video_downloading) }
            }
            if (moving != null && moving.totalBytes > 0) {
                indicate(videoDownloadBar, CameraTransfer.percent(moving))
                videoDownloadStats.text = TransferNotificationModel.describeSingleFile(moving)
            } else if (moving != null) {
                indicate(videoDownloadBar, null)
                videoDownloadStats.text = TransferNotificationModel.describeSingleFile(moving)
            } else {
                indicate(videoDownloadBar, null)
                videoDownloadStats.text = if (photo.size > 0) {
                    getString(R.string.photos_video_waiting_size, CameraTransfer.formatBytes(photo.size))
                } else {
                    getString(R.string.photos_video_waiting)
                }
            }
            val canCancel = !canceling && isSingleFetch
            videoDownloadCancel.visibility = if (isSingleFetch) View.VISIBLE else View.GONE
            videoDownloadCancel.isEnabled = canCancel
            videoDownloadCancel.setText(if (canceling) R.string.photos_video_canceling else R.string.photos_video_cancel)
            videoDownloadCancel.setOnClickListener { cancelVideoDownload(photo) }
        }

        private fun cancelVideoDownload(photo: CameraPhotos.Photo) {
            CameraPhotos.cancelFetch(photo.key)
            showVideoDownload()
        }

        private fun playVideo(photo: CameraPhotos.Photo) {
            val uri = photos.firstOrNull { it.key == photo.key }?.uri ?: photo.uri
            if (uri != null) {
                openVideo(uri)
                return
            }
            if (fetchingVideo == photo.key) return
            if (!CameraPhotos.reachable) {
                note.visibility = View.VISIBLE
                note.setText(R.string.photos_switch_camera_on)
                return
            }
            note.visibility = View.GONE
            fetchingVideo = photo.key
            showVideoDownload()
            CameraPhotos.fetch(
                this@PhotoViewerActivity,
                photo,
                onCanceled = {
                    if (fetchingVideo == photo.key) fetchingVideo = null
                    if (isDestroyed) return@fetch
                    showDownloads()
                    snack(getString(R.string.photos_video_canceled), Snackbar.LENGTH_SHORT).show()
                },
            ) { fetched ->
                if (fetchingVideo == photo.key) fetchingVideo = null
                if (isDestroyed) return@fetch
                showDownloads()
                if (fetched != null) {
                    refresh()
                    if (key == photo.key) openVideo(fetched)
                } else if (key == photo.key) {
                    note.visibility = View.VISIBLE
                    note.setText(if (CameraPhotos.reachable) R.string.photos_download_failed else R.string.photos_switch_camera_on)
                }
            }
        }

        private fun show(photo: CameraPhotos.Photo, uri: Uri) {
            val forKey = photo.key
            runCatching {
                decoder.execute {
                    val decoded = decodeFull(uri, MAX_SIDE)
                    image.post {
                        if (key != forKey) return@post
                        progress.visibility = View.GONE
                        if (decoded != null) {
                            full = true
                            onCamera.visibility = View.GONE
                            fullDownload.visibility = View.GONE
                            image.setImageBitmap(lifted(decoded.bitmap))
                            useRegion(photo, uri, decoded)
                        } else {
                            note.visibility = View.VISIBLE
                            note.setText(R.string.photos_download_failed)
                        }
                    }
                }
            }
        }
    }

    /** A preview's bytes decoded on the [decoder], [then] on the main thread; null bytes give null. */
    private fun decodeOff(bytes: ByteArray?, then: (Bitmap?) -> Unit) {
        if (bytes == null) {
            then(null)
            return
        }
        runCatching {
            decoder.execute {
                val bitmap = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                main.post { if (!isDestroyed) then(bitmap) }
            }
        }
    }

    /** Under what an import brought down, over what was there before; [age] 0 for the latest. */
    private class SyncMark(val sync: CameraPhotos.Sync, val age: Int)

    /**
     * Day headers and the pictures under them, newest day first, with a line
     * under the oldest picture of each of the last imports.
     */
    private inner class Tiles : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<Any> = emptyList()
        /** Each day's pictures, by the start of the day. */
        private var days: Map<Long, List<CameraPhotos.Photo>> = emptyMap()

        fun photosOf(day: Long): List<CameraPhotos.Photo> = days[day].orEmpty()

        fun build(photos: List<CameraPhotos.Photo>, syncs: List<CameraPhotos.Sync>) {
            val list = mutableListOf<Any>()
            var day: Long? = null
            var marks = syncs.mapIndexed { age, sync -> SyncMark(sync, age) }.sortedByDescending { it.sync.oldest }
            photos.forEach { photo ->
                // Over the day's header when the mark falls on its first picture, so the day stays whole.
                val start = startOfDay(photo.taken)
                val due = marks.takeWhile { photo.taken < it.sync.oldest }
                marks = marks.drop(due.size)
                if (start != day) {
                    list.addAll(due)
                    day = start
                    list.add(start)
                } else {
                    list.addAll(due)
                }
                list.add(photo)
            }
            rows = list
            days = photos.groupBy { startOfDay(it.taken) }
            notifyDataSetChanged()
        }

        fun isDay(position: Int) = rows.getOrNull(position) is Long

        fun isFullWidth(position: Int) = rows.getOrNull(position) !is CameraPhotos.Photo

        fun photoAt(position: Int) = rows.getOrNull(position) as? CameraPhotos.Photo

        fun positionOf(key: String?): Int? =
            rows.indexOfFirst { (it as? CameraPhotos.Photo)?.key == key }.takeIf { it >= 0 }

        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) = when (rows[position]) {
            is Long -> DAY
            is SyncMark -> SYNC
            else -> TILE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                DAY -> DayHeader(inflater.inflate(R.layout.item_day, parent, false))
                SYNC -> object : RecyclerView.ViewHolder(SyncLineView(parent.context)) {}
                else -> Tile(inflater.inflate(R.layout.item_tile, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            val row = rows[position]
            if (payloads.contains(SELECTION) && holder is Tile && row is CameraPhotos.Photo) {
                holder.showSelection(row)
            } else if (payloads.contains(SELECTION) && holder is DayHeader && row is Long) {
                holder.showSelection(row)
            } else {
                onBindViewHolder(holder, position)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Long -> (holder as DayHeader).bind(row)
                is SyncMark -> (holder.itemView as SyncLineView).show(syncLabel(row.sync.at), row.age)
                is CameraPhotos.Photo -> (holder as Tile).bind(row, position)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            (holder as? Tile)?.recycled()
        }
    }

    /** A day's date, and a button selecting all of that day or letting it go. */
    private inner class DayHeader(view: View) : RecyclerView.ViewHolder(view) {
        private val label: TextView = view.findViewById(R.id.day)
        private val select: TextView = view.findViewById(R.id.daySelect)

        fun bind(day: Long) {
            label.text = dayLabel(day)
            select.setOnClickListener { toggleDay(day) }
            showSelection(day)
        }

        fun showSelection(day: Long) {
            val keys = tiles.photosOf(day).map { it.key }
            val all = selecting && keys.isNotEmpty() && selected.containsAll(keys)
            select.setText(if (all) R.string.photos_day_deselect else R.string.photos_day_select)
            select.isEnabled = !downloadingSelection
            select.alpha = if (downloadingSelection) DISABLED_ALPHA else 1f
        }
    }

    private inner class Tile(view: View) : RecyclerView.ViewHolder(view) {
        private val image: ImageView = view.findViewById(R.id.tile)
        private val onCamera: View = view.findViewById(R.id.onCamera)
        private val video: View = view.findViewById(R.id.video)
        private val raw: View = view.findViewById(R.id.raw)
        private val slotBadge: TextView = view.findViewById(R.id.slotBadge)
        private val check: View = view.findViewById(R.id.check)
        private val dim: View = view.findViewById(R.id.dim)
        private var key: String? = null
        private var cancelThumb: (() -> Unit)? = null

        fun recycled() {
            cancelThumb?.invoke()
            cancelThumb = null
            key = null
        }

        fun showSelection(photo: CameraPhotos.Photo) {
            val chosen = photo.key in selected
            check.visibility = if (chosen) View.VISIBLE else View.GONE
            dim.visibility = if (chosen) View.VISIBLE else View.GONE
        }

        fun bind(photo: CameraPhotos.Photo, rank: Int) {
            cancelThumb?.invoke()
            cancelThumb = null
            key = photo.key
            onCamera.visibility = if (photo.uri == null) View.VISIBLE else View.GONE
            video.visibility = if (photo.isVideo) View.VISIBLE else View.GONE
            raw.visibility = if (photo.isRaw) View.VISIBLE else View.GONE
            val showSlot = offeredSlots.size >= 2 && photo.slot in 1..2
            slotBadge.visibility = if (showSlot) View.VISIBLE else View.GONE
            if (showSlot) slotBadge.text = getString(R.string.photos_slot_badge, photo.slot)
            showSelection(photo)
            itemView.setOnClickListener { if (selecting) toggle(photo) else showPage(photo) }
            itemView.setOnLongClickListener {
                if (selecting) toggle(photo) else startSelection(photo)
                @Suppress("DEPRECATION") if (selecting) startDrag(adapterPosition, photo)
                true
            }
            val uri = photo.uri
            // The gallery's small copy would be blown up on a big tile: those get the photo itself, scaled down.
            val large = uri != null && gridLayout.spanCount <= LARGE_TILES
            val cacheKey = if (large) photo.key + LARGE_SUFFIX else photo.key
            val cached = thumbs.get(cacheKey)
            image.setImageBitmap(cached ?: thumbs.get(photo.key))
            if (cached != null) return
            if (uri != null) {
                // Before the grid is laid out its width is 0; a decoder asked for nothing would never stop halving.
                val side = (binding.grid.width / gridLayout.spanCount).coerceAtLeast(THUMB_SIDE)
                runCatching {
                    decoder.execute {
                        val bitmap = runCatching {
                            when {
                                photo.isVideo -> videoFrame(uri, if (large) side else THUMB_SIDE)
                                // The gallery may have no small copy of a raw: cut from its JPEG once and kept.
                                large || photo.isRaw -> largeTile(uri, side)
                                else -> thumbnail(uri)
                            }
                        }.getOrNull()
                        image.post { if (bitmap != null) deliver(cacheKey, bitmap, photo.key) }
                    }
                }
            } else {
                // A raw's tile from the JPEG of the same shot where there is one: a small read, not megabytes.
                cancelThumb = CameraPhotos.thumbnail(
                    this@PhotoViewerActivity,
                    photo,
                    sibling = siblings[photo.key],
                    batch = previewBatch,
                    rank = rank,
                ) { bytes ->
                    if (key != photo.key) return@thumbnail
                    decodeOff(bytes) { bitmap -> bitmap?.let { deliver(photo.key, it) } }
                }
            }
        }

        private fun deliver(cacheKey: String, bitmap: Bitmap, forKey: String = cacheKey) {
            thumbs.put(cacheKey, bitmap)
            if (key == forKey) image.setImageBitmap(bitmap)
        }
    }

    /** A frame of a film on the phone, as the gallery shows it; the decoder cannot read films. */
    private fun videoFrame(uri: Uri, side: Int): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) contentResolver.loadThumbnail(uri, Size(side, side), null) else null

    private fun openVideo(uri: Uri) = startActivity(VideoPlayerActivity.intent(this, uri))

    /**
     * A big tile's picture, cut down from the photo once and kept on disk:
     * decoding every whole photo again makes the grid slow to show.
     */
    private fun largeTile(uri: Uri, side: Int): Bitmap? {
        val file = tileFile(uri)
        if (file.exists()) {
            BitmapFactory.decodeFile(file.path)?.takeIf { minOf(it.width, it.height) >= side }?.let {
                PhotoCacheManager.touch(file)
                return it
            }
        }
        val bitmap = decode(uri, side * LARGE_DECODE) ?: return null
        val saved = runCatching {
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, TILE_QUALITY, it) }
        }.isSuccess
        if (saved) PhotoCacheManager.scheduleLruTrim(this)
        return bitmap
    }

    private fun tileFile(uri: Uri) = java.io.File(java.io.File(cacheDir, TILES_DIR).apply { mkdirs() }, "${uri.toString().hashCode()}.jpg")

    /** The gallery's own small copy, quick to load for a grid of them. */
    private fun thumbnail(uri: Uri): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentResolver.loadThumbnail(uri, Size(THUMB_SIDE, THUMB_SIDE), null)
        } else {
            decode(uri, THUMB_SIDE)
        }

    private fun startOfDay(time: Long): Long = Calendar.getInstance().apply {
        timeInMillis = time
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun syncLabel(at: Long): String {
        val today = startOfDay(at) == startOfDay(System.currentTimeMillis())
        val flags = DateUtils.FORMAT_SHOW_TIME or (if (today) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
        return getString(R.string.photos_synced, DateUtils.formatDateTime(this, at, flags))
    }

    private fun dayLabel(day: Long): String =
        DateUtils.formatDateTime(this, day, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_YEAR)

    /**
     * Large enough to zoom into, small enough to draw: a 40 MP original would
     * take 160 MB, past what a canvas accepts.
     */
    private fun decode(uri: Uri, longest: Int): Bitmap? = decodeFull(uri, longest)?.bitmap

    /** A picture set upright, and the file's own size and EXIF orientation it was read from. */
    private class Decoded(val bitmap: Bitmap, val rawW: Int, val rawH: Int, val orientation: Int)

    private fun decodeFull(uri: Uri, longest: Int): Decoded? = runCatching {
        // A RAF shows the JPEG inside it: the decoder reads no raw, and the raw is a hundred megabytes.
        val raf = CameraPhotos.rafJpeg(this, uri)
        val open = { raf?.inputStream() ?: contentResolver.openInputStream(uri) }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > longest) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = open()?.use { BitmapFactory.decodeStream(it, null, options) } ?: return@runCatching null
        // The camera stores the orientation in EXIF; the pixels are always as the sensor lay.
        val orientation = Upright.orientation(open)
        Decoded(Upright.apply(bitmap, orientation), bounds.outWidth, bounds.outHeight, orientation)
    }.getOrNull()

    /**
     * The camera's JPEGs carry no HDR of their own. An even gain map over the
     * whole picture lets the screen light it brighter, as far as its headroom
     * allows at the moment; a screen without any shows it as it is.
     */
    private fun lifted(bitmap: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT < 34) return bitmap
        val gain = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        bitmap.gainmap = android.graphics.Gainmap(gain).apply {
            setRatioMax(LIFT, LIFT, LIFT)
            displayRatioForFullHdr = LIFT
        }
        return bitmap
    }

    /**
     * The original of a large JPEG, opened once for the page showing it and
     * read a piece at a time on the decoder; closed when the page lets it go,
     * though only once a piece being read is done.
     */
    private class RegionSource(
        val uri: Uri,
        val rawW: Int,
        val rawH: Int,
        val orientation: Int,
        val baseW: Int,
        val baseH: Int,
    ) {
        private val lock = Any()
        private var decoder: BitmapRegionDecoder? = null
        private var descriptor: android.os.ParcelFileDescriptor? = null
        private var readers = 0
        private var closed = false

        fun decode(resolver: android.content.ContentResolver, raw: RegionMath.IntBox, sample: Int): Bitmap? {
            synchronized(lock) {
                if (closed) return null
                readers++
            }
            try {
                val opened = synchronized(lock) { decoder } ?: open(resolver) ?: return null
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                return opened.decodeRegion(android.graphics.Rect(raw.left, raw.top, raw.right, raw.bottom), options)
            } finally {
                synchronized(lock) {
                    readers--
                    if (closed && readers == 0) release()
                }
            }
        }

        fun close() = synchronized(lock) {
            closed = true
            if (readers == 0) release()
        }

        /** Opened outside the lock: indexing a 50 MB JPEG is not for the main thread to wait on. */
        private fun open(resolver: android.content.ContentResolver): BitmapRegionDecoder? {
            val file = resolver.openFileDescriptor(uri, "r") ?: return null
            val opened = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(file)
                } else {
                    java.io.FileInputStream(file.fileDescriptor).let {
                        @Suppress("DEPRECATION") BitmapRegionDecoder.newInstance(it, false)
                    }
                }
            }.getOrNull()
            synchronized(lock) {
                if (opened == null || decoder != null || closed) {
                    opened?.recycle()
                    file.close()
                    return decoder
                }
                decoder = opened
                descriptor = file
                return opened
            }
        }

        private fun release() {
            decoder?.recycle()
            decoder = null
            runCatching { descriptor?.close() }
            descriptor = null
        }
    }

    companion object {
        /** Opened onto the tiles rather than the newest picture. */
        const val EXTRA_GRID = "grid"
        /** Opened as the app's first screen, see [Prefs.openGalleryFirst]: Back from the tiles leaves the app. */
        const val EXTRA_HOME = "home"
        private const val HIDING = "hiding"
        private const val NEWEST_GLIDE_ROWS = 30
        const val EXTRA_SYNC = "sync"

        private const val MAX_SIDE = 4096
        /** An original this much wider than its bitmap is worth reading piece by piece when zoomed in. */
        private const val REGION_WORTH = 1.25f
        /** The histogram's copy of the picture, long side. */
        private const val HISTOGRAM_SIDE = 400
        /** RAFs to bring down past this are asked about even without JPEGs beside them. */
        private const val RAW_ASK_BYTES = 100_000_000L
        private val CHOICE_DETAIL = android.graphics.Color.rgb(0x9E, 0x9E, 0x9E)
        /** How much brighter than plain white a photo may be lit. */
        private const val LIFT = 1.8f
        private const val LINK_CHECK_MS = 3_000L
        private val LINK_ACCENT = android.graphics.Color.rgb(0xFF, 0xC1, 0x07)
        private const val THUMB_SIDE = 384
        private const val THUMB_CACHE_KB = 96 * 1024
        /** Up to this many columns a tile is big enough to show the gallery's copy blurred. */
        private const val LARGE_TILES = 3
        private const val LARGE_SUFFIX = "#large"
        private const val TILES_DIR = PhotoCacheManager.LOCAL_TILES_DIR
        private const val TILE_QUALITY = 85
        /**
         * The longest side asked of the decoder, in tiles: halved by powers of
         * two it comes out between 1.5 and 3, so the short side of a 3:2 photo
         * still fills a square tile.
         */
        private const val LARGE_DECODE = 3
        /** Columns of the grid, from the largest tiles to the smallest. */
        private val TILE_SIZES = listOf(2, 3, 4, 6)
        /** Columns the grid opens with from a picture in landscape. */
        private const val LANDSCAPE_TILES = 4
        private const val TILES = 3
        /** How far the fingers must close or open to change the tile size. */
        private const val PINCH_SMALLER = 0.65f
        private const val PINCH_LARGER = 1.55f
        private const val ANIMATION_MS = 220L
        /** The header over the tiles before it is laid out: its row of buttons. */
        private const val HEADER_DP = 56
        /** The dashboard's room above and below its cards. */
        private const val EMPTY_GAP_DP = 16
        private const val DISABLED_ALPHA = 0.38f
        private val PILL_ON = android.graphics.Color.argb(0xF2, 0xFF, 0xFF, 0xFF)
        private val PILL_OFF = android.graphics.Color.argb(0x99, 0x00, 0x00, 0x00)
        private const val SELECTION = "selection"
        private const val UP = -1
        private const val DOWN = 1
        /** How far down, as part of the screen, the finger goes before the picture drops into the trash. */
        private const val TRASH_SNAP = 0.3f
        /** How far the picture itself goes at most, as part of the finger's way: the pull back. */
        private const val TRASH_TRAVEL = 0.5f
        private const val TRASH_SHRINK = 0.15f
        private const val TRASH_GONE = 0.05f
        private const val TRASH_LEAVE = 0.9f
        private const val TRASH_OVER_ALPHA = 0.7f
        private const val TRASH_TARGET_SMALL = 0.6f
        private const val TRASH_TARGET_BUMP = 1.2f
        private const val TRASH_DROP_MS = 200L
        private val TRASH_RED = android.graphics.Color.rgb(0xD9, 0x30, 0x25)
        private val LINK_BLUE = android.graphics.Color.rgb(0x8A, 0xB4, 0xF8)
        /** How far up, as part of the screen, brings the details all the way. */
        private const val INFO_DISTANCE = 0.4f
        private const val INFO_OPEN_AT = 0.3f
        private const val INFO_FLING = 1500f
        private const val INFO_ANIMATION_MS = 300L
        private const val INFO_MINI_DP = 120
        private const val DAY = 0
        private const val TILE = 1
        private const val SYNC = 2
    }
}
