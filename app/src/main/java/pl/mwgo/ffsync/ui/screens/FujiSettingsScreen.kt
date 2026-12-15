package pl.mwgo.ffsync.ui.screens

import android.bluetooth.BluetoothDevice
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.mwgo.ffsync.BuildConfig
import pl.mwgo.ffsync.CameraModel
import pl.mwgo.ffsync.CameraTransfer
import pl.mwgo.ffsync.FujifilmCamera
import pl.mwgo.ffsync.FujifilmGeo
import pl.mwgo.ffsync.NearbyDiscovery
import pl.mwgo.ffsync.PhotoCacheManager
import pl.mwgo.ffsync.PhotoCachePolicy
import pl.mwgo.ffsync.Prefs
import pl.mwgo.ffsync.R
import pl.mwgo.ffsync.ui.components.CleanToggleRow
import pl.mwgo.ffsync.ui.components.FujiIcons
import pl.mwgo.ffsync.ui.components.SectionCaption
import pl.mwgo.ffsync.ui.components.TactileSurface
import pl.mwgo.ffsync.ui.components.TelemetryChip
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiMotion

data class SettingsState(
    val pairedDevices: List<BluetoothDevice> = emptyList(),
    val nearbyDevices: List<NearbyDiscovery.DiscoveredDevice> = emptyList(),
    val scanningNearby: Boolean = false,
    val showAllNearby: Boolean = false,
    val bondingAddress: String? = null,
    val bluetoothOn: Boolean = false,
    val hasBluetoothPerm: Boolean = false,
    val hasNotificationsPerm: Boolean = false,
    val hasLocationPerm: Boolean = false,
    val hasForegroundLocationOnly: Boolean = false,
    val hasCompanion: Boolean = false,
    val cacheStats: PhotoCacheManager.Stats? = null,
    val clearingCache: Boolean = false,
)

/**
 * Ultra-clean minimalist Fuji Link Settings (shared by ShutterActivity Tab 2 & CameraActivity).
 * Zero descriptive text walls — every setting is a crisp single-line control or monospace status pill.
 */
@Composable
fun FujiSettingsScreen(
    stateTick: Int,
    settings: SettingsState,
    bottomPadding: Dp = 108.dp,
    onSelectCamera: (BluetoothDevice) -> Unit,
    onToggleAutoSwitch: (Boolean) -> Unit,
    onToggleNearbyScan: () -> Unit,
    onToggleShowAllNearby: (Boolean) -> Unit,
    onPairNearby: (NearbyDiscovery.DiscoveredDevice) -> Unit,
    onToggleGeo: (Boolean) -> Unit,
    onSelectGeoInterval: (Int) -> Unit,
    onToggleRaw: (Boolean) -> Unit,
    onToggleFastList: (Boolean) -> Unit,
    onToggleGalleryFirst: (Boolean) -> Unit,
    onToggleGalleryAutoConnect: (Boolean) -> Unit,
    onToggleCameraDelete: (Boolean) -> Unit,
    onClearCache: () -> Unit,
    onRequestBluetooth: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestLocation: () -> Unit,
    onRequestCompanion: () -> Unit,
    onCopyDiagnostics: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val prefs = remember(context) { Prefs(context) }

    var autoSwitch by remember(stateTick) { mutableStateOf(prefs.autoSwitchCamera) }
    var geoEnabled by remember(stateTick) { mutableStateOf(prefs.cameraGeoEnabled) }
    var geoInterval by remember(stateTick) { mutableIntStateOf(prefs.cameraGeoInterval) }
    var rawEnabled by remember(stateTick) { mutableStateOf(prefs.cameraRaw) }
    var fastList by remember(stateTick) { mutableStateOf(prefs.cameraFastList) }
    var galleryFirst by remember(stateTick) { mutableStateOf(prefs.openGalleryFirst) }
    var galleryAutoConnect by remember(stateTick) { mutableStateOf(prefs.galleryAutoConnect) }
    var cameraDelete by remember(stateTick) { mutableStateOf(prefs.cameraDeleteAllowed) }
    val activeAddress = remember(stateTick) { prefs.cameraAddress }

    val visibleNearby = remember(settings.nearbyDevices, settings.showAllNearby) {
        NearbyDiscovery.visible(settings.nearbyDevices, settings.showAllNearby)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(top = 6.dp, bottom = bottomPadding),
    ) {
        // 1. Cameras & Multi-body Management
        SectionCaption(stringResource(R.string.section_camera))
        SettingsCard {
            if (settings.pairedDevices.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 18.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (settings.hasBluetoothPerm) R.string.nearby_none else R.string.nearby_bluetooth_off,
                        ),
                        color = FujiColors.TextSecondary,
                        fontSize = 13.sp,
                    )
                }
            } else {
                settings.pairedDevices.forEachIndexed { idx, device ->
                    val label = FujifilmCamera.name(device) ?: device.address
                    val selected = device.address.equals(activeAddress, ignoreCase = true)
                    val cached = prefs.wifiFor(device.address).isNotEmpty()
                    val profile = CameraModel.identify(label)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                onSelectCamera(device)
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(FujiColors.Void)
                                .border(
                                    1.dp,
                                    if (selected) FujiColors.Emerald else FujiColors.Border,
                                    RoundedCornerShape(11.dp),
                                ),
                        ) {
                            Image(
                                painter = painterResource(profile.heroRes),
                                contentDescription = label,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(44.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = label,
                                color = FujiColors.TextPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = profile.specLabel,
                                color = if (selected) FujiColors.Emerald else FujiColors.TextMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (cached) {
                            TelemetryChip(
                                text = "WI-FI",
                                color = FujiColors.BrassBright,
                                accentBackground = FujiColors.BrassDim,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(if (selected) FujiColors.Emerald else FujiColors.SurfaceElevated)
                                .border(
                                    1.dp,
                                    if (selected) FujiColors.Emerald else FujiColors.BorderBright,
                                    CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) {
                                Icon(FujiIcons.Check, null, tint = FujiColors.Void, modifier = Modifier.size(13.dp))
                            }
                        }
                    }
                    if (idx < settings.pairedDevices.lastIndex) {
                        SettingsDivider()
                    }
                }
            }
            SettingsDivider()
            CleanToggleRow(
                title = stringResource(R.string.camera_auto_switch),
                checked = autoSwitch,
                onCheckedChange = {
                    autoSwitch = it
                    onToggleAutoSwitch(it)
                },
            )
        }

        Spacer(Modifier.height(14.dp))

        // Nearby Unpaired BLE Scanner Card
        SettingsCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Icon(FujiIcons.Bluetooth, null, tint = FujiColors.Emerald, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(9.dp))
                    Text(
                        text = stringResource(R.string.nearby_title),
                        color = FujiColors.TextPrimary,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TelemetryChip(
                        text = stringResource(R.string.settings_all_devices),
                        color = if (settings.showAllNearby) FujiColors.BrassBright else FujiColors.TextMuted,
                        accentBackground = if (settings.showAllNearby) FujiColors.BrassDim else null,
                        onClick = { onToggleShowAllNearby(!settings.showAllNearby) },
                    )
                    TelemetryChip(
                        text = stringResource(if (settings.scanningNearby) R.string.nearby_stop else R.string.nearby_scan),
                        color = if (settings.scanningNearby) FujiColors.VermilionBright else FujiColors.EmeraldBright,
                        accentBackground = if (settings.scanningNearby) FujiColors.VermilionDim else FujiColors.EmeraldDim,
                        onClick = { if (settings.bondingAddress == null) onToggleNearbyScan() },
                    )
                }
            }

            AnimatedVisibility(
                visible = visibleNearby.isNotEmpty() || settings.scanningNearby,
                enter = expandVertically(FujiMotion.spatialDefault()) + fadeIn(FujiMotion.effectsDefault()),
                exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (settings.scanningNearby) {
                        LinearProgressIndicator(
                            color = FujiColors.Emerald,
                            trackColor = FujiColors.SurfaceElevated,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp),
                        )
                    } else {
                        SettingsDivider()
                    }
                    if (visibleNearby.isEmpty()) {
                        Text(
                            text = stringResource(
                                when {
                                    !settings.bluetoothOn || !settings.hasBluetoothPerm -> R.string.nearby_bluetooth_off
                                    settings.scanningNearby -> R.string.nearby_scanning
                                    settings.showAllNearby -> R.string.nearby_none_any
                                    else -> R.string.nearby_none
                                },
                            ),
                            color = FujiColors.TextMuted,
                            fontSize = 12.5.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    } else {
                        visibleNearby.forEachIndexed { idx, device ->
                            val pairing = device.address.equals(settings.bondingAddress, ignoreCase = true)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = device.name?.takeIf { it.isNotBlank() } ?: device.address,
                                        color = FujiColors.TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${device.address} · ${NearbyDiscovery.formatRssi(device.rssi)}",
                                        color = FujiColors.TextMuted,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 10.5.sp,
                                    )
                                }
                                TelemetryChip(
                                    text = stringResource(if (pairing) R.string.nearby_pairing else R.string.nearby_pair),
                                    color = FujiColors.EmeraldBright,
                                    accentBackground = FujiColors.EmeraldDim,
                                    onClick = { if (settings.bondingAddress == null) onPairNearby(device) },
                                )
                            }
                            if (idx < visibleNearby.lastIndex) SettingsDivider()
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        // 2. GPS & Clock + Photo Transfer Options
        SectionCaption(stringResource(R.string.section_camera_photos))
        SettingsCard {
            CleanToggleRow(
                title = stringResource(R.string.camera_geo_switch),
                checked = geoEnabled,
                onCheckedChange = {
                    geoEnabled = it
                    onToggleGeo(it)
                },
            )
            AnimatedVisibility(visible = geoEnabled) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.camera_geo_interval),
                        color = FujiColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                    FujifilmGeo.INTERVALS.forEach { sec ->
                        val active = sec == geoInterval
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) FujiColors.EmeraldDim else FujiColors.SurfaceElevated)
                                .border(1.dp, if (active) FujiColors.Emerald else FujiColors.Border, RoundedCornerShape(10.dp))
                                .clickable {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    geoInterval = sec
                                    onSelectGeoInterval(sec)
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = "${sec}s",
                                color = if (active) FujiColors.EmeraldBright else FujiColors.TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }
            SettingsDivider()
            CleanToggleRow(
                title = stringResource(R.string.camera_raw_switch),
                badge = "RAF",
                checked = rawEnabled,
                onCheckedChange = {
                    rawEnabled = it
                    onToggleRaw(it)
                },
            )
            SettingsDivider()
            CleanToggleRow(
                title = stringResource(R.string.camera_fast_list_switch),
                checked = fastList,
                onCheckedChange = {
                    fastList = it
                    onToggleFastList(it)
                },
            )
            SettingsDivider()
            CleanToggleRow(
                title = stringResource(R.string.camera_gallery_auto_connect_switch),
                checked = galleryAutoConnect,
                onCheckedChange = {
                    galleryAutoConnect = it
                    onToggleGalleryAutoConnect(it)
                },
            )
            SettingsDivider()
            CleanToggleRow(
                title = stringResource(R.string.camera_gallery_first_switch),
                checked = galleryFirst,
                onCheckedChange = {
                    galleryFirst = it
                    onToggleGalleryFirst(it)
                },
            )
            SettingsDivider()
            CleanToggleRow(
                title = stringResource(R.string.camera_delete_switch),
                checked = cameraDelete,
                onCheckedChange = {
                    cameraDelete = it
                    onToggleCameraDelete(it)
                },
            )
        }

        Spacer(Modifier.height(20.dp))

        // 3. Storage & 256MB LRU Cache Governance
        SectionCaption(stringResource(R.string.section_storage))
        SettingsCard {
            val stats = settings.cacheStats
            val hasCache = stats != null && (stats.fileCount > 0 || stats.totalBytes > 0L)
            val usageRatio = ((stats?.totalBytes ?: 0L).toFloat() / PhotoCachePolicy.MAX_IMAGE_CACHE_BYTES.toFloat()).coerceIn(0f, 1f)
            val summaryText = when {
                stats == null -> stringResource(R.string.cache_measuring)
                !hasCache -> stringResource(R.string.cache_empty)
                else -> pluralStringResource(
                    R.plurals.cache_summary,
                    stats.fileCount,
                    CameraTransfer.formatBytes(stats.totalBytes),
                    stats.fileCount,
                )
            }
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            text = stringResource(R.string.cache_title),
                            color = FujiColors.TextPrimary,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = summaryText,
                            color = FujiColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TactileSurface(
                        onClick = onClearCache,
                        enabled = hasCache && !settings.clearingCache,
                        cornerRadius = 12.dp,
                        backgroundColor = if (hasCache) FujiColors.VermilionDim else FujiColors.SurfaceElevated,
                        borderColor = if (hasCache) FujiColors.Vermilion.copy(alpha = 0.55f) else FujiColors.Border,
                        modifier = Modifier.height(36.dp),
                    ) {
                        Text(
                            text = stringResource(if (settings.clearingCache) R.string.cache_clearing else R.string.cache_clear),
                            color = if (hasCache) FujiColors.VermilionBright else FujiColors.TextMuted,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 14.dp),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { usageRatio },
                    color = if (usageRatio > 0.85f) FujiColors.Amber else FujiColors.Emerald,
                    trackColor = FujiColors.SurfaceElevated,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape),
                )
            }
        }

        Spacer(Modifier.height(20.dp))

        // 4. Compact Permissions Rack
        SectionCaption(stringResource(R.string.section_permissions))
        SettingsCard {
            PermissionRow(
                title = stringResource(R.string.permission_bluetooth_connect),
                granted = settings.hasBluetoothPerm,
                onClick = onRequestBluetooth,
            )
            SettingsDivider()
            PermissionRow(
                title = stringResource(R.string.permission_notifications),
                granted = settings.hasNotificationsPerm,
                onClick = onRequestNotifications,
            )
            SettingsDivider()
            PermissionRow(
                title = stringResource(R.string.permission_location),
                granted = settings.hasLocationPerm,
                partial = settings.hasForegroundLocationOnly && !settings.hasLocationPerm,
                onClick = onRequestLocation,
            )
            SettingsDivider()
            PermissionRow(
                title = stringResource(R.string.permission_companion),
                granted = settings.hasCompanion,
                actionLabel = stringResource(R.string.permission_companion_grant),
                onClick = onRequestCompanion,
            )
        }

        Spacer(Modifier.height(18.dp))

        // Quiet Diagnostics Copy Pill & Version Footer
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.app_version, BuildConfig.VERSION_NAME),
                color = FujiColors.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
            TactileSurface(
                onClick = onCopyDiagnostics,
                cornerRadius = 12.dp,
                backgroundColor = FujiColors.Surface,
                borderColor = FujiColors.Border,
                modifier = Modifier.height(34.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp),
                ) {
                    Icon(FujiIcons.Copy, null, tint = FujiColors.TextSecondary, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.diagnostics_copy),
                        color = FujiColors.TextSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(FujiColors.Surface)
            .border(1.dp, FujiColors.Border, RoundedCornerShape(20.dp)),
    ) {
        content()
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        color = FujiColors.Border,
        thickness = 0.8.dp,
        modifier = Modifier.padding(horizontal = 16.dp),
    )
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    onClick: () -> Unit,
    partial: Boolean = false,
    actionLabel: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            color = FujiColors.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f).padding(end = 10.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val label = when {
            granted -> stringResource(R.string.permission_granted)
            partial -> stringResource(R.string.permission_grant)
            else -> actionLabel ?: stringResource(R.string.permission_grant)
        }
        TelemetryChip(
            text = label,
            color = when {
                granted -> FujiColors.Emerald
                partial -> FujiColors.Amber
                else -> FujiColors.BrassBright
            },
            accentBackground = when {
                granted -> FujiColors.EmeraldDim
                partial -> FujiColors.AmberDim
                else -> FujiColors.BrassDim
            },
        )
    }
}
