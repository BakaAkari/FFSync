package pl.mwgo.ffsync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Dedicated `dataSync` foreground service that keeps bulk photo imports and large
 * single-file/video downloads running reliably when the screen turns off or the
 * user switches apps, with a determinate progress notification and one-tap Stop action.
 */
class CameraTransferService : Service() {

    private var inForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Diagnostics.note("Transfer stopped from notification")
            if (CameraPhotos.downloading) {
                CameraPhotos.stopImport()
            } else {
                CameraPhotos.cancelActiveFetch()
            }
            updateNotification(promote = !inForeground)
            if (!CameraPhotos.hasActiveTransfer) {
                stopForegroundAndSelf()
            }
            return START_NOT_STICKY
        }

        if (!CameraPhotos.hasActiveTransfer) {
            // Every startForegroundService call must still satisfy startForeground before stopping.
            if (!inForeground) {
                promoteWith(buildNotification(TransferNotificationModel.Snapshot(
                    mode = TransferNotificationModel.Mode.PREPARING_IMPORT,
                    percent = null,
                    canStop = false,
                )))
            }
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        updateNotification(promote = true)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(Prefs.TAG, "Transfer foreground service timed out (fgsType=$fgsType); stopping gracefully")
        Diagnostics.note("Background transfer service hit system dataSync timeout")
        stopForegroundAndSelf()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        inForeground = false
        super.onDestroy()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    internal fun updateNotification(promote: Boolean = false) {
        val snapshot = CameraPhotos.transferSnapshot()
        if (snapshot.mode == TransferNotificationModel.Mode.NONE) {
            stopForegroundAndSelf()
            return
        }
        val notification = buildNotification(snapshot)
        if (inForeground && !promote) {
            runCatching {
                getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
            }
        } else {
            promoteWith(notification)
        }
    }

    private fun promoteWith(notification: android.app.Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            inForeground = true
        }.onFailure {
            Log.w(Prefs.TAG, "Could not promote transfer service to foreground", it)
            stopSelf()
        }
    }

    private fun stopForegroundAndSelf() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        inForeground = false
        stopSelf()
    }

    private fun buildNotification(snapshot: TransferNotificationModel.Snapshot): android.app.Notification {
        val manager = getSystemService(NotificationManager::class.java)
        createChannel(this, manager)
        val camera = Prefs(this).cameraName.ifEmpty { getString(R.string.camera_default_name) }
        val title = when (snapshot.mode) {
            TransferNotificationModel.Mode.RECONNECTING ->
                getString(R.string.transfer_notify_reconnecting_title, camera)
            TransferNotificationModel.Mode.PREPARING_IMPORT ->
                getString(R.string.transfer_notify_preparing_title, camera)
            TransferNotificationModel.Mode.BULK_IMPORT ->
                getString(
                    R.string.transfer_notify_bulk_title,
                    snapshot.currentIndex + 1,
                    snapshot.totalCount.coerceAtLeast(1),
                    camera,
                )
            TransferNotificationModel.Mode.SINGLE_DOWNLOAD ->
                if (snapshot.filename.isNotEmpty()) {
                    getString(R.string.transfer_notify_single_title, snapshot.filename)
                } else {
                    getString(R.string.transfer_notify_preparing_title, camera)
                }
            TransferNotificationModel.Mode.NONE ->
                getString(R.string.transfer_notify_preparing_title, camera)
        }
        val text = when (snapshot.mode) {
            TransferNotificationModel.Mode.RECONNECTING ->
                getString(R.string.transfer_notify_reconnecting_text)
            TransferNotificationModel.Mode.PREPARING_IMPORT ->
                getString(R.string.transfer_notify_preparing_text)
            TransferNotificationModel.Mode.BULK_IMPORT ->
                snapshot.detail.ifEmpty { getString(R.string.transfer_notify_preparing_text) }
            TransferNotificationModel.Mode.SINGLE_DOWNLOAD ->
                snapshot.detail.ifEmpty { camera }
            TransferNotificationModel.Mode.NONE -> ""
        }

        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openGalleryIntent(this))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (snapshot.percent != null) {
            builder.setProgress(100, snapshot.percent.coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }

        if (snapshot.canStop) {
            val stopLabel = if (snapshot.mode == TransferNotificationModel.Mode.SINGLE_DOWNLOAD) {
                R.string.photos_cancel
            } else {
                R.string.transfer_notify_stop
            }
            builder.addAction(R.drawable.ic_stop, getString(stopLabel), stopIntent(this))
        }

        return builder.build()
    }

    companion object {
        const val CHANNEL = "fujifilm_transfer"
        const val NOTIFICATION_ID = 42
        const val COMPLETION_NOTIFICATION_ID = 43
        private const val REQUEST_OPEN_GALLERY = 42
        private const val REQUEST_STOP = 43
        private const val PROGRESS_NOTIFY_MS = 750L
        const val ACTION_STOP = BuildConfig.APPLICATION_ID + ".STOP_TRANSFER"

        @Volatile
        private var instance: CameraTransferService? = null
        private var lastProgressNotifyMs = 0L

        /** Starts, updates, or stops the transfer foreground service to match [CameraPhotos] state. */
        fun sync(context: Context, fromProgress: Boolean = false) {
            val app = context.applicationContext
            val active = CameraPhotos.hasActiveTransfer
            val running = instance
            if (!active) {
                if (running != null) {
                    running.stopForegroundAndSelf()
                } else {
                    runCatching { app.stopService(Intent(app, CameraTransferService::class.java)) }
                }
                return
            }
            if (fromProgress) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastProgressNotifyMs < PROGRESS_NOTIFY_MS) return
                lastProgressNotifyMs = now
            } else {
                lastProgressNotifyMs = SystemClock.elapsedRealtime()
            }
            if (running != null) {
                running.updateNotification(promote = false)
            } else {
                runCatching {
                    app.startForegroundService(Intent(app, CameraTransferService::class.java))
                }.onFailure {
                    Log.w(Prefs.TAG, "Could not start CameraTransferService: ${it.message}")
                }
            }
        }

        /**
         * Posts a subtle completion notification when a background bulk import finishes
         * with at least one imported photo, so the user knows the camera can be turned off.
         */
        fun notifyCompleted(context: Context, importedCount: Int, stopped: Boolean) {
            if (importedCount <= 0) return
            val app = context.applicationContext
            val manager = app.getSystemService(NotificationManager::class.java) ?: return
            createChannel(app, manager)
            val camera = Prefs(app).cameraName.ifEmpty { app.getString(R.string.camera_default_name) }
            val title = if (stopped) {
                app.getString(R.string.transfer_notify_stopped_title, camera)
            } else {
                app.getString(R.string.transfer_notify_done_title, camera)
            }
            val text = app.resources.getQuantityString(R.plurals.transfer_notify_done_text, importedCount, importedCount)
            val notification = NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_camera)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openGalleryIntent(app))
                .setAutoCancel(true)
                .setSilent(true)
                .build()
            runCatching { manager.notify(COMPLETION_NOTIFICATION_ID, notification) }
                .onFailure { Log.w(Prefs.TAG, "Could not post import completion notification", it) }
        }

        private fun createChannel(context: Context, manager: NotificationManager) {
            val channel = NotificationChannel(
                CHANNEL,
                context.getString(R.string.transfer_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.transfer_channel_description)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        private fun openGalleryIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_GALLERY,
            Intent(context, PhotoViewerActivity::class.java)
                .putExtra(PhotoViewerActivity.EXTRA_GRID, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        private fun stopIntent(context: Context): PendingIntent {
            val intent = Intent(context, CameraTransferService::class.java).setAction(ACTION_STOP)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    context,
                    REQUEST_STOP,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            } else {
                PendingIntent.getService(
                    context,
                    REQUEST_STOP,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        }
    }
}
