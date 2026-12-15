package pl.mwgo.ffsync.ui.screens

import android.content.Context
import android.text.format.DateUtils
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.mwgo.ffsync.CameraLinkService
import pl.mwgo.ffsync.CameraModel
import pl.mwgo.ffsync.CameraPhotos
import pl.mwgo.ffsync.FujifilmCamera
import pl.mwgo.ffsync.FujifilmNames
import pl.mwgo.ffsync.MultiCameraPolicy
import pl.mwgo.ffsync.NdCalculator
import pl.mwgo.ffsync.Prefs
import pl.mwgo.ffsync.R
import pl.mwgo.ffsync.ShutterSequence
import pl.mwgo.ffsync.ui.components.CleanToggleRow
import pl.mwgo.ffsync.ui.components.FujiActionButton
import pl.mwgo.ffsync.ui.components.FujiIcons
import pl.mwgo.ffsync.ui.components.SectionCaption
import pl.mwgo.ffsync.ui.components.TactileSurface
import pl.mwgo.ffsync.ui.components.TelemetryChip
import pl.mwgo.ffsync.ui.theme.FujiColors
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SWITCHER_PER_PAGE = 3

/**
 * Multi-camera quick switcher modal (zero vertical scroll — inline pagination for >3 bodies).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraSwitcherModal(
    stateTick: Int,
    onSwitched: (String) -> Unit,
    onManageDevices: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val prefs = remember(context) { Prefs(context) }
    var autoSwitch by remember(stateTick) { mutableStateOf(prefs.autoSwitchCamera) }
    var page by remember { mutableIntStateOf(0) }

    val entries = remember(stateTick) { buildSwitcherEntries(context, prefs) }
    val totalPages = ((entries.size + SWITCHER_PER_PAGE - 1) / SWITCHER_PER_PAGE).coerceAtLeast(1)
    val safePage = page.coerceIn(0, totalPages - 1)
    val visibleEntries = entries.drop(safePage * SWITCHER_PER_PAGE).take(SWITCHER_PER_PAGE)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = FujiColors.SurfaceHero,
        contentColor = FujiColors.TextPrimary,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .width(38.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(FujiColors.BorderBright),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.switcher_title),
                    color = FujiColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (totalPages > 1) {
                        InlinePagerControl(
                            page = safePage,
                            totalPages = totalPages,
                            onPrev = { page = (safePage - 1).coerceAtLeast(0) },
                            onNext = { page = (safePage + 1).coerceAtMost(totalPages - 1) },
                        )
                    } else {
                        TelemetryChip(
                            text = stringResource(R.string.switcher_count, entries.size),
                            color = FujiColors.BrassBright,
                            accentBackground = FujiColors.BrassDim,
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            if (visibleEntries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(FujiColors.Surface)
                        .border(1.dp, FujiColors.Border, RoundedCornerShape(18.dp))
                        .padding(vertical = 26.dp, horizontal = 18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.switcher_empty),
                        color = FujiColors.TextSecondary,
                        fontSize = 13.5.sp,
                    )
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    visibleEntries.forEach { entry ->
                        val profile = CameraModel.identify(entry.name)
                        val (badgeRes, badgeEmerald) = when {
                            entry.active && CameraPhotos.active -> R.string.switcher_badge_wifi to true
                            entry.active && entry.connected -> R.string.switcher_badge_ble to true
                            entry.active -> R.string.switcher_badge_active to false
                            entry.nearby -> R.string.switcher_badge_online to true
                            else -> R.string.switcher_badge_offline to false
                        }
                        val meta = buildList {
                            if (entry.hasSavedWifi) add(resources.getString(R.string.switcher_wifi_cached))
                            if (entry.lastSeenMs > 0L) {
                                val ago = DateUtils.getRelativeTimeSpanString(
                                    entry.lastSeenMs,
                                    System.currentTimeMillis(),
                                    DateUtils.MINUTE_IN_MILLIS,
                                    DateUtils.FORMAT_ABBREV_RELATIVE,
                                )
                                add(resources.getString(R.string.switcher_last_seen, ago))
                            }
                        }.joinToString(" · ").ifEmpty { resources.getString(R.string.switcher_never_connected) }

                        TactileSurface(
                            onClick = {
                                if (!entry.active) {
                                    FujifilmCamera.switchCamera(context, entry.address, entry.name, enable = true, auto = false)
                                    onSwitched(entry.name)
                                }
                                onDismiss()
                            },
                            cornerRadius = 18.dp,
                            backgroundColor = if (entry.active) FujiColors.SurfaceElevated else FujiColors.Surface,
                            borderColor = if (entry.active) FujiColors.Emerald else FujiColors.Border,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(52.dp)
                                        .clip(RoundedCornerShape(13.dp))
                                        .background(FujiColors.Void)
                                        .border(0.8.dp, FujiColors.Border, RoundedCornerShape(13.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        painter = painterResource(profile.heroRes),
                                        contentDescription = entry.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.size(52.dp),
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.name,
                                        color = FujiColors.TextPrimary,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = profile.specLabel,
                                        color = if (entry.active) FujiColors.Emerald else FujiColors.Brass,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.sp,
                                        letterSpacing = 0.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = meta,
                                        color = FujiColors.TextMuted,
                                        fontSize = 11.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                TelemetryChip(
                                    text = stringResource(badgeRes),
                                    color = if (badgeEmerald) FujiColors.Emerald else FujiColors.TextSecondary,
                                    accentBackground = if (badgeEmerald) FujiColors.EmeraldDim else null,
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(FujiColors.Surface)
                    .border(1.dp, FujiColors.Border, RoundedCornerShape(16.dp)),
            ) {
                CleanToggleRow(
                    title = stringResource(R.string.camera_auto_switch),
                    checked = autoSwitch,
                    onCheckedChange = { checked ->
                        autoSwitch = checked
                        prefs.autoSwitchCamera = checked
                        FujifilmCamera.watch(context)
                    },
                )
            }

            Spacer(Modifier.height(12.dp))

            TactileSurface(
                onClick = {
                    onDismiss()
                    onManageDevices()
                },
                cornerRadius = 15.dp,
                backgroundColor = FujiColors.SurfaceElevated,
                borderColor = FujiColors.BorderBright,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(FujiIcons.Sliders, contentDescription = null, tint = FujiColors.TextPrimary, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.switcher_manage),
                        color = FujiColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

private fun buildSwitcherEntries(context: Context, prefs: Prefs): List<MultiCameraPolicy.SwitcherEntry> {
    val activeAddr = MultiCameraPolicy.normalizeAddress(prefs.cameraAddress)
    val pairedDevices = FujifilmCamera.pairedDevices(context)
    val candidates = pairedDevices.filter { device ->
        FujifilmNames.looksLikeCamera(FujifilmCamera.name(device)) ||
            MultiCameraPolicy.normalizeAddress(device.address) == activeAddr
    }
    return MultiCameraPolicy.orderSwitcherEntries(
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
        },
    )
}

/**
 * GPS & Clock Telemetry Modal (opened from Hub Status tile).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelemetryModal(
    stateTick: Int,
    onOpenSettings: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val prefs = remember(context) { Prefs(context) }
    var waking by remember { mutableStateOf(false) }

    val telemetry = remember(stateTick) { CameraLinkService.instance?.telemetry() }
    val connected = telemetry?.connected == true
    if (connected && waking) waking = false
    val paired = prefs.cameraAddress.isNotEmpty()
    val syncing = telemetry?.syncing == true

    val zoneLabel = remember(stateTick) {
        val zone = TimeZone.getDefault()
        val offset = zone.getOffset(System.currentTimeMillis()) / 60_000
        val sign = if (offset < 0) "-" else "+"
        String.format(Locale.US, "UTC%s%02d:%02d · %s", sign, abs(offset) / 60, abs(offset) % 60, zone.id)
    }

    val lastSyncText = remember(stateTick, telemetry) {
        val ts = telemetry?.lastSyncMs ?: 0L
        if (ts == 0L) {
            resources.getString(R.string.telemetry_never)
        } else {
            val formatted = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(ts))
            resources.getString(
                if (telemetry?.lastSyncHadLocation == true) R.string.telemetry_last_sync else R.string.telemetry_last_sync_time_only,
                formatted,
            )
        }
    }

    val fix = telemetry?.lastFix
    val blocked = telemetry?.blockedMessageRes
    val gpsValue = when {
        !prefs.cameraGeoEnabled -> "—"
        fix != null -> String.format(Locale.US, "%.5f, %.5f", fix.latitude, fix.longitude)
        else -> stringResource(R.string.telemetry_no_fix)
    }
    val gpsDetail = when {
        !prefs.cameraGeoEnabled -> stringResource(R.string.telemetry_geo_off)
        fix != null -> {
            val accuracy = if (fix.hasAccuracy()) fix.accuracy.roundToInt() else 0
            val source = (fix.provider ?: "?").uppercase(Locale.US)
            val detail = stringResource(R.string.telemetry_accuracy, accuracy, source)
            blocked?.let { "$detail · ${stringResource(it)}" } ?: detail
        }
        else -> blocked?.let { stringResource(it) } ?: ""
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = FujiColors.SurfaceHero,
        contentColor = FujiColors.TextPrimary,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .width(38.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(FujiColors.BorderBright),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = prefs.cameraName.ifEmpty { stringResource(R.string.camera_default_name) },
                    color = FujiColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                val (badgeRes, emerald) = when {
                    !paired -> R.string.telemetry_badge_unpaired to false
                    connected -> R.string.telemetry_badge_ble to true
                    else -> R.string.telemetry_badge_offline to false
                }
                TelemetryChip(
                    text = stringResource(badgeRes),
                    color = if (emerald) FujiColors.Emerald else FujiColors.TextSecondary,
                    accentBackground = if (emerald) FujiColors.EmeraldDim else null,
                )
            }

            Spacer(Modifier.height(16.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(FujiColors.Surface)
                    .border(1.dp, FujiColors.Border, RoundedCornerShape(18.dp)),
            ) {
                TelemetryLine(
                    label = stringResource(R.string.telemetry_clock),
                    value = zoneLabel,
                    detail = lastSyncText,
                )
                HorizontalDivider(color = FujiColors.Border, thickness = 0.8.dp)
                TelemetryLine(
                    label = stringResource(R.string.telemetry_gps),
                    value = gpsValue,
                    detail = gpsDetail,
                    detailColor = if (blocked != null) FujiColors.Amber else FujiColors.TextSecondary,
                )
                HorizontalDivider(color = FujiColors.Border, thickness = 0.8.dp)
                TelemetryLine(
                    label = stringResource(R.string.telemetry_cycle),
                    value = if (prefs.cameraGeoEnabled) {
                        stringResource(R.string.telemetry_every, prefs.cameraGeoInterval)
                    } else {
                        stringResource(R.string.telemetry_manual_only)
                    },
                    detail = "",
                )
            }

            Spacer(Modifier.height(16.dp))

            val buttonLabel = when {
                !paired -> stringResource(R.string.telemetry_pair)
                connected && syncing -> stringResource(R.string.telemetry_syncing)
                connected -> stringResource(
                    if (prefs.cameraGeoEnabled) R.string.telemetry_sync_now else R.string.telemetry_sync_time_only,
                )
                waking -> stringResource(R.string.telemetry_waking)
                else -> stringResource(R.string.telemetry_wake)
            }
            FujiActionButton(
                text = buttonLabel,
                enabled = !(connected && syncing),
                icon = FujiIcons.Gps,
                height = 52.dp,
                cornerRadius = 16.dp,
                onClick = {
                    val service = CameraLinkService.instance
                    when {
                        !paired -> {
                            onDismiss()
                            onOpenSettings()
                        }
                        service?.telemetry()?.connected == true -> {
                            service.syncNow { onRefresh() }
                        }
                        else -> {
                            waking = true
                            FujifilmCamera.refresh(context)
                            CameraLinkService.start(context)
                            CameraLinkService.instance?.wakeNow()
                            onRefresh()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun TelemetryLine(
    label: String,
    value: String,
    detail: String,
    detailColor: Color = FujiColors.TextSecondary,
) {
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            text = label,
            color = FujiColors.TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            letterSpacing = 0.8.sp,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = value,
            color = FujiColors.TextPrimary,
            fontFamily = FontFamily.Monospace,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (detail.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = detail,
                color = detailColor,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * ND Filter Long-Exposure Calculator Modal (writes directly to Bulb duration).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NdCalculatorModal(
    initialBaseIdx: Int,
    initialStopIdx: Int,
    onApplyBulbSeconds: (bulbSec: Int, baseIdx: Int, stopIdx: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val view = LocalView.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var baseIdx by remember { mutableIntStateOf(initialBaseIdx.coerceIn(0, NdCalculator.BASE_SPEEDS.lastIndex)) }
    var stopIdx by remember { mutableIntStateOf(initialStopIdx.coerceIn(0, NdCalculator.ND_STOPS.lastIndex)) }

    val base = NdCalculator.BASE_SPEEDS[baseIdx]
    val nd = NdCalculator.ND_STOPS[stopIdx]
    val rawSec = NdCalculator.exposureSeconds(base.seconds, nd.stops)
    val bulbSec = NdCalculator.bulbSeconds(base.seconds, nd.stops)
    val capped = rawSec > ShutterSequence.MAX_EXPOSURE_SEC

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = FujiColors.SurfaceHero,
        contentColor = FujiColors.TextPrimary,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .width(38.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(FujiColors.BorderBright),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.pro_nd_title),
                    color = FujiColors.TextPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                )
                TelemetryChip(
                    text = stringResource(R.string.pro_nd_stops, nd.stops),
                    color = FujiColors.BrassBright,
                    accentBackground = FujiColors.BrassDim,
                )
            }

            Spacer(Modifier.height(16.dp))

            // Monospace Result Display
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(FujiColors.Surface)
                    .border(1.dp, FujiColors.Border, RoundedCornerShape(18.dp))
                    .padding(vertical = 18.dp, horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = NdCalculator.formatExposure(bulbSec),
                        color = FujiColors.EmeraldBright,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            if (capped) R.string.pro_nd_result_capped else R.string.pro_nd_result,
                            base.label,
                            nd.label,
                            NdCalculator.formatExposure(bulbSec),
                        ),
                        color = FujiColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            SectionCaption(stringResource(R.string.pro_nd_base))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NdCalculator.BASE_SPEEDS.forEachIndexed { idx, item ->
                    val selected = idx == baseIdx
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) FujiColors.EmeraldDim else FujiColors.Surface)
                            .border(
                                1.dp,
                                if (selected) FujiColors.Emerald else FujiColors.Border,
                                RoundedCornerShape(12.dp),
                            )
                            .clickable {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                baseIdx = idx
                            }
                            .padding(horizontal = 13.dp, vertical = 9.dp),
                    ) {
                        Text(
                            text = item.label,
                            color = if (selected) FujiColors.EmeraldBright else FujiColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            SectionCaption(stringResource(R.string.pro_label_nd_filter))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NdCalculator.ND_STOPS.forEachIndexed { idx, item ->
                    val selected = idx == stopIdx
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) FujiColors.BrassDim else FujiColors.Surface)
                            .border(
                                1.dp,
                                if (selected) FujiColors.Brass else FujiColors.Border,
                                RoundedCornerShape(12.dp),
                            )
                            .clickable {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                stopIdx = idx
                            }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                    ) {
                        Text(
                            text = item.label,
                            color = if (selected) FujiColors.BrassBright else FujiColors.TextPrimary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            Spacer(Modifier.height(20.dp))

            FujiActionButton(
                text = stringResource(R.string.pro_nd_fill),
                icon = FujiIcons.Check,
                height = 52.dp,
                cornerRadius = 16.dp,
                onClick = {
                    onApplyBulbSeconds(bulbSec, baseIdx, stopIdx)
                    onDismiss()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
