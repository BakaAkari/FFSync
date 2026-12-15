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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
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
 * Minimalist Fujifilm Camera Hub (Tab 0) — matches Lumix Link's calm, zero-clutter,
 * non-scrolling single-screen layout:
 * 1. Hardware Hero Card (body silhouette + EBC coating + metallic rim + live telemetry chips)
 * 2. Primary Wi-Fi Sync / Connect CTA (or instant Gallery / Disconnect jump deck when live)
 * 3. Three precision tiles: Gallery (tap browse / long-press sync), Status (GPS & Clock), Trash
 * 4. Single clean toggle card: Background Auto-Link
 */
@Composable
fun FujiHubScreen(
    stateTick: Int,
    recent: RecentPhotosSnapshot,
    tilt: DeviceTilt,
    shaderTime: Float,
    onOpenSwitcher: () -> Unit,
    onOpenTelemetry: () -> Unit,
    onOpenGallery: (directSync: Boolean) -> Unit,
    onOpenTrash: () -> Unit,
    onPrimaryWifiAction: () -> Unit,
    onConnectWifiDirectly: () -> Unit,
    onToggleBackgroundLink: (Boolean) -> Unit,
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

    val chips = buildList {
        if (bleReady) add(Triple("BLE", FujiColors.Emerald, true))
        if (wifiJoined) add(Triple("WI-FI", FujiColors.Emerald, true))
        if (prefs.cameraGeoEnabled && bleReady) add(Triple(geoLabel, FujiColors.Emerald, true))
        add(Triple(formatLabel, if (prefs.cameraRaw) FujiColors.BrassBright else FujiColors.TextSecondary, false))
    }

    // Strict zero-vertical-scroll layout matching Lumix Link HubScreen rhythm
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp)
            .padding(top = 8.dp, bottom = 104.dp),
    ) {
        // 1. Hardware Hero Showcase Card (AGSL EBC Coating + Tilt-Reactive Metallic Rim)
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
                    glow = if (linked) 0.62f else 0.34f,
                    tilt = tilt,
                    time = shaderTime,
                )
                .clickable(onClick = onOpenSwitcher),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 216.dp, max = 252.dp)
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
                                0f to Color(0xDC0B0D12),
                                0.52f to Color(0x880B0D12),
                                1f to Color.Transparent,
                            ),
                        ),
                )

                // Top-left camera nameplate & live status (pure Lumix geometry, no corner badges)
                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 22.dp, top = 24.dp, end = 128.dp),
                ) {
                    Text(
                        text = displayName,
                        color = FujiColors.TextPrimary,
                        fontSize = 24.sp,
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
                                .size(7.5.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stateLine,
                            color = FujiColors.TextSecondary,
                            fontSize = 13.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Bottom-left live telemetry chips
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 16.dp),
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

            // Inline compact transfer progress strip inside hero card (zero extra scroll height)
            AnimatedVisibility(
                visible = importing != null || busy,
                enter = expandVertically(FujiMotion.spatialDefault()) + fadeIn(FujiMotion.effectsDefault()),
                exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 18.dp, bottom = 14.dp),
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
                            color = FujiColors.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp,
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
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    Spacer(Modifier.height(7.dp))
                    if (importing != null) {
                        val pct = (progress?.let(CameraTransfer::overallPercent)
                            ?: (importing.first * 100 / importing.second.coerceAtLeast(1))) / 100f
                        LinearProgressIndicator(
                            progress = { pct.coerceIn(0f, 1f) },
                            color = FujiColors.Emerald,
                            trackColor = FujiColors.SurfaceElevated,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(CircleShape),
                        )
                    } else {
                        LinearProgressIndicator(
                            color = FujiColors.Emerald,
                            trackColor = FujiColors.SurfaceElevated,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(CircleShape),
                        )
                    }
                }
            }

            // Instant jump deck inside hero when Wi-Fi session is active (exact Lumix pattern)
            AnimatedVisibility(
                visible = wifiJoined,
                enter = expandVertically(FujiMotion.spatialDefault()) + fadeIn(FujiMotion.effectsDefault()),
                exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FujiActionButton(
                        text = stringResource(R.string.hub_tile_gallery),
                        icon = FujiIcons.Gallery,
                        height = 48.dp,
                        cornerRadius = 15.dp,
                        tilt = tilt,
                        time = shaderTime,
                        onClick = { onOpenGallery(false) },
                        modifier = Modifier.weight(1f),
                    )
                    TactileSurface(
                        onClick = onPrimaryWifiAction,
                        cornerRadius = 15.dp,
                        backgroundColor = if (CameraPhotos.downloading) FujiColors.VermilionDim else FujiColors.SurfaceElevated,
                        borderColor = if (CameraPhotos.downloading) FujiColors.Vermilion.copy(alpha = 0.6f)
                        else FujiColors.BorderBright.copy(alpha = 0.7f),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (CameraPhotos.downloading) R.string.empty_action_stop else R.string.dock_disconnect,
                            ),
                            color = if (CameraPhotos.downloading) FujiColors.VermilionBright else FujiColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }

        // 2. Primary Connect / Sync CTA (hides smoothly when Wi-Fi jump deck is live)
        AnimatedVisibility(
            visible = !wifiJoined,
            enter = expandVertically(FujiMotion.spatialDefault()) + fadeIn(FujiMotion.effectsDefault()),
            exit = shrinkVertically(FujiMotion.spatialFast()) + fadeOut(FujiMotion.effectsFast()),
        ) {
            val directWifi = !bleReady && wifiReachable && !busy
            val primaryLabel = when {
                busy -> stringResource(R.string.status_connecting)
                directWifi -> stringResource(R.string.camera_wifi_connect)
                else -> stringResource(R.string.dock_sync)
            }
            FujiActionButton(
                text = primaryLabel,
                icon = FujiIcons.Wifi,
                enabled = !busy,
                height = 56.dp,
                cornerRadius = 18.dp,
                tilt = tilt,
                time = shaderTime,
                onClick = { if (directWifi) onConnectWifiDirectly() else onPrimaryWifiAction() },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp),
            )
        }

        // 3. Three Precision Secondary Tiles: Gallery / Status / Trash (exact Lumix 3-tile grid)
        val galleryLabel = if (recent.count > 0) {
            "${stringResource(R.string.hub_tile_gallery)} · ${recent.count}"
        } else {
            stringResource(R.string.hub_tile_gallery)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HubTileButton(
                label = galleryLabel,
                icon = FujiIcons.Gallery,
                onClick = { onOpenGallery(false) },
                onLongClick = { onOpenGallery(true) },
                modifier = Modifier.weight(1f),
            )
            HubTileButton(
                label = stringResource(R.string.hub_tile_status),
                icon = FujiIcons.Gps,
                onClick = onOpenTelemetry,
                modifier = Modifier.weight(1f),
            )
            HubTileButton(
                label = stringResource(R.string.hub_tile_trash),
                icon = FujiIcons.Trash,
                onClick = onOpenTrash,
                modifier = Modifier.weight(1f),
            )
        }

        // 4. Single Clean Toggle Card: Background Auto-Link (exact Lumix single-toggle rhythm)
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

        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun HubTileButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
) {
    TactileSurface(
        onClick = onClick,
        onLongClick = onLongClick,
        cornerRadius = 18.dp,
        backgroundColor = FujiColors.Surface,
        borderColor = FujiColors.Border,
        modifier = modifier.height(72.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 6.dp),
        ) {
            Icon(icon, contentDescription = label, tint = FujiColors.TextPrimary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.height(6.dp))
            Text(
                text = label,
                color = FujiColors.TextSecondary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
