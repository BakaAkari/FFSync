package pl.mwgo.ffsync

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Lightweight asynchronous Fujifilm Film Simulation indexer with persistent disk cache.
 *
 * Reads only the EXIF/MakerNote header via [FujifilmExif.read] (a few KB, never decoding
 * image pixels) from:
 * - Local imported photos via [ContentResolver.openInputStream]
 * - Raw camera preview bytes fetched during browsing/prefetching via [recordFromBytes]
 *
 * Results are cached in memory and persisted to `film_simulations.json` so subsequent
 * gallery opens show Film Simulation filter options immediately with zero I/O wait.
 */
object FilmSimulationIndex {

    private const val CACHE_FILE = "film_simulations.json"
    private const val MAX_PERSISTED_ENTRIES = 6_000
    private const val NOTIFY_THROTTLE_MS = 350L

    private val main = Handler(Looper.getMainLooper())
    private val scanner = Executors.newSingleThreadExecutor {
        Thread(it, "film-sim-index").apply { priority = Thread.MIN_PRIORITY }
    }

    /** Known non-blank film simulation per photo key. */
    private val known = ConcurrentHashMap<String, String>()
    /** Keys whose full local file has already been scanned (even if it had no MakerNote). */
    private val localScanned = ConcurrentHashMap.newKeySet<String>()
    /** Keys whose preview cache has already been checked while unimported. */
    private val previewScanned = ConcurrentHashMap.newKeySet<String>()
    /** Keys currently queued on [scanner] to avoid redundant work on rapid refreshes. */
    private val pending = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var loaded = false
    @Volatile private var dirty = false
    @Volatile private var lastNotifyMs = 0L

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val file = File(context.applicationContext.filesDir, CACHE_FILE)
            runCatching {
                if (file.exists()) {
                    val json = JSONObject(file.readText())
                    json.keys().forEach { key ->
                        val value = json.optString(key).trim()
                        if (value.isNotEmpty()) known[key] = value
                    }
                }
            }.onFailure { Log.w(Prefs.TAG, "Could not load film simulation cache", it) }
            loaded = true
        }
    }

    private fun persistIfDirty(context: Context) {
        if (!dirty) return
        dirty = false
        val app = context.applicationContext
        runCatching {
            val json = JSONObject()
            var count = 0
            for ((k, v) in known) {
                if (v.isNotEmpty()) {
                    json.put(k, v)
                    if (++count >= MAX_PERSISTED_ENTRIES) break
                }
            }
            val target = File(app.filesDir, CACHE_FILE)
            val tmp = File(app.filesDir, "$CACHE_FILE.tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString())
                tmp.delete()
            }
        }.onFailure { Log.w(Prefs.TAG, "Could not save film simulation cache", it) }
    }

    /** Current immutable snapshot of known key -> filmSimulation mappings. */
    fun snapshot(context: Context): Map<String, String> {
        ensureLoaded(context)
        return HashMap(known)
    }

    fun filmOf(context: Context, key: String): String? {
        ensureLoaded(context)
        return known[key]
    }

    /**
     * Records a film simulation already parsed elsewhere (e.g. [PhotoDetails] or raw preview bytes).
     * Returns true if this added or changed a known entry.
     */
    fun record(context: Context, key: String, filmSimulation: String?): Boolean {
        val clean = filmSimulation?.trim().orEmpty()
        if (clean.isEmpty()) return false
        ensureLoaded(context)
        val prev = known.put(key, clean)
        if (prev == clean) return false
        dirty = true
        val app = context.applicationContext
        scanner.execute { persistIfDirty(app) }
        return true
    }

    /**
     * Inspects raw JPEG/RAF header bytes off the camera (before bitmap recompression)
     * and records its film simulation if a Fujifilm MakerNote is present.
     */
    fun recordFromBytes(context: Context, key: String, bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.size < 32) return false
        if (known.containsKey(key)) return false
        val info = runCatching { FujifilmExif.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return false
        return record(context, key, info.filmSimulation)
    }

    /**
     * Queues background EXIF header scanning for any non-video photos in [photos]
     * not yet indexed, invoking [onUpdated] on the main thread (throttled + once at end)
     * whenever new film simulation tags are discovered.
     */
    fun indexAsync(
        context: Context,
        photos: List<CameraPhotos.Photo>,
        onUpdated: () -> Unit,
    ) {
        val app = context.applicationContext
        ensureLoaded(app)
        val work = photos.filter { photo ->
            if (photo.isVideo) return@filter false
            if (known.containsKey(photo.key)) return@filter false
            if (photo.uri != null) {
                photo.key !in localScanned && pending.add(photo.key)
            } else {
                photo.key !in previewScanned && CameraPhotos.hasCachedPreview(app, photo.key) && pending.add(photo.key)
            }
        }
        if (work.isEmpty()) return
        scanner.execute {
            var discoveredAny = false
            for (photo in work) {
                try {
                    if (known.containsKey(photo.key)) continue
                    val film = if (photo.uri != null) {
                        localScanned.add(photo.key)
                        runCatching {
                            app.contentResolver.openInputStream(photo.uri)?.use(FujifilmExif::read)?.filmSimulation
                        }.getOrNull()
                    } else {
                        previewScanned.add(photo.key)
                        CameraPhotos.cachedPreviewFile(app, photo.key)?.takeIf { it.exists() }?.let { file ->
                            runCatching { file.inputStream().use(FujifilmExif::read)?.filmSimulation }.getOrNull()
                        }
                    }
                    val clean = film?.trim().orEmpty()
                    if (clean.isNotEmpty()) {
                        known[photo.key] = clean
                        dirty = true
                        discoveredAny = true
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastNotifyMs >= NOTIFY_THROTTLE_MS) {
                            lastNotifyMs = now
                            main.post(onUpdated)
                        }
                    }
                } finally {
                    pending.remove(photo.key)
                }
            }
            persistIfDirty(app)
            if (discoveredAny) {
                lastNotifyMs = SystemClock.elapsedRealtime()
                main.post(onUpdated)
            }
        }
    }

    /** Clears in-memory state for a newly overwritten photo so its EXIF can be re-read. */
    fun invalidate(key: String) {
        known.remove(key)
        localScanned.remove(key)
        previewScanned.remove(key)
        dirty = true
    }

    /** Removes cached film simulation entries for photos no longer on any card or in local history. */
    fun prune(context: Context, liveKeys: Set<String>) {
        val app = context.applicationContext
        ensureLoaded(app)
        var removed = false
        val iter = known.keys.iterator()
        while (iter.hasNext()) {
            val k = iter.next()
            if (k !in liveKeys) {
                iter.remove()
                localScanned.remove(k)
                previewScanned.remove(k)
                removed = true
            }
        }
        if (removed) {
            dirty = true
            scanner.execute { persistIfDirty(app) }
        }
    }
}
