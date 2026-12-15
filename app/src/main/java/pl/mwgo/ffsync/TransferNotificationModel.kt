package pl.mwgo.ffsync

/**
 * Pure-Kotlin state model for the background transfer foreground notification
 * ([CameraTransferService]) and single-video download overlay telemetry.
 */
object TransferNotificationModel {

    enum class Mode {
        NONE,
        RECONNECTING,
        PREPARING_IMPORT,
        BULK_IMPORT,
        SINGLE_DOWNLOAD,
    }

    data class Snapshot(
        val mode: Mode,
        /** 0..100 for determinate progress bar, or null for indeterminate. */
        val percent: Int?,
        val currentIndex: Int = 0,
        val totalCount: Int = 0,
        val filename: String = "",
        val detail: String = "",
        val canStop: Boolean = false,
    )

    fun build(
        downloading: Boolean,
        importing: Pair<Int, Int>?,
        progress: TransferProgress?,
        activeTransfers: Int,
        reconnecting: Boolean,
    ): Snapshot {
        if (!downloading && importing == null && activeTransfers <= 0) {
            return Snapshot(Mode.NONE, percent = null)
        }
        if (reconnecting) {
            val (done, total) = importing ?: (0 to 0)
            return Snapshot(
                mode = Mode.RECONNECTING,
                percent = null,
                currentIndex = done,
                totalCount = total,
                canStop = true,
            )
        }
        if (importing != null) {
            val (done, total) = importing
            val percent = if (progress != null && progress.fileCount > 1) {
                CameraTransfer.overallPercent(progress)
            } else if (total > 0) {
                val part = progress?.let(CameraTransfer::percent) ?: 0
                ((done + part / 100.0) * 100.0 / total).toInt().coerceIn(0, 100)
            } else {
                null
            }
            val detail = progress?.let { p ->
                val stats = CameraTransfer.describeWithEta(p)
                if (p.filename.isNotEmpty()) "${p.filename} · $stats" else stats
            }.orEmpty()
            return Snapshot(
                mode = Mode.BULK_IMPORT,
                percent = percent,
                currentIndex = done,
                totalCount = total,
                filename = progress?.filename.orEmpty(),
                detail = detail,
                canStop = true,
            )
        }
        if (downloading) {
            return Snapshot(
                mode = Mode.PREPARING_IMPORT,
                percent = null,
                canStop = true,
            )
        }
        val percent = progress?.takeIf { it.totalBytes > 0 }?.let(CameraTransfer::percent)
        val detail = progress?.let(::describeSingleFile).orEmpty()
        return Snapshot(
            mode = Mode.SINGLE_DOWNLOAD,
            percent = percent,
            filename = progress?.filename.orEmpty(),
            detail = detail,
            canStop = true,
        )
    }

    /**
     * Detailed single-file telemetry for large videos & foreground transfer notifications:
     * e.g. "42% · 126.4 / 300.0 MB · 28.4 MB/s · 6s" or "12.5 MB · 8.2 MB/s".
     */
    fun describeSingleFile(progress: TransferProgress): String {
        val parts = mutableListOf<String>()
        if (progress.totalBytes > 0) {
            parts += "${CameraTransfer.percent(progress)}%"
            parts += "${CameraTransfer.formatBytes(progress.bytesDone)} / ${CameraTransfer.formatBytes(progress.totalBytes)}"
        } else {
            parts += CameraTransfer.formatBytes(progress.bytesDone)
        }
        if (progress.bytesPerSecond > 0) {
            parts += "${CameraTransfer.megabytes(progress.bytesPerSecond)}/s"
        }
        CameraTransfer.etaSeconds(progress)?.let { eta ->
            parts += CameraTransfer.formatEta(eta)
        }
        return parts.joinToString(" · ")
    }
}
