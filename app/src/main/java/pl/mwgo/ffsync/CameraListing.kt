package pl.mwgo.ffsync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What the camera told of each picture at the last look. Asking it about every
 * picture takes a minute or more on a full card, so the next look asks only
 * about the pictures it has not told of yet, once a few it has told of still
 * answer the same: a card deleted from or swapped in the camera does not.
 */
internal object CameraListing {

    /** Newest unread pictures read synchronously before the grid opens. */
    const val INITIAL_LIST_BATCH = 24
    /** Older unread pictures queried per background backfill chunk (below PREVIEW and IMPORT). */
    const val BACKFILL_CHUNK = 12

    /** The first, middle and last of the pictures known before that the camera still lists. */
    fun probes(handles: List<Int>, known: Map<Int, FujiPtp.ObjectInfo>): List<Int> {
        val listed = handles.filter { it in known }
        if (listed.isEmpty()) return emptyList()
        return listOf(listed.first(), listed[listed.size / 2], listed.last()).distinct()
    }

    fun trusted(checked: Map<Int, FujiPtp.ObjectInfo?>, known: Map<Int, FujiPtp.ObjectInfo>): Boolean =
        checked.isNotEmpty() && checked.all { (handle, info) -> info != null && sameObject(info, known[handle]) }

    /**
     * Orders [handles] newest-first using the capture dates of the first and
     * last handles. Fujifilm cameras normally emit handles ascending (oldest
     * first), so ties or missing dates default to reversed order.
     */
    fun orderNewestFirst(handles: List<Int>, firstDate: String?, lastDate: String?): List<Int> {
        if (handles.size <= 1) return handles
        val firstValid = firstDate != null && FujiPtp.isValidCaptureDate(firstDate)
        val lastValid = lastDate != null && FujiPtp.isValidCaptureDate(lastDate)
        if (firstValid && lastValid && firstDate > lastDate) return handles
        return handles.asReversed()
    }

    /**
     * Splits newest-first [unreadNewestFirst] handles into the initial batch
     * displayed immediately and the older tail backfilled in the background.
     */
    fun splitInitialBatch(
        unreadNewestFirst: List<Int>,
        initialLimit: Int = INITIAL_LIST_BATCH,
    ): Pair<List<Int>, List<Int>> {
        val limit = initialLimit.coerceAtLeast(0)
        if (unreadNewestFirst.size <= limit) return unreadNewestFirst to emptyList()
        return unreadNewestFirst.subList(0, limit) to unreadNewestFirst.subList(limit, unreadNewestFirst.size)
    }

    /**
     * The same picture by what makes its key, name and date: a listing read
     * property by property has no width or height, and may give another
     * format code, than one read with GetObjectInfo.
     */
    fun sameObject(a: FujiPtp.ObjectInfo, b: FujiPtp.ObjectInfo?): Boolean =
        b != null && a.handle == b.handle && a.filename == b.filename && a.captureDate == b.captureDate

    // region Raw and JPEG of one shot

    /** "DSCF2255" of "DSCF2255.JPG", "DSCF2255(1).jpg" or "DSCF2255_edited.jpg". */
    fun stem(name: String): String = name.uppercase(java.util.Locale.US).takeWhile { it.isLetterOrDigit() }

    /** As far apart as a RAF and the JPEG the camera wrote beside it may be stamped. */
    const val SIBLING_MS = 5_000L

    /**
     * The JPEG the camera wrote beside the raw [target] in RAW+JPEG, by the
     * same stem and time: its preview is a small read where the raw's is
     * megabytes. Never an edited copy, a film, or a picture of unknown time.
     */
    fun siblingJpeg(target: CameraPhotos.Photo, all: Collection<CameraPhotos.Photo>): CameraPhotos.Photo? {
        if (!target.isRaw || target.taken <= 0) return null
        val stem = stem(target.filename)
        return all
            .filter {
                !it.isRaw && !it.isVideo && !it.isEdit && it.taken > 0 && stem(it.filename) == stem &&
                    kotlin.math.abs(it.taken - target.taken) <= SIBLING_MS
            }
            // The nearest in time, then one still on the camera, whose preview can be read.
            .minWithOrNull(compareBy<CameraPhotos.Photo> { kotlin.math.abs(it.taken - target.taken) }.thenBy { it.handle == null })
    }

    /** Each raw's JPEG, by the raw's key, for a whole list at once. */
    fun siblings(all: List<CameraPhotos.Photo>): Map<String, CameraPhotos.Photo> {
        val jpegs = all.filter { !it.isRaw && !it.isVideo }.groupBy { stem(it.filename) }
        return all.asSequence()
            .filter { it.isRaw }
            .mapNotNull { raw -> jpegs[stem(raw.filename)]?.let { siblingJpeg(raw, it) }?.let { raw.key to it } }
            .toMap()
    }

    // endregion

    // region Asking about each picture

    /**
     * Whether each picture is asked about with GetObjectPropValue, three
     * quick reads, or GetObjectInfo, one slow one. The quick way is checked
     * against the slow one on the first picture, as keys are made of what
     * they say, and given up for the session once it fails, answers
     * nonsense, or turns out no quicker: some firmware takes a quarter of a
     * second for each property.
     */
    class Reader(
        enabled: Boolean,
        private val now: () -> Long = { System.nanoTime() / 1_000_000 },
        private val off: (String) -> Unit = {},
    ) {
        var fast = enabled
            private set
        private var checked = false
        private var fastCount = 0
        private var fastMs = 0L
        /** Of the quick reads after the first, which may find the camera still waking. */
        private var guardCount = 0
        private var guardMs = 0L
        private var slowCount = 0
        private var slowMs = 0L

        /**
         * What [handle] is, by [quick] while that serves, else by [slow]. A
         * dropped link, an IOException, goes through either way.
         */
        fun read(handle: Int, quick: (Int) -> FujiPtp.ObjectInfo?, slow: (Int) -> FujiPtp.ObjectInfo): FujiPtp.ObjectInfo {
            if (!fast) return timedSlow(handle, slow)
            val start = now()
            val answer = try {
                quick(handle)
            } catch (error: java.io.IOException) {
                throw error
            } catch (error: Exception) {
                null
            }
            val took = now() - start
            if (answer == null) {
                giveUp("Fast listing (0x9803) unavailable or returned placeholder date; falling back to GetObjectInfo")
                return timedSlow(handle, slow)
            }
            fastCount++
            fastMs += took
            if (!checked) {
                checked = true
                val full = timedSlow(handle, slow)
                if (!sameObject(answer, full)) {
                    giveUp("Fast listing (0x9803) told ${answer.filename} ${answer.captureDate}, GetObjectInfo ${full.filename} ${full.captureDate}; falling back to GetObjectInfo")
                }
                return full
            }
            guardCount++
            guardMs += took
            if (guardCount == GUARD_READS && guardMs / guardCount > SLOW_FAST_MS) {
                giveUp("Fast listing (0x9803) took ${guardMs / guardCount} ms a picture; falling back to GetObjectInfo")
            }
            return answer
        }

        /** How the pictures were asked about, and how long each took. */
        fun summary(): String = listOfNotNull(
            fastCount.takeIf { it > 0 }?.let { "$it by 0x9803 at ${fastMs / it} ms" },
            slowCount.takeIf { it > 0 }?.let { "$it by GetObjectInfo at ${slowMs / it} ms" },
        ).joinToString(", ").ifEmpty { "none asked about" }

        private fun timedSlow(handle: Int, slow: (Int) -> FujiPtp.ObjectInfo): FujiPtp.ObjectInfo {
            val start = now()
            return slow(handle).also {
                slowCount++
                slowMs += now() - start
            }
        }

        private fun giveUp(reason: String) {
            fast = false
            off(reason)
        }

        companion object {
            /** Quick reads, after the first, averaged before deciding they are quick. */
            const val GUARD_READS = 3
            /** Past this a picture, three property reads are no quicker than GetObjectInfo's half second. */
            const val SLOW_FAST_MS = 450L
        }
    }

    // endregion

    fun load(context: Context, address: String): Map<Int, FujiPtp.ObjectInfo> =
        runCatching { decode(File(context.filesDir, FILE).readText(), address) }.getOrDefault(emptyMap())

    fun save(context: Context, address: String, infos: Collection<FujiPtp.ObjectInfo>) {
        runCatching { File(context.filesDir, FILE).writeText(encode(address, infos)) }
    }

    fun encode(address: String, infos: Collection<FujiPtp.ObjectInfo>): String {
        val objects = JSONArray()
        infos.forEach {
            objects.put(JSONArray().put(it.handle).put(it.format).put(it.size).put(it.width).put(it.height).put(it.filename).put(it.captureDate))
        }
        return JSONObject().put("address", address).put("objects", objects).toString()
    }

    fun decode(text: String, address: String): Map<Int, FujiPtp.ObjectInfo> {
        val json = JSONObject(text)
        if (json.optString("address") != address) return emptyMap()
        val objects = json.getJSONArray("objects")
        return (0 until objects.length()).associate { index ->
            val o = objects.getJSONArray(index)
            val info = FujiPtp.ObjectInfo(o.getInt(0), o.getInt(1), o.getLong(2), o.getInt(3), o.getInt(4), o.getString(5), o.getString(6))
            info.handle to info
        }
    }

    private const val FILE = "camera-objects.json"
}
