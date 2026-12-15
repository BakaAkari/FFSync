package pl.mwgo.ffsync

import java.util.Locale

/**
 * How far the picture coming down has got: [bytesDone] of [totalBytes], which
 * is 0 when the camera did not say, the [fileIndex]th of [fileCount].
 */
data class TransferProgress(
    val filename: String,
    val bytesDone: Long,
    val totalBytes: Long,
    val bytesPerSecond: Double,
    val fileIndex: Int,
    val fileCount: Int,
    val key: String = "",
)

/** How a download off the camera goes on, chunk by chunk: kept apart from the session to be tested alone. */
internal object CameraTransfer {

    /**
     * Where a download carries on from what a partial file holds: its last 512
     * byte boundary, or the start when it holds more than the whole file.
     */
    fun resumeOffset(length: Long, size: Long): Long {
        val offset = FujiPtp.aligned(length.coerceAtLeast(0))
        return if (size > 0 && offset > size) 0 else offset
    }

    /** [TRUNCATED]: nothing came while the size says more is due; the partial file is kept for a retry. */
    enum class Next { MORE, END, PROBE, TRUNCATED }

    /**
     * After a chunk of [chunk] bytes that brought the download to [offset].
     * A film's size in its object info is right, and the camera cuts a film's
     * chunks short now and then. A photo's is not to be trusted: a short chunk
     * that does not end exactly there is followed by one more read.
     */
    fun afterChunk(isVideo: Boolean, chunk: Int, offset: Long, size: Long): Next = when {
        chunk == 0 -> if (size > 0 && offset < size) Next.TRUNCATED else Next.END
        isVideo -> if (size > 0 && offset >= size) Next.END else Next.MORE
        chunk >= FujiPtp.CHUNK -> Next.MORE
        size > 0 && offset == size -> Next.END
        else -> Next.PROBE
    }

    // region Getting back on a dropped link

    /** Joins of the camera's Wi-Fi again after it dropped, before a transfer is given up. */
    const val MAX_RECONNECTS = 2
    private const val FIRST_BACKOFF_MS = 1_500L

    /** How long to wait before the [attempt]th join again, from 1: doubling, or null past [MAX_RECONNECTS]. */
    fun reconnectDelay(attempt: Int): Long? =
        if (attempt in 1..MAX_RECONNECTS) FIRST_BACKOFF_MS shl (attempt - 1) else null

    /**
     * Whether a transfer that failed so may go on over a new session: the link
     * gone, not the camera refusing, the user stopping it, or Android forbidding
     * the socket, as a VPN in lockdown does. [error] is null for the Wi-Fi lost.
     */
    fun transient(error: Throwable?): Boolean {
        if (error == null) return true
        val chain = generateSequence(error) { it.cause }.take(MAX_CAUSES).toList()
        if (chain.any { it is SecurityException || it is java.util.concurrent.CancellationException || it is FujiPtp.PtpException }) {
            return false
        }
        if (chain.any { cause -> cause.message?.let { message -> FORBIDDEN.any { it in message } } == true }) return false
        return chain.any { it is java.io.IOException }
    }

    private const val MAX_CAUSES = 8
    private val FORBIDDEN = listOf("EPERM", "EACCES", "Operation not permitted", "Permission denied")

    sealed interface Decision {
        /** Over: the transfer ends with what it has. */
        object GiveUp : Decision
        /** A session is on its way already: the transfer waits for it. */
        object Wait : Decision
        /** The [attempt]th join again, after [delayMs]. */
        data class Reconnect(val attempt: Int, val delayMs: Long) : Decision
    }

    /**
     * What follows a transfer failing with [error], null for the Wi-Fi lost.
     * [stale] when the session it was started in has ended meanwhile, and
     * [sessionWanted] whether another one is open or coming: not after the
     * user left the camera's Wi-Fi, nor after it failed for good.
     */
    fun afterFailure(
        error: Throwable?,
        stopped: Boolean,
        stale: Boolean,
        sessionWanted: Boolean,
        recovering: Boolean,
        reconnects: Int,
    ): Decision = when {
        stopped -> Decision.GiveUp
        // Its session ended under it, by another failure: it goes on in the next.
        stale -> if (sessionWanted) Decision.Wait else Decision.GiveUp
        !transient(error) -> Decision.GiveUp
        recovering -> Decision.Wait
        else -> reconnectDelay(reconnects + 1)?.let { Decision.Reconnect(reconnects + 1, it) } ?: Decision.GiveUp
    }

    /**
     * Where an import carries on in [keys] from [from]: the first one still on
     * the camera's card as now listed and not brought down already, or past the
     * end. Handles are of one session only, so the import goes by keys.
     */
    fun nextListed(keys: List<String>, from: Int, listed: Set<String>, done: Set<String> = emptySet()): Int {
        var index = from.coerceAtLeast(0)
        while (index < keys.size && (keys[index] !in listed || keys[index] in done)) index++
        return index
    }

    /**
     * Of the [keys] asked for, in their order and once each, those still to
     * come down: among [missing], on the camera and not on the phone.
     */
    fun pending(keys: List<String>, missing: Set<String>): List<String> = keys.distinct().filter { it in missing }

    // endregion

    // region Progress

    /** Bytes per second over the last [windowMs] of the reads of one file. */
    class Speed(private val windowMs: Long = 3_000) {
        private val samples = ArrayDeque<Pair<Long, Long>>()

        fun add(atMs: Long, bytes: Long): Double {
            // Started over, as a partial file found too long is.
            if (samples.isNotEmpty() && bytes < samples.last().second) samples.clear()
            samples.addLast(atMs to bytes)
            // The oldest kept is the last read at or before the window's start, so a slow read still counts whole.
            while (samples.size > 2 && samples[1].first <= atMs - windowMs) samples.removeFirst()
            return bytesPerSecond
        }

        val bytesPerSecond: Double
            get() {
                if (samples.size < 2) return 0.0
                val (from, start) = samples.first()
                val (to, end) = samples.last()
                return if (to > from) (end - start) * 1000.0 / (to - from) else 0.0
            }
    }

    /** True at most every [intervalMs], and on the first call: what is shown need not change at every chunk. */
    class Throttle(private val intervalMs: Long = 300) {
        private var last = Long.MIN_VALUE

        fun due(nowMs: Long): Boolean {
            if (last != Long.MIN_VALUE && nowMs - last < intervalMs) return false
            last = nowMs
            return true
        }
    }

    /** "45% · 12.4 MB/s", or "48.2 MB · 12.4 MB/s" with no size to go by; the speed left out while unknown. */
    fun describe(progress: TransferProgress): String {
        val amount = if (progress.totalBytes > 0) "${percent(progress)}%" else megabytes(progress.bytesDone.toDouble())
        return if (progress.bytesPerSecond > 0) "$amount · ${megabytes(progress.bytesPerSecond)}/s" else amount
    }

    /** Seconds left at the current speed, or null with no size or speed to go by. */
    fun etaSeconds(progress: TransferProgress): Long? {
        if (progress.totalBytes <= 0 || progress.bytesPerSecond <= 0) return null
        val left = (progress.totalBytes - progress.bytesDone).coerceAtLeast(0)
        return kotlin.math.ceil(left / progress.bytesPerSecond).toLong()
    }

    /** "18s", or "1m 12s" from a minute on. */
    fun formatEta(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return if (s < 60) "${s}s" else "${s / 60}m ${s % 60}s"
    }

    /** [describe] with the time left: "42% · 28.4 MB/s · 4s"; as [describe] while that is unknown. */
    fun describeWithEta(progress: TransferProgress): String {
        val base = describe(progress)
        val eta = etaSeconds(progress) ?: return base
        return "$base · ${formatEta(eta)}"
    }

    /** Of the file; a photo's size is not to be trusted, so never past 100. */
    fun percent(progress: TransferProgress): Int =
        if (progress.totalBytes <= 0) 0 else (progress.bytesDone * 100 / progress.totalBytes).toInt().coerceIn(0, 100)

    /** Of the whole import, the file under way counted by its part. */
    fun overallPercent(progress: TransferProgress): Int {
        if (progress.fileCount <= 0) return 0
        val done = progress.fileIndex.coerceIn(0, progress.fileCount) + percent(progress) / 100.0
        return (done * 100 / progress.fileCount).toInt().coerceIn(0, 100)
    }

    /** In decimal megabytes, as file sizes and speeds are commonly given. */
    fun megabytes(bytes: Double): String = String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000)

    /**
     * A selection's size: "182.4 MB", or "1.42 GB" from where megabytes
     * would round to a thousand. Decimal, as [megabytes].
     */
    fun formatBytes(bytes: Long): String {
        val size = bytes.coerceAtLeast(0)
        return if (size >= GIGABYTE_FROM) String.format(Locale.ROOT, "%.2f GB", size / 1_000_000_000.0) else megabytes(size.toDouble())
    }

    /** 999.95 MB and up would show as "1000.0 MB". */
    private const val GIGABYTE_FROM = 999_950_000L

    // endregion
}
