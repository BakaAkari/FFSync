package pl.mwgo.ffsync

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The last steps of the camera link and the picture transfer, kept in memory
 * to be copied from the camera settings when something went wrong: Bluetooth,
 * the camera's Wi-Fi, the session, reconnects and speeds. Never the camera's
 * passphrase; addresses and places only coarsely, see [redact].
 */
object Diagnostics {

    /** A location as last sent to the camera, without where it was. */
    data class Fix(val provider: String?, val accuracyM: Float, val elapsedRealtimeMs: Long)

    private val ring = RingLog(CAPACITY)

    @Volatile
    var lastFix: Fix? = null

    /** Into the system log too. Any thread. */
    fun note(text: String) {
        Log.i(Prefs.TAG, text)
        add(text)
    }

    fun add(text: String) = ring.add(System.currentTimeMillis(), text)

    /**
     * What goes to the clipboard: the [summary] shown on screen, the app and
     * phone, then the recent lines, oldest first, with secrets taken out.
     */
    fun report(context: Context, summary: String): String {
        val secrets = Prefs(context).cameraWifi.split('\n').takeIf { it.size == 3 }?.let { listOf(it[1]) }.orEmpty()
        val head = "${context.getString(R.string.app_name)} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · " +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}"
        val lines = format(ring.entries(), TimeZone.getDefault())
        return redact(listOf(head, summary, "", lines).joinToString("\n"), secrets)
    }

    /** How long ago [fix] was, in seconds. */
    fun ageSeconds(fix: Fix, nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long =
        ((nowElapsedMs - fix.elapsedRealtimeMs) / 1000).coerceAtLeast(0)

    internal fun format(entries: List<RingLog.Entry>, zone: TimeZone): String {
        val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).apply { timeZone = zone }
        return entries.joinToString("\n") { "${time.format(Date(it.atMs))} ${it.text}" }
    }

    /**
     * [text] fit to be pasted anywhere: each of [secrets] blanked, a
     * passphrase written out as a setting too, the last half of hardware
     * addresses hidden, and coordinates cut to two decimals, about a kilometre.
     */
    internal fun redact(text: String, secrets: Collection<String>): String {
        var out = text
        // Longest first, so one secret inside another is not left half shown.
        secrets.filter { it.length >= MIN_SECRET }.sortedByDescending { it.length }.forEach { out = out.replace(it, HIDDEN) }
        out = SETTING.replace(out) { "${it.groupValues[1]}=$HIDDEN" }
        out = ADDRESS.replace(out) { "${it.groupValues[1]}:**:**:**" }
        out = COORDINATE.replace(out) { it.groupValues[1] }
        return out
    }

    private const val CAPACITY = 120
    private const val MIN_SECRET = 4
    private const val HIDDEN = "‹hidden›"
    private val SETTING = Regex("(?i)\\b(passphrase|password|psk)\\s*[=:]\\s*\\S+")
    private val ADDRESS = Regex("\\b([0-9A-Fa-f]{2}[:-][0-9A-Fa-f]{2}[:-][0-9A-Fa-f]{2})(?:[:-][0-9A-Fa-f]{2}){3}\\b")
    private val COORDINATE = Regex("(-?\\b\\d{1,3}\\.\\d{2})\\d{2,}")
}

/** The last [capacity] lines, any thread. */
internal class RingLog(private val capacity: Int) {

    class Entry(val atMs: Long, val text: String)

    private val entries = ArrayDeque<Entry>(capacity)

    fun add(atMs: Long, text: String) = synchronized(this) {
        if (entries.size == capacity) entries.removeFirst()
        entries.addLast(Entry(atMs, text))
    }

    /** Oldest first. */
    fun entries(): List<Entry> = synchronized(this) { entries.toList() }
}
