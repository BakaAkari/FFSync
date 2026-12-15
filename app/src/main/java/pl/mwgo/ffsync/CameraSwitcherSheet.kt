package pl.mwgo.ffsync

import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import pl.mwgo.ffsync.databinding.ItemCameraSwitcherBinding
import pl.mwgo.ffsync.databinding.SheetCameraSwitcherBinding

/**
 * Top-bar quick camera switcher sheet: lists every paired Fujifilm camera with
 * its matched body render, sensor spec plate, live status and per-camera Wi-Fi
 * cache indicator, plus the auto-switch toggle and pairing entry.
 */
class CameraSwitcherSheet(
    private val context: Context,
    private val onSwitched: () -> Unit,
    onDismiss: () -> Unit,
) {

    private val inflater = LayoutInflater.from(context)
    private val views = SheetCameraSwitcherBinding.inflate(inflater)
    private val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_FFSync_StudioSheet)

    init {
        dialog.setContentView(views.root)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.setOnDismissListener { onDismiss() }

        views.autoSwitchToggle.setOnCheckedChangeListener { _, checked ->
            Prefs(context).autoSwitchCamera = checked
            FujifilmCamera.watch(context)
        }
        views.manageButton.setOnClickListener {
            dismiss()
            context.startActivity(Intent(context, CameraActivity::class.java))
        }
        refresh()
    }

    fun show() = dialog.show()

    fun dismiss() = dialog.dismiss()

    fun refresh() {
        val prefs = Prefs(context)
        val activeAddr = MultiCameraPolicy.normalizeAddress(prefs.cameraAddress)

        views.autoSwitchToggle.setOnCheckedChangeListener(null)
        views.autoSwitchToggle.isChecked = prefs.autoSwitchCamera
        views.autoSwitchToggle.setOnCheckedChangeListener { _, checked ->
            Prefs(context).autoSwitchCamera = checked
            FujifilmCamera.watch(context)
        }

        val pairedDevices = FujifilmCamera.pairedDevices(context)
        val candidates = pairedDevices.filter { device ->
            FujifilmNames.looksLikeCamera(FujifilmCamera.name(device)) ||
                MultiCameraPolicy.normalizeAddress(device.address) == activeAddr
        }
        val entries = MultiCameraPolicy.orderSwitcherEntries(
            candidates.map { device ->
                val addr = MultiCameraPolicy.normalizeAddress(device.address)
                val name = FujifilmCamera.name(device)?.takeIf { it.isNotBlank() }
                    ?: prefs.knownNameFor(addr).takeIf { it.isNotBlank() }
                    ?: addr
                val isActive = addr == activeAddr
                val connected = (isActive && (CameraPhotos.active || CameraLinkService.instance?.ready == true)) ||
                    FujifilmCamera.isConnected(context, addr)
                MultiCameraPolicy.SwitcherEntry(
                    address = addr,
                    name = name,
                    active = isActive,
                    connected = connected,
                    nearby = prefs.nearbyFor(addr) || connected,
                    lastSeenMs = prefs.lastSeenFor(addr),
                    hasSavedWifi = prefs.wifiFor(addr).isNotEmpty(),
                )
            }
        )

        views.cameraCount.text = context.getString(R.string.switcher_count, entries.size)
        views.emptyText.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        views.cameraList.removeAllViews()

        val density = context.resources.displayMetrics.density
        val activeStrokePx = (1.5f * density).toInt().coerceAtLeast(1)
        val normalStrokePx = (1f * density).toInt().coerceAtLeast(1)

        entries.forEach { entry ->
            val row = ItemCameraSwitcherBinding.inflate(inflater, views.cameraList, false)
            val profile = CameraModel.identify(entry.name)
            row.cameraThumb.setImageResource(profile.heroRes)
            row.cameraName.text = entry.name
            row.cameraSpec.text = profile.specLabel
            row.cameraSpec.setTextColor(color(if (entry.active) R.color.studio_emerald else R.color.studio_text_secondary))

            val metaParts = mutableListOf<String>()
            if (entry.hasSavedWifi) metaParts += context.getString(R.string.switcher_wifi_cached)
            if (entry.lastSeenMs > 0L) {
                val ago = DateUtils.getRelativeTimeSpanString(
                    entry.lastSeenMs,
                    System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS,
                    DateUtils.FORMAT_ABBREV_RELATIVE,
                )
                metaParts += context.getString(R.string.switcher_last_seen, ago)
            }
            row.cameraMeta.text = if (metaParts.isNotEmpty()) {
                metaParts.joinToString(" · ")
            } else {
                context.getString(R.string.switcher_never_connected)
            }

            val (badgeRes, badgeEmerald) = when {
                entry.active && CameraPhotos.active -> R.string.switcher_badge_wifi to true
                entry.active && entry.connected -> R.string.switcher_badge_ble to true
                entry.active -> R.string.switcher_badge_active to false
                entry.nearby -> R.string.switcher_badge_online to true
                else -> R.string.switcher_badge_offline to false
            }
            row.cameraBadge.setText(badgeRes)
            row.cameraBadge.setBackgroundResource(
                if (badgeEmerald) R.drawable.bg_studio_pill_emerald else R.drawable.bg_studio_pill
            )
            row.cameraBadge.setTextColor(
                color(if (badgeEmerald) R.color.studio_emerald else R.color.studio_text_secondary)
            )

            row.cameraCard.strokeWidth = if (entry.active) activeStrokePx else normalStrokePx
            row.cameraCard.strokeColor = color(if (entry.active) R.color.studio_emerald else R.color.studio_border)
            row.cameraCard.setOnClickListener {
                if (!entry.active) {
                    FujifilmCamera.switchCamera(context, entry.address, entry.name, enable = true, auto = false)
                    Toast.makeText(context, context.getString(R.string.switcher_switched, entry.name), Toast.LENGTH_SHORT).show()
                    onSwitched()
                }
                dismiss()
            }
            views.cameraList.addView(row.root)
        }
    }

    private fun color(@ColorRes id: Int) = ContextCompat.getColor(context, id)
}
