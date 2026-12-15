package pl.mwgo.ffsync

/**
 * Pure planning helpers for camera Wi-Fi connection, PTP retry pacing,
 * MediaStore copy adoption windows, and thumbnail queue/decode fast paths.
 */
internal object CameraWifiPlan {

    /**
     * Decides whether to request the camera's Wi-Fi as a hidden SSID first.
     *
     * Priority:
     * 1. If the phone's recent Wi-Fi scan already sees [ssid], it is actively
     *    beaconing, so always request visible (`false`).
     * 2. Otherwise honor a v2 remembered mode for this [ssid] (legacy v1
     *    `<ssid>:hidden` entries are ignored because Android connected despite
     *    `mIsIncorrectlyConfiguredAsHidden=true` and poisoned the cache).
     * 3. Default to visible (`false`): modern Fujifilm bodies (GFX100S II,
     *    X100VI, X-T5, X-H2S) broadcast their SSID visibly, avoiding ~1.3–3.7 s
     *    of hidden-probe scan penalties; older hidden-SSID bodies fall back to
     *    `hidden = true` automatically on `onUnavailable()`.
     */
    fun preferHidden(
        ssid: String,
        passphrase: String,
        visibleInScan: Boolean,
        rememberedMode: String,
    ): Boolean {
        if (visibleInScan) return false
        parseMode(rememberedMode, ssid)?.let { return it }
        return false
    }

    fun encodeMode(ssid: String, hidden: Boolean): String =
        if (ssid.isBlank()) "" else "$MODE_PREFIX$ssid:${if (hidden) MODE_HIDDEN else MODE_VISIBLE}"

    fun parseMode(stored: String, ssid: String): Boolean? {
        if (ssid.isBlank() || stored.isBlank()) return null
        return when (stored) {
            "$MODE_PREFIX$ssid:$MODE_HIDDEN" -> true
            "$MODE_PREFIX$ssid:$MODE_VISIBLE" -> false
            else -> null
        }
    }

    /**
     * Decides how to reconcile a freshly received BLE Wi-Fi reply with an
     * optional speculative Wi-Fi pre-scan started while Bluetooth woke the AP.
     */
    enum class SpeculativeAction {
        /** Already connected or actively scanning the exact same SSID/passphrase/BSSID. */
        KEEP_SPECULATIVE,
        /** Cancel any stale speculative scan and join the fresh BLE credentials. */
        REPLACE_WITH_BLE,
        /** No speculative scan is active; start a normal join with the BLE credentials. */
        START_FRESH,
    }

    fun reconcileSpeculativeJoin(
        hasActiveJoin: Boolean,
        sameCredentials: Boolean,
    ): SpeculativeAction = when {
        !hasActiveJoin -> SpeculativeAction.START_FRESH
        sameCredentials -> SpeculativeAction.KEEP_SPECULATIVE
        else -> SpeculativeAction.REPLACE_WITH_BLE
    }

    /**
     * Returns whether MTP `GetObjectPropValue (0x9803)` fast listing should be
     * attempted for [cameraAddress]. Skips probing bodies already known to
     * answer `0x2005`/`0x2006` or placeholder dates (~67 ms saved per connect).
     */
    fun shouldUseFastList(
        settingEnabled: Boolean,
        cameraAddress: String,
        unsupportedAddresses: String,
    ): Boolean {
        if (!settingEnabled) return false
        if (cameraAddress.isBlank()) return true
        return cameraAddress !in parseAddressSet(unsupportedAddresses)
    }

    fun addUnsupportedAddress(existing: String, cameraAddress: String): String {
        if (cameraAddress.isBlank()) return existing
        val updated = LinkedHashSet(parseAddressSet(existing))
        updated.add(cameraAddress)
        return updated.joinToString(",")
    }

    private fun parseAddressSet(raw: String): Set<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /**
     * Progressive PTP init timeout (ms). Immediately after Wi-Fi DHCP succeeds
     * the camera's PTP server occasionally ignores the first SYN/init; failing
     * the first attempt in 3.5s instead of 7s recovers twice as fast.
     */
    fun connectTimeoutMs(attemptIndex: Int): Int = when {
        attemptIndex <= 0 -> 3_500
        attemptIndex == 1 -> 5_000
        else -> 7_000
    }

    /**
     * Comparator for camera PTP worker jobs.
     *
     * - Lower [priority] value always wins (URGENT < PREVIEW < IMPORT < BACKFILL).
     * - For PREVIEW jobs, newer [batch] (e.g. the viewport just scrolled to)
     *   runs ahead of older batches, while within the same batch lower [rank]
     *   (top-left tile before bottom-right tile) runs first.
     * - Other priorities run FIFO by [number].
     */
    fun compareJobs(
        previewPriority: Int,
        aPriority: Int,
        aBatch: Long,
        aRank: Int,
        aNumber: Long,
        bPriority: Int,
        bBatch: Long,
        bRank: Int,
        bNumber: Long,
    ): Int {
        if (aPriority != bPriority) return aPriority.compareTo(bPriority)
        if (aPriority == previewPriority) {
            if (aBatch != bBatch) return bBatch.compareTo(aBatch)
            if (aRank != bRank) return aRank.compareTo(bRank)
        }
        return aNumber.compareTo(bNumber)
    }

    /**
     * Bounds `DATE_TAKEN` queries when adopting existing copies from MediaStore.
     * Returns null if none of [takenTimes] has a positive timestamp.
     */
    fun adoptDateWindow(takenTimes: Iterable<Long>, marginMs: Long): LongRange? {
        var min = Long.MAX_VALUE
        var max = Long.MIN_VALUE
        for (time in takenTimes) {
            if (time <= 0L) continue
            if (time < min) min = time
            if (time > max) max = time
        }
        if (min > max) return null
        return (min - marginMs).coerceAtLeast(1L)..(max + marginMs)
    }

    /**
     * Returns false when an embedded preview JPEG is already upright, fits
     * within [maxSide], and matches the full picture's aspect ratio closely
     * enough that no crop or re-encoding is needed (e.g. 4:3 GFX100S II shots
     * with a 640×480 landscape preview).
     */
    fun needsBitmapTransform(
        previewW: Int,
        previewH: Int,
        infoW: Int,
        infoH: Int,
        degrees: Int,
        maxSide: Int,
    ): Boolean {
        if (previewW <= 0 || previewH <= 0) return true
        if (degrees % 360 != 0) return true
        if (maxOf(previewW, previewH) > maxSide) return true
        if (infoW <= 0 || infoH <= 0) return false
        val ratio = infoW.toFloat() / infoH
        return if (previewW.toFloat() / previewH < ratio) {
            val h = (previewW / ratio).toInt()
            previewH - h > CROP_TOLERANCE_PX
        } else {
            val w = (previewH * ratio).toInt()
            previewW - w > CROP_TOLERANCE_PX
        }
    }

    private const val MODE_PREFIX = "v2:"
    private const val MODE_HIDDEN = "hidden"
    private const val MODE_VISIBLE = "visible"
    private const val CROP_TOLERANCE_PX = 2
}
