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
     *    beaconing, so requesting it as visible avoids hidden-probe overhead
     *    and ColorOS/Android "incorrectly configured as hidden" penalties.
     * 2. Otherwise honor the last mode that succeeded for this [ssid].
     * 3. Fall back to hidden when a passphrase is present (legacy default).
     */
    fun preferHidden(
        ssid: String,
        passphrase: String,
        visibleInScan: Boolean,
        rememberedMode: String,
    ): Boolean {
        if (visibleInScan) return false
        parseMode(rememberedMode, ssid)?.let { return it }
        return passphrase.isNotEmpty()
    }

    fun encodeMode(ssid: String, hidden: Boolean): String =
        if (ssid.isBlank()) "" else "$ssid:${if (hidden) MODE_HIDDEN else MODE_VISIBLE}"

    fun parseMode(stored: String, ssid: String): Boolean? {
        if (ssid.isBlank() || stored.isBlank()) return null
        return when (stored) {
            "$ssid:$MODE_HIDDEN" -> true
            "$ssid:$MODE_VISIBLE" -> false
            else -> null
        }
    }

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
     * - Lower [priority] value always wins (URGENT < PREVIEW < IMPORT).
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

    private const val MODE_HIDDEN = "hidden"
    private const val MODE_VISIBLE = "visible"
    private const val CROP_TOLERANCE_PX = 2
}
