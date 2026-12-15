package pl.mwgo.ffsync

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Disk cache lifecycle & governance manager for Fuji Link's image caches:
 * - Enforces a 256 MB LRU cap across `camera-previews/`, `camera-fast-tiles/`, and `tiles/`
 * - Automatically removes legacy `camera-thumbs/`
 * - Prunes orphaned camera previews once photos are deleted from SD cards, cards are formatted,
 *   or originals have been imported to the phone's gallery
 * - Provides accurate cache size stats and one-tap safe clearing for Settings (never touching MediaStore)
 */
object PhotoCacheManager {

    const val PREVIEWS_DIR = "camera-previews"
    const val FAST_TILES_DIR = "camera-fast-tiles"
    const val LOCAL_TILES_DIR = "tiles"
    const val LEGACY_PREVIEWS_DIR = "camera-thumbs"
    const val PARTS_DIR = "camera-partials"
    const val SHARE_DIR = ShareExport.DIR

    private const val LRU_TRIM_MIN_INTERVAL_MS = 25_000L

    private val worker = Executors.newSingleThreadExecutor {
        Thread(it, "photo-cache-maint").apply { priority = Thread.MIN_PRIORITY }
    }

    @Volatile private var lastTrimElapsedMs = 0L

    /** Incremented on manual cache clear so open galleries drop their in-memory bitmap LRU. */
    val clearGeneration = AtomicInteger(0)

    data class Stats(
        val totalBytes: Long,
        val fileCount: Int,
        val previewBytes: Long,
        val tileBytes: Long,
        val partialBytes: Long,
        val shareBytes: Long,
    )

    /** Updates a cache file's mtime for LRU ordering if it hasn't been touched recently. */
    fun touch(file: File) {
        val now = System.currentTimeMillis()
        if (PhotoCachePolicy.shouldTouch(file.lastModified(), now)) {
            runCatching { file.setLastModified(now) }
        }
    }

    /** Immediately drops camera-side preview/fast-tile caches for [key] once its full copy is imported locally. */
    fun evictCameraPreview(context: Context, key: String) {
        val app = context.applicationContext
        val name = "${key.hashCode()}.jpg"
        worker.execute {
            runCatching { File(File(app.cacheDir, PREVIEWS_DIR), name).delete() }
            runCatching { File(File(app.cacheDir, FAST_TILES_DIR), name).delete() }
        }
    }

    /** Immediately drops a local large-grid tile cache for a deleted/missing MediaStore URI. */
    fun evictLocalTile(context: Context, uriString: String) {
        val app = context.applicationContext
        val name = "${uriString.hashCode()}.jpg"
        worker.execute {
            runCatching { File(File(app.cacheDir, LOCAL_TILES_DIR), name).delete() }
        }
    }

    /** Throttled background LRU trim to keep total image cache under 256 MB. */
    fun scheduleLruTrim(context: Context, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && lastTrimElapsedMs != 0L && now - lastTrimElapsedMs < LRU_TRIM_MIN_INTERVAL_MS) return
        lastTrimElapsedMs = now
        val app = context.applicationContext
        worker.execute { trimLruNow(app) }
    }

    /**
     * Background orphan cleanup after camera listing/backfill or ghost-entry pruning:
     * - Keeps camera previews & fast-tiles ONLY for unimported camera keys across remembered/live cards.
     * - Keeps local large-grid tiles ONLY for valid imported MediaStore URIs.
     * - Purges legacy `camera-thumbs/`.
     * - Prunes stale entries in [FilmSimulationIndex] and enforces the 256 MB LRU cap.
     */
    fun pruneOrphans(
        context: Context,
        unimportedCameraKeys: Set<String>,
        validLocalUris: Set<String>,
        allLiveKeys: Set<String>,
    ) {
        val app = context.applicationContext
        worker.execute {
            runCatching {
                var removed = 0
                var freedBytes = 0L

                // 1. Delete legacy camera-thumbs directory completely.
                val legacyDir = File(app.cacheDir, LEGACY_PREVIEWS_DIR)
                if (legacyDir.exists()) {
                    legacyDir.listFiles()?.forEach { f ->
                        freedBytes += f.length()
                        if (f.delete()) removed++
                    }
                    legacyDir.delete()
                }

                // 2. Prune orphaned camera previews & fast tiles (deleted from card, formatted, or already imported).
                val validCameraNames = unimportedCameraKeys.mapTo(HashSet()) { "${it.hashCode()}.jpg" }
                for (dirName in listOf(PREVIEWS_DIR, FAST_TILES_DIR)) {
                    val dir = File(app.cacheDir, dirName)
                    val files = dir.listFiles() ?: continue
                    val byName = files.associateBy { it.name }
                    val orphans = PhotoCachePolicy.selectOrphans(byName.keys, validCameraNames)
                    for (name in orphans) {
                        val file = byName[name] ?: continue
                        val len = file.length()
                        if (file.delete()) {
                            removed++
                            freedBytes += len
                        }
                    }
                }

                // 3. Prune orphaned local large-grid tiles for deleted phone photos.
                val validLocalNames = validLocalUris.mapTo(HashSet()) { "${it.hashCode()}.jpg" }
                val localDir = File(app.cacheDir, LOCAL_TILES_DIR)
                localDir.listFiles()?.let { files ->
                    val byName = files.associateBy { it.name }
                    val orphans = PhotoCachePolicy.selectOrphans(byName.keys, validLocalNames)
                    for (name in orphans) {
                        val file = byName[name] ?: continue
                        val len = file.length()
                        if (file.delete()) {
                            removed++
                            freedBytes += len
                        }
                    }
                }

                // 4. Prune film simulation index for removed photos.
                FilmSimulationIndex.prune(app, allLiveKeys)

                if (removed > 0) {
                    Diagnostics.note("Cache orphan cleanup removed $removed file(s), freed ${CameraTransfer.formatBytes(freedBytes)}")
                }

                // 5. Enforce 256 MB LRU cap across remaining image caches.
                trimLruNow(app)
            }.onFailure {
                Log.w(Prefs.TAG, "Cache orphan cleanup failed", it)
            }
        }
    }

    /** Computes current disk footprint across all managed image/transfer caches. Must be called off the main thread. */
    fun measure(context: Context): Stats {
        val cacheDir = context.applicationContext.cacheDir
        val (previewBytes, previewCount) = dirSize(File(cacheDir, PREVIEWS_DIR))
        val (fastTileBytes, fastTileCount) = dirSize(File(cacheDir, FAST_TILES_DIR))
        val (localTileBytes, localTileCount) = dirSize(File(cacheDir, LOCAL_TILES_DIR))
        val (legacyBytes, legacyCount) = dirSize(File(cacheDir, LEGACY_PREVIEWS_DIR))
        val (partialBytes, partialCount) = dirSize(File(cacheDir, PARTS_DIR))
        val (shareBytes, shareCount) = dirSize(File(cacheDir, SHARE_DIR))
        return Stats(
            totalBytes = previewBytes + fastTileBytes + localTileBytes + legacyBytes + partialBytes + shareBytes,
            fileCount = previewCount + fastTileCount + localTileCount + legacyCount + partialCount + shareCount,
            previewBytes = previewBytes + legacyBytes,
            tileBytes = fastTileBytes + localTileBytes,
            partialBytes = partialBytes,
            shareBytes = shareBytes,
        )
    }

    /**
     * Safely clears all managed image & share caches (and partial transfers when idle).
     * Never touches MediaStore / system gallery originals or import history.
     * Returns the number of bytes freed.
     */
    fun clearAll(context: Context, clearPartials: Boolean = !CameraPhotos.hasActiveTransfer): Long {
        val cacheDir = context.applicationContext.cacheDir
        var freed = 0L
        val dirs = mutableListOf(PREVIEWS_DIR, FAST_TILES_DIR, LOCAL_TILES_DIR, LEGACY_PREVIEWS_DIR, SHARE_DIR)
        if (clearPartials) dirs += PARTS_DIR
        for (name in dirs) {
            val dir = File(cacheDir, name)
            dir.listFiles()?.forEach { file ->
                val len = file.length()
                if (file.delete()) freed += len
            }
            if (name == LEGACY_PREVIEWS_DIR) dir.delete()
        }
        clearGeneration.incrementAndGet()
        Diagnostics.note("User cleared image cache: freed ${CameraTransfer.formatBytes(freed)}")
        return freed
    }

    private fun trimLruNow(app: Context) {
        runCatching {
            val legacyDir = File(app.cacheDir, LEGACY_PREVIEWS_DIR)
            if (legacyDir.exists()) {
                legacyDir.listFiles()?.forEach { it.delete() }
                legacyDir.delete()
            }
            val filesById = HashMap<String, File>()
            val entries = mutableListOf<PhotoCachePolicy.Entry>()
            for (dirName in listOf(PREVIEWS_DIR, FAST_TILES_DIR, LOCAL_TILES_DIR)) {
                val dir = File(app.cacheDir, dirName)
                dir.listFiles()?.forEach { file ->
                    if (!file.isFile || !file.name.endsWith(".jpg", ignoreCase = true)) return@forEach
                    val id = "$dirName/${file.name}"
                    filesById[id] = file
                    entries += PhotoCachePolicy.Entry(id, file.length(), file.lastModified())
                }
            }
            val victims = PhotoCachePolicy.selectForLruEviction(entries)
            if (victims.isEmpty()) return
            var freed = 0L
            var removed = 0
            for (id in victims) {
                val file = filesById[id] ?: continue
                val len = file.length()
                if (file.delete()) {
                    freed += len
                    removed++
                }
            }
            if (removed > 0) {
                Diagnostics.note("LRU cache trim evicted $removed file(s), freed ${CameraTransfer.formatBytes(freed)}")
            }
        }.onFailure {
            Log.w(Prefs.TAG, "LRU cache trim failed", it)
        }
    }

    private fun dirSize(dir: File): Pair<Long, Int> {
        val files = dir.listFiles() ?: return 0L to 0
        var bytes = 0L
        var count = 0
        for (f in files) {
            if (f.isFile) {
                bytes += f.length()
                count++
            }
        }
        return bytes to count
    }
}
