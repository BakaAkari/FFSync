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

    /** Whether [freqMhz] is a valid 2.4 GHz or 5 GHz Wi-Fi channel center frequency. */
    fun isValidWifiFrequencyMhz(freqMhz: Int): Boolean =
        freqMhz in 2412..2484 || freqMhz in 5170..5885

    /**
     * Builds a bounded list of preferred Wi-Fi channel frequencies (MHz) for
     * Android 14+ `WifiNetworkSpecifier.Builder.setPreferredChannelsFrequenciesMhz`.
     *
     * Scanning 4 channels (~300–600 ms) instead of all 40+ channels (~2.4 s)
     * cuts visible join time significantly on 5 GHz Fujifilm APs (which pick
     * non-DFS UNII-1 channels 36/40/44/48). If the last connected frequency was
     * 2.4 GHz, prioritizes that frequency and channels 1/6/11 instead.
     */
    fun preferredChannelsMhz(lastFreqMhz: Int, maxChannels: Int): IntArray {
        if (maxChannels <= 0) return IntArray(0)
        val ordered = LinkedHashSet<Int>()
        if (isValidWifiFrequencyMhz(lastFreqMhz)) {
            ordered.add(lastFreqMhz)
        }
        val defaults = if (lastFreqMhz in 2412..2484) DEFAULT_24GHZ_CHANNELS else DEFAULT_5GHZ_UNII1_CHANNELS
        for (freq in defaults) {
            if (ordered.size >= maxChannels) break
            ordered.add(freq)
        }
        return ordered.take(maxChannels).toIntArray()
    }

    /** Multi-stage Wi-Fi join strategy that avoids Android's 20 s periodic scan sleep. */
    enum class JoinStage {
        /** Fast preferred-channel visible scan on Android 14+ for already-approved APs. */
        PREFERRED_CHANNELS,
        /** First full-band scan with primary visibility mode. */
        FULL_BAND_PRIMARY,
        /** Immediate fresh full-band re-request if scan #1 missed a late-booting AP. */
        FULL_BAND_RETRY,
        /** Opposite visibility fallback (visible <-> hidden) for legacy hidden-SSID bodies. */
        OPPOSITE_VISIBILITY,
    }

    /**
     * Picks the starting [JoinStage]. Preferred-channel fast scan is used only when
     * API 34+ channels are available, the AP is visible, and this SSID already has a
     * remembered v2 approval (so Android bypasses the user confirmation dialog).
     */
    fun initialJoinStage(
        hidden: Boolean,
        hasPreferredChannels: Boolean,
        hasRememberedApproval: Boolean,
    ): JoinStage = if (!hidden && hasPreferredChannels && hasRememberedApproval) {
        JoinStage.PREFERRED_CHANNELS
    } else {
        JoinStage.FULL_BAND_PRIMARY
    }

    /**
     * Returns the next [JoinStage] to advance to when the current stage times out
     * or returns `onUnavailable`, or `null` when no fallback stages remain.
     */
    fun nextJoinStage(current: JoinStage, allowOppositeVisibility: Boolean): JoinStage? = when (current) {
        JoinStage.PREFERRED_CHANNELS -> JoinStage.FULL_BAND_PRIMARY
        JoinStage.FULL_BAND_PRIMARY -> JoinStage.FULL_BAND_RETRY
        JoinStage.FULL_BAND_RETRY -> if (allowOppositeVisibility) JoinStage.OPPOSITE_VISIBILITY else null
        JoinStage.OPPOSITE_VISIBILITY -> null
    }

    /**
     * Optional fast re-poke delay (ms) before cancelling a stalled scan request
     * and advancing to [nextJoinStage] so Android runs a fresh scan immediately
     * instead of sleeping for `WifiNetworkFactory`'s ~20 s periodic scan interval.
     * Returns `null` when the stage should wait for Android's full request timeout
     * (e.g. when a user confirmation dialog may be showing).
     */
    fun repokeDelayMs(stage: JoinStage, hasRememberedApproval: Boolean): Long? = when (stage) {
        JoinStage.PREFERRED_CHANNELS -> PREFERRED_CHANNEL_REPOKE_MS
        JoinStage.FULL_BAND_PRIMARY -> if (hasRememberedApproval) FULL_BAND_REPOKE_MS else null
        JoinStage.FULL_BAND_RETRY, JoinStage.OPPOSITE_VISIBILITY -> null
    }

    /**
     * Decides how to reconcile a freshly received BLE Wi-Fi reply with an
     * optional Wi-Fi join started as soon as `AP_LAUNCHED (0x8001)` arrived.
     */
    enum class SpeculativeAction {
        /** Already connected or actively scanning the exact same SSID/passphrase/BSSID. */
        KEEP_SPECULATIVE,
        /** Cancel any stale scan and join the fresh BLE credentials. */
        REPLACE_WITH_BLE,
        /** No join is active; start a normal join with the BLE credentials. */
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

    private val DEFAULT_5GHZ_UNII1_CHANNELS = intArrayOf(5180, 5200, 5220, 5240)
    private val DEFAULT_24GHZ_CHANNELS = intArrayOf(2412, 2437, 2462)
    private const val PREFERRED_CHANNEL_REPOKE_MS = 4_000L
    private const val FULL_BAND_REPOKE_MS = 6_500L
    private const val MODE_PREFIX = "v2:"
    private const val MODE_HIDDEN = "hidden"
    private const val MODE_VISIBLE = "visible"
    private const val CROP_TOLERANCE_PX = 2
}
