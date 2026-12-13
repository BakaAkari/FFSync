package pl.mwgo.ffsync

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.view.LayoutInflater
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import pl.mwgo.ffsync.databinding.SheetTelemetryBinding
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The hero card's sheet: what clock and place the camera was last given, and
 * a way to give them now, to bring the Bluetooth link back, or to pair first.
 */
class TelemetrySheet(private val context: Context, onDismiss: () -> Unit) {

    private val views = SheetTelemetryBinding.inflate(LayoutInflater.from(context))
    private val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_FFSync_StudioSheet)
    /** A reconnect was asked for here and the link has not answered yet. */
    private var waking = false

    init {
        dialog.setContentView(views.root)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.setOnDismissListener { onDismiss() }
        views.clockRow.rowLabel.setText(R.string.telemetry_clock)
        views.gpsRow.rowLabel.setText(R.string.telemetry_gps)
        views.cycleRow.rowLabel.setText(R.string.telemetry_cycle)
        views.primaryAction.setOnClickListener { act() }
        refresh()
    }

    fun show() = dialog.show()

    fun dismiss() = dialog.dismiss()

    private fun act() {
        val prefs = Prefs(context)
        val service = CameraLinkService.instance
        when {
            prefs.cameraAddress.isEmpty() -> {
                context.startActivity(Intent(context, CameraActivity::class.java))
                dismiss()
            }
            service?.telemetry()?.connected == true -> service.syncNow { refresh() }
            else -> {
                waking = true
                FujifilmCamera.refresh(context)
                CameraLinkService.start(context)
                CameraLinkService.instance?.wakeNow()
            }
        }
        refresh()
    }

    fun refresh() {
        val prefs = Prefs(context)
        val telemetry = CameraLinkService.instance?.telemetry()
        val connected = telemetry?.connected == true
        if (connected) waking = false
        val paired = prefs.cameraAddress.isNotEmpty()

        views.cameraName.text = prefs.cameraName.ifEmpty { context.getString(R.string.camera_default_name) }
        val (badge, badgeColor) = when {
            !paired -> R.string.telemetry_badge_unpaired to R.color.studio_text_secondary
            connected -> R.string.telemetry_badge_ble to R.color.studio_emerald
            else -> R.string.telemetry_badge_offline to R.color.studio_text_secondary
        }
        views.linkBadge.setText(badge)
        views.linkBadge.setTextColor(color(badgeColor))
        views.linkBadge.setBackgroundResource(if (connected) R.drawable.bg_studio_pill_emerald else R.drawable.bg_studio_pill)

        // Clock: the phone's zone, and when the camera was last set by it.
        views.clockRow.rowValue.text = zoneLabel()
        val lastSync = telemetry?.lastSyncMs ?: 0L
        views.clockRow.rowDetail.text = if (lastSync == 0L) {
            context.getString(R.string.telemetry_never)
        } else {
            val time = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(lastSync))
            context.getString(
                if (telemetry?.lastSyncHadLocation == true) R.string.telemetry_last_sync else R.string.telemetry_last_sync_time_only,
                time,
            )
        }

        // GPS: the fix last sent, as the camera writes it into EXIF.
        val fix = telemetry?.lastFix
        val blocked = telemetry?.blockedMessageRes
        when {
            !prefs.cameraGeoEnabled -> {
                views.gpsRow.rowValue.text = "—"
                views.gpsRow.rowDetail.setText(R.string.telemetry_geo_off)
            }
            fix != null -> {
                views.gpsRow.rowValue.text = String.format(Locale.US, "%.5f, %.5f", fix.latitude, fix.longitude)
                val accuracy = if (fix.hasAccuracy()) fix.accuracy.roundToInt() else 0
                val source = (fix.provider ?: "?").uppercase(Locale.US)
                val detail = context.getString(R.string.telemetry_accuracy, accuracy, source)
                views.gpsRow.rowDetail.text = blocked?.let { "$detail · ${context.getString(it)}" } ?: detail
            }
            else -> {
                views.gpsRow.rowValue.setText(R.string.telemetry_no_fix)
                views.gpsRow.rowDetail.text = blocked?.let { context.getString(it) } ?: ""
            }
        }
        views.gpsRow.rowDetail.setTextColor(color(if (blocked != null) R.color.studio_amber else R.color.studio_text_secondary))

        views.cycleRow.rowValue.text = if (prefs.cameraGeoEnabled) {
            context.getString(R.string.telemetry_every, prefs.cameraGeoInterval)
        } else {
            context.getString(R.string.telemetry_manual_only)
        }
        views.cycleRow.rowDetail.setText(R.string.telemetry_cycle_detail)

        val syncing = telemetry?.syncing == true
        val button = views.primaryAction
        val (text, background, foreground) = when {
            !paired -> Triple(R.string.telemetry_pair, R.color.studio_emerald, R.color.studio_bg)
            connected && syncing -> Triple(R.string.telemetry_syncing, R.color.studio_surface, R.color.studio_emerald)
            connected -> Triple(
                if (prefs.cameraGeoEnabled) R.string.telemetry_sync_now else R.string.telemetry_sync_time_only,
                R.color.studio_emerald, R.color.studio_bg,
            )
            waking -> Triple(R.string.telemetry_waking, R.color.studio_surface, R.color.studio_emerald)
            else -> Triple(R.string.telemetry_wake, R.color.studio_surface, R.color.studio_emerald)
        }
        button.setText(text)
        button.isEnabled = !(connected && syncing)
        button.backgroundTintList = ColorStateList.valueOf(color(background))
        button.setTextColor(color(foreground))
        val outlined = background == R.color.studio_surface
        button.strokeColor = ColorStateList.valueOf(color(R.color.studio_border))
        button.strokeWidth = if (outlined) context.resources.displayMetrics.density.toInt() else 0
    }

    /** UTC+08:00 · Asia/Shanghai */
    private fun zoneLabel(): String {
        val zone = TimeZone.getDefault()
        val offset = zone.getOffset(System.currentTimeMillis()) / 60_000
        val sign = if (offset < 0) "-" else "+"
        return String.format(Locale.US, "UTC%s%02d:%02d · %s", sign, abs(offset) / 60, abs(offset) % 60, zone.id)
    }

    private fun color(@ColorRes id: Int) = ContextCompat.getColor(context, id)
}
