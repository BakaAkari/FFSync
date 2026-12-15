package pl.mwgo.ffsync

/**
 * Pure-Kotlin cache governance rules:
 * - Total image cache cap (256 MB) with hysteresis target (216 MB) LRU eviction
 * - Orphan detection for deleted/formatted SD card previews & local tile caches
 * - Per-camera offline listing isolation
 * - Ghost photo reconciliation when a previously imported local file is deleted outside the app
 */
object PhotoCachePolicy {

    /** Maximum total disk footprint across camera-previews, camera-fast-tiles, and tiles. */
    const val MAX_IMAGE_CACHE_BYTES: Long = 256L * 1024L * 1024L

    /** Trim down to 216 MB once the 256 MB cap is breached to avoid trimming on every single write. */
    const val TRIM_TARGET_BYTES: Long = 216L * 1024L * 1024L

    /** Minimum age before touching a cache file's mtime on read hit (reduces flash write amplification). */
    const val TOUCH_INTERVAL_MS: Long = 10L * 60_000L

    /** Maximum age of an unused local MediaStore check before re-verifying ghost entries. */
    const val GHOST_VERIFY_INTERVAL_MS: Long = 15_000L

    data class Entry(
        val id: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
    )

    enum class MissingLocalAction {
        /** Photo is still on the camera's SD card: drop broken local URI and mark skipped so auto-import won't re-fetch it. */
        MARK_SKIPPED,
        /** Photo is no longer on the camera either (e.g. archived to NAS & SD card formatted): remove completely. */
        REMOVE_HISTORY,
    }

    /**
     * Selects the oldest [Entry.id]s to delete when total size exceeds [maxBytes],
     * stopping once remaining bytes are at or below [targetBytes].
     */
    fun selectForLruEviction(
        entries: List<Entry>,
        maxBytes: Long = MAX_IMAGE_CACHE_BYTES,
        targetBytes: Long = TRIM_TARGET_BYTES,
    ): List<String> {
        val safeMax = maxBytes.coerceAtLeast(0L)
        val safeTarget = targetBytes.coerceIn(0L, safeMax)
        var total = entries.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        if (total <= safeMax) return emptyList()
        val victims = mutableListOf<String>()
        for (entry in entries.sortedWith(compareBy<Entry> { it.lastModifiedMs }.thenBy { it.id })) {
            if (total <= safeTarget) break
            victims += entry.id
            total -= entry.sizeBytes.coerceAtLeast(0L)
        }
        return victims
    }

    /**
     * Returns cached `.jpg` filenames that are no longer referenced by [validBasenames].
     * Leaves in-flight `.tmp` files untouched so concurrent atomic writes are never interrupted.
     */
    fun selectOrphans(
        fileNames: Collection<String>,
        validBasenames: Set<String>,
    ): List<String> = fileNames.filter { name ->
        name.endsWith(".jpg", ignoreCase = true) && name !in validBasenames
    }

    fun shouldTouch(
        lastModifiedMs: Long,
        nowMs: Long,
        intervalMs: Long = TOUCH_INTERVAL_MS,
    ): Boolean = nowMs - lastModifiedMs >= intervalMs

    /** Per-camera offline listing file name so switching cameras never mixes offline SD card lists. */
    fun listingFileName(cameraAddress: String): String {
        val clean = cameraAddress.trim().uppercase().replace(Regex("[^A-Z0-9]"), "")
        return if (clean.isEmpty()) "camera-listing.json" else "camera-listing-$clean.json"
    }

    /**
     * True when [key] belongs to [cameraAddress], or is an address-less local edit (`edit|...`),
     * or when no camera address is configured yet.
     */
    fun keyBelongsToCamera(key: String, cameraAddress: String): Boolean {
        if (cameraAddress.isBlank()) return true
        if (key.startsWith("edit|")) return true
        val sep = key.indexOf('|')
        if (sep <= 0) return true
        return key.substring(0, sep).equals(cameraAddress.trim(), ignoreCase = true)
    }

    /** What to do with a History entry whose MediaStore URI no longer exists on the phone. */
    fun reconcileMissingLocal(stillOnCard: Boolean): MissingLocalAction =
        if (stillOnCard) MissingLocalAction.MARK_SKIPPED else MissingLocalAction.REMOVE_HISTORY

    /** Extracts the numeric MediaStore row ID from a content URI's last path segment, or null. */
    fun mediaStoreIdFromUri(uriString: String): Long? {
        val slash = uriString.lastIndexOf('/')
        if (slash < 0 || slash == uriString.lastIndex) return null
        return uriString.substring(slash + 1).toLongOrNull()
    }

    /** Extracts the base MediaStore collection URI string (everything before `/<id>`), or null. */
    fun collectionUriFromItem(uriString: String): String? {
        val slash = uriString.lastIndexOf('/')
        if (slash <= 0 || slash == uriString.lastIndex) return null
        if (uriString.substring(slash + 1).toLongOrNull() == null) return null
        return uriString.substring(0, slash)
    }
}
