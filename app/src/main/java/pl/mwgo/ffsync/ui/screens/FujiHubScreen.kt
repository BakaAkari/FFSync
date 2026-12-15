package pl.mwgo.ffsync.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.mwgo.ffsync.CameraAutoConnect
import pl.mwgo.ffsync.CameraLinkService
import pl.mwgo.ffsync.CameraModel
import pl.mwgo.ffsync.CameraPhotos
import pl.mwgo.ffsync.CameraTransfer
import pl.mwgo.ffsync.FujifilmCamera
import pl.mwgo.ffsync.Prefs
import pl.mwgo.ffsync.R
import pl.mwgo.ffsync.ui.components.CleanToggleRow
import pl.mwgo.ffsync.ui.components.FujiActionButton
import pl.mwgo.ffsync.ui.components.FujiIcons
import pl.mwgo.ffsync.ui.components.TactileSurface
import pl.mwgo.ffsync.ui.components.TelemetryChip
import pl.mwgo.ffsync.ui.shader.DeviceTilt
import pl.mwgo.ffsync.ui.shader.lensCoatingOverlay
import pl.mwgo.ffsync.ui.shader.metallicRimBorder
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiMotion

data class RecentPhotosSnapshot(
    val count: Int = 0,
    val thumbs: List<Bitmap> = emptyList(),
)

/**
 * Minimalist Fujifilm Camera Hub (Tab 0):
 * - Hero hardware card with active GFX/X body silhouette, EBC optical coating shader,
 *   tilt-reactive metallic rim, monospace spec plate, and live telemetry pills.
 * - Live transfer progress card (only shown when importing / joining Wi-Fi).
 * - Primary Wi-Fi Sync / Connect / Disconnect action.
 * - Recent 4-frame filmstrip card (tap to browse gallery, long-press to import).
 * - Three tactile utility tiles (Gallery, Pro Shutter, Trash) + clean auto-link toggle.
 */
@Composable
fun FujiHubScreen(
    stateTick: Int,
    recent: RecentPhotosSnapshot,
    tilt: DeviceTilt,
    shaderTime: Float,
    xappInstalled: Boolean,
    onOpenTelemetry: () -> Unit,
    onOpenGallery: (directSync: Boolean) -> Unit,
    onOpenShutterTab: () -> Unit,
    onOpenTrash: () -> Unit,
    onPrimaryWifiAction: () -> Unit,
    onConnectWifiDirectly: () -> Unit,
    onToggleBackgroundLink: (Boolean) -> Unit,
    onOpenXApp: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { Prefs(context) }

    val cameraName = remember(stateTick) { prefs.cameraName }
    val displayName = cameraName.ifEmpty { stringResource(R.string.camera_default_name) }
    val profile = remember(cameraName) { CameraModel.identify(cameraName) }
    val enabled = remember(stateTick) { prefs.cameraEnabled }
    val hasCamera = remember(stateTick) { prefs.cameraAddress.isNotEmpty() }

    val bleReady = remember(stateTick) { CameraLinkService.instance?.ready == true }
    val wifiJoined = remember(stateTick) { CameraPhotos.active }
    val photosState = remember(stateTick) { CameraPhotos.state }
    val importing = remember(stateTick) { CameraPhotos.importing?.takeUnless { CameraPhotos.reconnecting } }
    val progress = remember(stateTick) { CameraPhotos.progress }
    val busy = remember(stateTick) {
        photosState is CameraPhotos.State.Busy && (CameraPhotos.importing == null || CameraPhotos.reconnecting)
    }
    val wifiReachable = remember(stateTick) {
        FujifilmCamera.mayBeOnWifi(context) && FujifilmCamera.wifiVisible(context)
    }
    val linked = wifiJoined || bleReady
    val failed = photosState is CameraPhotos.State.Failed
    val searching = remember(stateTick) { CameraAutoConnect.searching }
    val cameraOn = remember(stateTick) { FujifilmCamera.isOn(context) }

    val dotColor by animateColorAsState(
        targetValue = when {
            linked -> FujiColors.Emerald
            busy || searching || cameraOn || CameraLinkService.running -> FujiColors.Amber
            failed -> FujiColors.Vermilion
            else -> FujiColors.TextMuted
        },
        animationSpec = FujiMotion.effectsFast(),
        label = "hubDot",
    )

    val stateLine = when {
        !hasCamera -> stringResource(R.string.camera_state_unchosen)
        !enabled -> stringResource(R.string.status_off)
        photosState is CameraPhotos.State.Failed -> photosState.reason
        wifiJoined -> stringResource(R.string.status_wifi)
        bleReady -> stringResource(R.string.status_bluetooth)
        cameraOn -> stringResource(R.string.camera_sync_connecting)
        searching -> stringResource(R.string.camera_state_searching)
        CameraLinkService.running -> stringResource(R.string.camera_sync_connecting)
        else -> stringResource(R.string.camera_state_disconnected)
    }

    val geoLabel = stringResource(R.string.chip_studio_geo)
    val formatLabel = stringResource(if (prefs.cameraRaw) R.string.chip_studio_raw else R.string.chip_studio_jpg)
    val cardLabel = stringResource(if (prefs.cameraDeleteAllowed) R.string.chip_studio_delete else R.string.chip_studio_protect)

    val chips = buildList {
        if (wifiJoined) add(Triple("WI-FI", FujiColors.Emerald, true))
        if (bleReady) add(Triple("BLE", FujiColors.Emerald, true))
        if (prefs.cameraGeoEnabled) add(Triple(geoLabel, FujiColors.Emerald, true))
        add(Triple(formatLabel, if (prefs.cameraRaw) FujiColors.BrassBright else FujiColors.TextSecondary, false))
        add(Triple(cardLabel, if (!prefs.cameraDeleteAllowed) FujiColors.TextSecondary else FujiColors.Amber, false))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(top = 6.dp, bottom = 108.dp),
    ) {
        // Hardware Hero Showcase Card (AGSL EBC Coating + Tilt-Reactive Metallic Rim)
        val heroShape = RoundedCornerShape(26.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(heroShape)
                .background(FujiColors.SurfaceHero)
                .metallicRimBorder(
                    cornerRadius = 26.dp,
                    strokeWidth = 1.25.dp,
                    rimColor = if (linked) FujiColors.Emerald else FujiColors.Brass,
                    glow = if (linked) 0.65f else 0.32f,
                    tilt = tilt,
                    time = shaderTime,
                )
                .clickable(onClick = onOpenTelemetry),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(248.dp)
                    .lensCoatingOverlay(tilt = tilt, time = shaderTime, linked = linked),
            ) {
                AnimatedContent(
                    targetState = profile.heroRes,
                    transitionSpec = {
                        fadeIn(FujiMotion.effectsDefault()) togetherWith fadeOut(FujiMotion.effectsFast())
                    },
                    label = "heroBodyCrossfade",
                    modifier = Modifier.fillMaxSize(),
                ) { resId ->
                    Image(
                        painter = painterResource(resId),
                        contentDescription = displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.horizontalGradient(
                                0f to Color(0xE0090B0F),
                                0.54f to Color(0x88090B0F),
                                1f to Color.Transparent,
                            ),
                        ),
                )

                // Top-right subtle telemetry cue
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 18.dp, end = 16.dp)
                        .clip(CircleShape)
                        .background(FujiColors.Glass)
                        .border(0.7.dp, FujiColors.GlassHighlight.copy(alpha = 0.14f), CircleShape)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.hero_telemetry_hint),
                        color = FujiColors.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        letterSpacing = 0.6.sp,
                    )
                }

                // Top-left camera nameplate & live status
                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 20.dp, top = 22.dp, end = 124.dp),
                ) {
                    Text(
                        text = displayName,
                        color = FujiColors.TextPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.3).sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = profile.specLabel,
                        color = FujiColors.BrassBright,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.7.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = stateLine,
                            color = FujiColors.TextSecondary,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Bottom-left monospace telemetry chips
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    chips.forEach { (label, color, emeraldBg) ->
                        TelemetryChip(
                            text = label,
                            color = color,
                            accentBackground = if (emeraldBg) FujiColors.EmeraldDim else null,
                        )
                    }
                }
            }

            // Offer direct saved Wi-Fi join when Bluetooth is offline but camera AP is visible
            val offerWifi = !bleReady && photosState !is CameraPhotos.State.Ready && !busy && wifiReachable
            AnimatedVisibility(
                visible = offerWifi,
                enter = expandVertically(FujiMotion.spatialDefault()) + fadeIn(FujiMotion.effectsDefault()),
                exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
            ) {
                Box(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
                    TactileSurface(
                        onClick = onConnectWifiDirectly,
                        cornerRadius = 14.dp,
                        backgroundColor = FujiColors.SurfaceElevated,
                        borderColor = FujiColors.Emerald.copy(alpha = 0.55f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(FujiIcons.Wifi, null, tint = FujiColors.EmeraldBright, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.camera_wifi_connect),
                                color = FujiColors.EmeraldBright,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }

        // Live Transfer Progress Card (only rendered while busy or actively importing)
        AnimatedVisibility(
            visible = importing != null || busy,
            enter = expandVertically(FujiMotion.spatialDefault()) + fadeIn(FujiMotion.effectsDefault()),
            exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(FujiColors.Surface)
                    .border(1.dp, FujiColors.Emerald.copy(alpha = 0.4f), RoundedCornerShape(18.dp))
                    .padding(horizontal = 16.dp, vertical = 13.dp),
            ) {
                val transferLabel = when {
                    importing != null -> progress?.let(CameraTransfer::describeWithEta)
                        ?: stringResource(R.string.photos_progress, importing.first + 1, importing.second)
                    photosState is CameraPhotos.State.Busy -> photosState.detail ?: stringResource(photosState.step)
                    else -> stringResource(R.string.status_connecting)
                }
                val speed = progress?.bytesPerSecond?.takeIf { it > 0 }?.let { "${CameraTransfer.megabytes(it)}/s" }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = transferLabel,
                        color = FujiColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (speed != null) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = speed,
                            color = FujiColors.EmeraldBright,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (importing != null) {
                    val pct = (progress?.let(CameraTransfer::overallPercent)
                        ?: (importing.first * 100 / importing.second.coerceAtLeast(1))) / 100f
                    LinearProgressIndicator(
                        progress = { pct.coerceIn(0f, 1f) },
                        color = FujiColors.Emerald,
                        trackColor = FujiColors.SurfaceElevated,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape),
                    )
                } else {
                    LinearProgressIndicator(
                        color = FujiColors.Emerald,
                        trackColor = FujiColors.SurfaceElevated,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape),
                    )
                }
            }
        }

        // Primary Hardware Action (Wi-Fi Sync / Stop / Disconnect)
        val primaryText = when {
            CameraPhotos.downloading -> stringResource(R.string.empty_action_stop)
            wifiJoined -> stringResource(R.string.dock_disconnect)
            busy -> stringResource(R.string.status_connecting)
            else -> stringResource(R.string.dock_sync)
        }
        val primaryDestructive = wifiJoined || CameraPhotos.downloading
        FujiActionButton(
            text = primaryText,
            destructive = primaryDestructive,
            icon = if (primaryDestructive) FujiIcons.Stop else FujiIcons.Wifi,
            enabled = !busy || CameraPhotos.downloading || wifiJoined,
            height = 56.dp,
            cornerRadius = 18.dp,
            tilt = tilt,
            time = shaderTime,
            onClick = onPrimaryWifiAction,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 16.dp),
        )

        // Recent Filmstrip Gallery Card (tap = Gallery, long-press = Direct Sync)
        TactileSurface(
            onClick = { onOpenGallery(false) },
            onLongClick = { onOpenGallery(true) },
            cornerRadius = 20.dp,
            backgroundColor = FujiColors.Surface,
            borderColor = FujiColors.Border,
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(FujiIcons.Gallery, null, tint = FujiColors.TextPrimary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(9.dp))
                        Text(
                            text = stringResource(R.string.shutter_browse_title),
                            color = FujiColors.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (recent.count > 0) {
                            Text(
                                text = pluralStringResource(R.plurals.photos_count, recent.count, recent.count),
                                color = FujiColors.TextSecondary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                            )
                            Spacer(Modifier.width(4.dp))
                        }
                        Icon(FujiIcons.ChevronRight, null, tint = FujiColors.TextMuted, modifier = Modifier.size(16.dp))
                    }
                }

                if (recent.thumbs.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        repeat(4) { idx ->
                            val bmp = recent.thumbs.getOrNull(idx)
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(1f)
                                        .clip(RoundedCornerShape(10.dp))
                                        .border(0.6.dp, FujiColors.Border, RoundedCornerShape(10.dp)),
                                )
                            } else {
                                Spacer(modifier = Modifier.weight(1f).aspectRatio(1f))
                            }
                        }
                    }
                }
            }
        }

        // Three precision utility tiles: Gallery / Pro Shutter / Trash
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HubTileButton(
                label = stringResource(R.string.hub_tile_gallery),
                icon = FujiIcons.Gallery,
                onClick = { onOpenGallery(false) },
                modifier = Modifier.weight(1f),
            )
            HubTileButton(
                label = stringResource(R.string.hub_tile_pro),
                icon = FujiIcons.Timer,
                onClick = onOpenShutterTab,
                modifier = Modifier.weight(1f),
            )
            HubTileButton(
                label = stringResource(R.string.hub_tile_trash),
                icon = FujiIcons.Trash,
                onClick = onOpenTrash,
                modifier = Modifier.weight(1f),
            )
        }

        // Single clean toggle card: Background Auto-Link
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(FujiColors.Surface)
                .border(1.dp, FujiColors.Border, RoundedCornerShape(18.dp)),
        ) {
            CleanToggleRow(
                title = stringResource(R.string.hub_bg_link),
                checked = enabled,
                onCheckedChange = onToggleBackgroundLink,
            )
        }

        // Optional compact XApp shortcut (only shown if FUJIFILM XApp is installed)
        if (xappInstalled) {
            TactileSurface(
                onClick = onOpenXApp,
                cornerRadius = 16.dp,
                backgroundColor = FujiColors.Surface,
                borderColor = FujiColors.Border,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .height(46.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(FujiIcons.External, null, tint = FujiColors.TextSecondary, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.shutter_open_xapp),
                        color = FujiColors.TextSecondary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun HubTileButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TactileSurface(
        onClick = onClick,
        cornerRadius = 18.dp,
        backgroundColor = FujiColors.Surface,
        borderColor = FujiColors.Border,
        modifier = modifier.height(70.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(icon, contentDescription = label, tint = FujiColors.TextPrimary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.height(6.dp))
            Text(
                text = label,
                color = FujiColors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}
