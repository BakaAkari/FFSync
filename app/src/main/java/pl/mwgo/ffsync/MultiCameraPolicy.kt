package pl.mwgo.ffsync

import java.util.Locale

/**
 * Pure-Kotlin multi-camera rules: per-camera storage key normalisation,
 * BLE watch target selection, auto-switch safety guards and switcher ordering.
 */
object MultiCameraPolicy {

    /** Minimum time between two automatic camera switches to prevent ping-pong. */
    const val AUTO_SWITCH_COOLDOWN_MS = 5_000L

    /** Canonical uppercase MAC address, or empty if blank. */
    fun normalizeAddress(address: String?): String = address.orEmpty().trim().uppercase(Locale.US)

    /** Safe SharedPreferences key segment derived from a Bluetooth address. */
    fun keySuffix(address: String?): String =
        normalizeAddress(address).replace(Regex("[^A-Z0-9]+"), "")

    fun cameraPrefKey(address: String, field: String): String =
        "cam_${keySuffix(address)}_$field"

    /**
     * Addresses watched over BLE / CompanionDeviceManager: always includes the
     * active camera when set, plus all other paired Fujifilm cameras when
     * [autoSwitchEnabled] is on.
     */
    fun watchAddresses(
        activeAddress: String,
        pairedCameraAddresses: Collection<String>,
        autoSwitchEnabled: Boolean,
    ): List<String> {
        val out = LinkedHashSet<String>()
        normalizeAddress(activeAddress).takeIf { it.isNotEmpty() }?.let(out::add)
        if (autoSwitchEnabled) {
            pairedCameraAddresses
                .map(::normalizeAddress)
                .filter { it.isNotEmpty() }
                .forEach(out::add)
        }
        return out.toList()
    }

    /**
     * Whether another paired Fujifilm camera powering on should automatically
     * become the active camera. Never hijacks an active BLE link, Wi-Fi transfer
     * or running shutter sequence, and respects [AUTO_SWITCH_COOLDOWN_MS].
     */
    fun shouldAutoSwitch(
        autoSwitchEnabled: Boolean,
        cameraEnabled: Boolean,
        activeAddress: String,
        candidateAddress: String,
        candidateIsPairedCamera: Boolean,
        activeBleReady: Boolean,
        wifiActive: Boolean,
        sequenceRunning: Boolean,
        nowMs: Long,
        lastAutoSwitchMs: Long,
    ): Boolean {
        if (!autoSwitchEnabled || !cameraEnabled || !candidateIsPairedCamera) return false
        val candidate = normalizeAddress(candidateAddress)
        if (candidate.isEmpty()) return false
        if (candidate == normalizeAddress(activeAddress)) return false
        if (activeBleReady || wifiActive || sequenceRunning) return false
        if (lastAutoSwitchMs > 0L && nowMs - lastAutoSwitchMs < AUTO_SWITCH_COOLDOWN_MS) return false
        return true
    }

    data class SwitcherEntry(
        val address: String,
        val name: String,
        val active: Boolean,
        val connected: Boolean,
        val nearby: Boolean,
        val lastSeenMs: Long,
        val hasSavedWifi: Boolean,
    )

    /**
     * Orders cameras in the top-bar switcher: active camera first, then live/on
     * cameras, then most recently seen, then alphabetically by name.
     */
    fun orderSwitcherEntries(entries: List<SwitcherEntry>): List<SwitcherEntry> =
        entries.sortedWith(
            compareByDescending<SwitcherEntry> { it.active }
                .thenByDescending { it.connected }
                .thenByDescending { it.nearby }
                .thenByDescending { it.lastSeenMs }
                .thenBy { it.name.lowercase(Locale.US) }
                .thenBy { normalizeAddress(it.address) }
        )
}
