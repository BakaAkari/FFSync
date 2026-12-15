// androidx.security-crypto is deprecated with no replacement yet; the encrypted store is kept for the Wi-Fi passphrase.
@file:Suppress("DEPRECATION")

package pl.mwgo.ffsync

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Settings storage. The camera's Wi-Fi passphrase is kept here, so preferences
 * are encrypted; if the keystore is unavailable the app falls back to private
 * preferences instead of refusing to start.
 *
 * Connection-specific camera state (Wi-Fi credentials, SSID mode, last channel
 * frequency, last-seen timestamp, nearby presence, gallery scroll position) is
 * isolated per camera Bluetooth address so switching between multiple Fujifilm
 * bodies never overwrites another body's cached Wi-Fi or state.
 */
class Prefs(context: Context) {

    private val prefs: SharedPreferences = shared(context)

    init {
        migrateLegacyPerCameraIfNeeded()
    }

    /** Whether the notification follows the Fujifilm camera's Bluetooth link. */
    var cameraEnabled: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_ENABLED, value).apply()

    /** Whether powering on another paired Fujifilm camera automatically switches to it while idle. */
    var autoSwitchCamera: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SWITCH_CAMERA, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SWITCH_CAMERA, value).apply()

    /** The paired camera watched, by its Bluetooth address; empty until one is chosen. */
    var cameraAddress: String
        get() = prefs.getString(KEY_CAMERA_ADDRESS, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CAMERA_ADDRESS, value).apply()

    var cameraName: String
        get() = prefs.getString(KEY_CAMERA_NAME, "").orEmpty()
        set(value) = prefs.edit().apply {
            putString(KEY_CAMERA_NAME, value)
            val addr = cameraAddress
            if (addr.isNotEmpty() && value.isNotEmpty()) {
                putString(MultiCameraPolicy.cameraPrefKey(addr, FIELD_NAME), value)
            }
        }.apply()

    /** Whether the camera is sent the phone's location and the time while it is on. */
    var cameraGeoEnabled: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_GEO, true)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_GEO, value).apply()

    /** Seconds between two rounds of location and time. */
    var cameraGeoInterval: Int
        get() = prefs.getInt(KEY_CAMERA_GEO_INTERVAL, FujifilmGeo.DEFAULT_INTERVAL)
        set(value) = prefs.edit().putInt(KEY_CAMERA_GEO_INTERVAL, value).apply()

    // region Per-camera isolated state

    /** The active camera's Wi-Fi as "ssid\npassphrase\nbssid", to rejoin it when Bluetooth is gone. */
    var cameraWifi: String
        get() = wifiFor(cameraAddress)
        set(value) = setWifiFor(cameraAddress, value)

    /** Last working SSID visibility mode, encoded as "v2:<ssid>:visible" or "v2:<ssid>:hidden". */
    var cameraWifiMode: String
        get() = wifiModeFor(cameraAddress)
        set(value) = setWifiModeFor(cameraAddress, value)

    /** Last connected camera Wi-Fi center frequency in MHz (e.g. 5200), or 0 if unknown. */
    var cameraWifiFreq: Int
        get() = wifiFreqFor(cameraAddress)
        set(value) = setWifiFreqFor(cameraAddress, value)

    /** When the active camera was last seen or heard over Bluetooth, in wall clock milliseconds. */
    var cameraLastSeen: Long
        get() = lastSeenFor(cameraAddress)
        set(value) = setLastSeenFor(cameraAddress, value)

    /** Whether the background scan last saw the active camera advertising, that is switched on. */
    var cameraNearby: Boolean
        get() = nearbyFor(cameraAddress)
        set(value) = setNearbyFor(cameraAddress, value)

    /**
     * Where the gallery's tiles were left for the active camera: the first picture
     * in sight, its distance from the top, and whether its day's heading was in sight above it.
     */
    var galleryTop: Triple<String, Int, Boolean>?
        get() = galleryTopFor(cameraAddress)
        set(value) = setGalleryTopFor(cameraAddress, value)

    fun wifiFor(address: String): String {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return ""
        return prefs.getString(MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI), "").orEmpty()
    }

    fun setWifiFor(address: String, value: String) {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return
        prefs.edit().putString(MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI), value).apply()
    }

    fun wifiModeFor(address: String): String {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return ""
        return prefs.getString(MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI_MODE), "").orEmpty()
    }

    fun setWifiModeFor(address: String, value: String) {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return
        prefs.edit().putString(MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI_MODE), value).apply()
    }

    fun wifiFreqFor(address: String): Int {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return 0
        return prefs.getInt(MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI_FREQ), 0)
    }

    fun setWifiFreqFor(address: String, value: Int) {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return
        prefs.edit().putInt(MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI_FREQ), value).apply()
    }

    fun lastSeenFor(address: String): Long {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return 0L
        return prefs.getLong(MultiCameraPolicy.cameraPrefKey(address, FIELD_LAST_SEEN), 0L)
    }

    fun setLastSeenFor(address: String, value: Long) {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return
        prefs.edit().putLong(MultiCameraPolicy.cameraPrefKey(address, FIELD_LAST_SEEN), value).apply()
    }

    fun nearbyFor(address: String): Boolean {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return false
        return prefs.getBoolean(MultiCameraPolicy.cameraPrefKey(address, FIELD_NEARBY), false)
    }

    fun setNearbyFor(address: String, value: Boolean) {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return
        prefs.edit().putBoolean(MultiCameraPolicy.cameraPrefKey(address, FIELD_NEARBY), value).apply()
    }

    fun knownNameFor(address: String): String {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return ""
        return prefs.getString(MultiCameraPolicy.cameraPrefKey(address, FIELD_NAME), "").orEmpty()
    }

    fun setKnownNameFor(address: String, value: String) {
        if (MultiCameraPolicy.keySuffix(address).isEmpty() || value.isBlank()) return
        prefs.edit().putString(MultiCameraPolicy.cameraPrefKey(address, FIELD_NAME), value).apply()
    }

    fun galleryTopFor(address: String): Triple<String, Int, Boolean>? {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return null
        val key = MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP)
        return prefs.getString(key, null)?.let {
            Triple(
                it,
                prefs.getInt(MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP_OFFSET), 0),
                prefs.getBoolean(MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP_DAY), false),
            )
        }
    }

    fun setGalleryTopFor(address: String, value: Triple<String, Int, Boolean>?) {
        if (MultiCameraPolicy.keySuffix(address).isEmpty()) return
        val key = MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP)
        prefs.edit().apply {
            if (value == null) remove(key) else {
                putString(key, value.first)
                putInt(MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP_OFFSET), value.second)
                putBoolean(MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP_DAY), value.third)
            }
        }.apply()
    }

    /** All saved Wi-Fi passphrases across every camera, for diagnostics redaction. */
    fun allWifiSecrets(): List<String> = runCatching {
        prefs.all.entries
            .filter { (key, _) -> key == KEY_CAMERA_WIFI || (key.startsWith("cam_") && key.endsWith("_$FIELD_WIFI")) }
            .mapNotNull { (_, value) -> (value as? String)?.split('\n')?.takeIf { it.size == 3 }?.get(1) }
            .filter { it.isNotEmpty() }
            .distinct()
    }.getOrDefault(emptyList())

    private fun migrateLegacyPerCameraIfNeeded() {
        if (prefs.getBoolean(KEY_PER_CAMERA_MIGRATED, false)) return
        val address = prefs.getString(KEY_CAMERA_ADDRESS, "").orEmpty()
        val editor = prefs.edit().putBoolean(KEY_PER_CAMERA_MIGRATED, true)
        if (MultiCameraPolicy.keySuffix(address).isNotEmpty()) {
            prefs.getString(KEY_CAMERA_WIFI, null)?.takeIf { it.isNotEmpty() }?.let {
                val dst = MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI)
                if (!prefs.contains(dst)) editor.putString(dst, it)
            }
            prefs.getString(KEY_CAMERA_WIFI_MODE, null)?.takeIf { it.isNotEmpty() }?.let {
                val dst = MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI_MODE)
                if (!prefs.contains(dst)) editor.putString(dst, it)
            }
            val legacyFreq = prefs.getInt(KEY_CAMERA_WIFI_FREQ, 0)
            if (legacyFreq > 0) {
                val dst = MultiCameraPolicy.cameraPrefKey(address, FIELD_WIFI_FREQ)
                if (!prefs.contains(dst)) editor.putInt(dst, legacyFreq)
            }
            val legacySeen = prefs.getLong(KEY_CAMERA_LAST_SEEN, 0L)
            if (legacySeen > 0L) {
                val dst = MultiCameraPolicy.cameraPrefKey(address, FIELD_LAST_SEEN)
                if (!prefs.contains(dst)) editor.putLong(dst, legacySeen)
            }
            if (prefs.contains(KEY_CAMERA_NEARBY)) {
                val dst = MultiCameraPolicy.cameraPrefKey(address, FIELD_NEARBY)
                if (!prefs.contains(dst)) editor.putBoolean(dst, prefs.getBoolean(KEY_CAMERA_NEARBY, false))
            }
            prefs.getString(KEY_CAMERA_NAME, null)?.takeIf { it.isNotEmpty() }?.let {
                val dst = MultiCameraPolicy.cameraPrefKey(address, FIELD_NAME)
                if (!prefs.contains(dst)) editor.putString(dst, it)
            }
            prefs.getString(KEY_GALLERY_TOP, null)?.let { top ->
                val dst = MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP)
                if (!prefs.contains(dst)) {
                    editor.putString(dst, top)
                    editor.putInt(
                        MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP_OFFSET),
                        prefs.getInt(KEY_GALLERY_TOP_OFFSET, 0),
                    )
                    editor.putBoolean(
                        MultiCameraPolicy.cameraPrefKey(address, FIELD_GALLERY_TOP_DAY),
                        prefs.getBoolean(KEY_GALLERY_TOP_DAY, false),
                    )
                }
            }
        }
        editor
            .remove(KEY_CAMERA_WIFI)
            .remove(KEY_CAMERA_WIFI_MODE)
            .remove(KEY_CAMERA_WIFI_FREQ)
            .remove(KEY_CAMERA_LAST_SEEN)
            .remove(KEY_CAMERA_NEARBY)
            .remove(KEY_GALLERY_TOP)
            .remove(KEY_GALLERY_TOP_OFFSET)
            .remove(KEY_GALLERY_TOP_DAY)
            .apply()
    }

    // endregion

    /** Whether the camera's RAF raws are listed and brought down with its JPEGs and films. */
    var cameraRaw: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_RAW, true)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_RAW, value).apply()

    /**
     * Whether the camera's pictures are listed property by property where it
     * answers so well, see [CameraListing.Reader]; off, always with GetObjectInfo.
     * Re-enabling clears remembered unsupported cameras so firmware updates are re-probed.
     */
    var cameraFastList: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_FAST_LIST, true)
        set(value) = prefs.edit().apply {
            putBoolean(KEY_CAMERA_FAST_LIST, value)
            if (value) remove(KEY_CAMERA_FAST_LIST_UNSUPPORTED)
        }.apply()

    /** Comma-separated camera BLE addresses proven not to support MTP 0x9803 fast listing. */
    var cameraFastListUnsupported: String
        get() = prefs.getString(KEY_CAMERA_FAST_LIST_UNSUPPORTED, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_CAMERA_FAST_LIST_UNSUPPORTED, value).apply()

    /** Whether the app opens on the gallery's grid rather than the studio home; off unless chosen in the settings. */
    var openGalleryFirst: Boolean
        get() = prefs.getBoolean(KEY_OPEN_GALLERY_FIRST, false)
        set(value) = prefs.edit().putBoolean(KEY_OPEN_GALLERY_FIRST, value).apply()

    /** Whether opening the gallery automatically joins the camera's Wi-Fi for fast preview browsing; on by default. */
    var galleryAutoConnect: Boolean
        get() = prefs.getBoolean(KEY_GALLERY_AUTO_CONNECT, true)
        set(value) = prefs.edit().putBoolean(KEY_GALLERY_AUTO_CONNECT, value).apply()

    /** Whether deleting in the gallery deletes the camera card's original too; off, the card is protected. */
    var cameraDeleteAllowed: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_DELETE_ALLOWED, false)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_DELETE_ALLOWED, value).apply()

    /** Whether reading the phone's other pictures was asked for once already. */
    var mediaReadAsked: Boolean
        get() = prefs.getBoolean(KEY_MEDIA_READ_ASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_MEDIA_READ_ASKED, value).apply()

    // region Pro shutter, as last set up

    var proMode: ShutterSequence.Mode
        get() = prefs.getString(KEY_PRO_MODE, null)
            ?.let { name -> ShutterSequence.Mode.entries.firstOrNull { it.name == name } }
            ?: ShutterSequence.Mode.BULB
        set(value) = prefs.edit().putString(KEY_PRO_MODE, value.name).apply()

    var proDelay: Int
        get() = prefs.getInt(KEY_PRO_DELAY, ShutterSequence.DEFAULT_SELF_TIMER_SEC)
        set(value) = prefs.edit().putInt(KEY_PRO_DELAY, value).apply()

    /** The bulb's pre-delay, 0 for none. */
    var proBulbDelay: Int
        get() = prefs.getInt(KEY_PRO_BULB_DELAY, 2)
        set(value) = prefs.edit().putInt(KEY_PRO_BULB_DELAY, value).apply()

    var proBulbSec: Int
        get() = prefs.getInt(KEY_PRO_BULB_SEC, 30)
        set(value) = prefs.edit().putInt(KEY_PRO_BULB_SEC, value).apply()

    var proIntervalSec: Int
        get() = prefs.getInt(KEY_PRO_INTERVAL_SEC, 5)
        set(value) = prefs.edit().putInt(KEY_PRO_INTERVAL_SEC, value).apply()

    /** 0 is endless. */
    var proShotCount: Int
        get() = prefs.getInt(KEY_PRO_SHOT_COUNT, 30)
        set(value) = prefs.edit().putInt(KEY_PRO_SHOT_COUNT, value).apply()

    /** A timelapse frame's bulb time, 0 for the camera's own shutter speed. */
    var proIntervalBulbSec: Int
        get() = prefs.getInt(KEY_PRO_INTERVAL_BULB_SEC, 0)
        set(value) = prefs.edit().putInt(KEY_PRO_INTERVAL_BULB_SEC, value).apply()

    /** The ND calculator's metered speed and filter, as indices into [NdCalculator]'s tables. */
    var proNdBase: Int
        get() = prefs.getInt(KEY_PRO_ND_BASE, 5)
        set(value) = prefs.edit().putInt(KEY_PRO_ND_BASE, value).apply()

    var proNdStop: Int
        get() = prefs.getInt(KEY_PRO_ND_STOP, 3)
        set(value) = prefs.edit().putInt(KEY_PRO_ND_STOP, value).apply()

    // endregion

    companion object {
        const val TAG = "FFSync"

        /**
         * One store for the process: opening the encrypted one reads the keystore,
         * tens of milliseconds, and settings are read on the main thread.
         */
        @Volatile
        private var store: SharedPreferences? = null

        private fun shared(context: Context): SharedPreferences =
            store ?: synchronized(this) {
                store ?: createStore(context.applicationContext).also { store = it }
            }

        private fun createStore(context: Context): SharedPreferences = try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "ffsync-secure",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (error: Exception) {
            Log.w(TAG, "Encrypted preferences unavailable, using private preferences", error)
            context.getSharedPreferences("ffsync", Context.MODE_PRIVATE)
        }

        private const val FIELD_WIFI = "wifi"
        private const val FIELD_WIFI_MODE = "wifiMode"
        private const val FIELD_WIFI_FREQ = "wifiFreq"
        private const val FIELD_LAST_SEEN = "lastSeen"
        private const val FIELD_NEARBY = "nearby"
        private const val FIELD_NAME = "name"
        private const val FIELD_GALLERY_TOP = "galleryTop"
        private const val FIELD_GALLERY_TOP_OFFSET = "galleryTopOffset"
        private const val FIELD_GALLERY_TOP_DAY = "galleryTopDay"

        private const val KEY_PER_CAMERA_MIGRATED = "perCameraMigratedV1"
        private const val KEY_AUTO_SWITCH_CAMERA = "autoSwitchCamera"
        private const val KEY_OPEN_GALLERY_FIRST = "openGalleryFirst"
        private const val KEY_GALLERY_AUTO_CONNECT = "galleryAutoConnect"
        private const val KEY_CAMERA_DELETE_ALLOWED = "cameraDeleteAllowed"
        private const val KEY_CAMERA_ENABLED = "cameraEnabled"
        private const val KEY_MEDIA_READ_ASKED = "mediaReadAsked"
        private const val KEY_CAMERA_ADDRESS = "cameraAddress"
        private const val KEY_CAMERA_NAME = "cameraName"
        private const val KEY_CAMERA_NEARBY = "cameraNearby"
        private const val KEY_CAMERA_WIFI = "cameraWifi"
        private const val KEY_CAMERA_WIFI_MODE = "cameraWifiMode"
        private const val KEY_CAMERA_WIFI_FREQ = "cameraWifiFreq"
        private const val KEY_CAMERA_LAST_SEEN = "cameraLastSeen"
        private const val KEY_CAMERA_GEO = "cameraGeo"
        private const val KEY_CAMERA_RAW = "cameraRaw"
        private const val KEY_CAMERA_FAST_LIST = "cameraFastList"
        private const val KEY_CAMERA_FAST_LIST_UNSUPPORTED = "cameraFastListUnsupported"
        private const val KEY_CAMERA_GEO_INTERVAL = "cameraGeoInterval"
        private const val KEY_GALLERY_TOP = "galleryTop"
        private const val KEY_GALLERY_TOP_OFFSET = "galleryTopOffset"
        private const val KEY_GALLERY_TOP_DAY = "galleryTopDay"
        private const val KEY_PRO_MODE = "proMode"
        private const val KEY_PRO_DELAY = "proDelay"
        private const val KEY_PRO_BULB_DELAY = "proBulbDelay"
        private const val KEY_PRO_BULB_SEC = "proBulbSec"
        private const val KEY_PRO_INTERVAL_SEC = "proIntervalSec"
        private const val KEY_PRO_SHOT_COUNT = "proShotCount"
        private const val KEY_PRO_INTERVAL_BULB_SEC = "proIntervalBulbSec"
        private const val KEY_PRO_ND_BASE = "proNdBase"
        private const val KEY_PRO_ND_STOP = "proNdStop"
    }
}
