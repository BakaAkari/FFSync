package pl.mwgo.ffsync

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.mwgo.ffsync.ui.SettingsController
import pl.mwgo.ffsync.ui.components.FujiIcons
import pl.mwgo.ffsync.ui.components.TactileSurface
import pl.mwgo.ffsync.ui.screens.FujiSettingsScreen
import pl.mwgo.ffsync.ui.shader.obsidianShaderBackground
import pl.mwgo.ffsync.ui.shader.rememberDeviceTilt
import pl.mwgo.ffsync.ui.shader.rememberShaderTime
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiLinkTheme

/**
 * Standalone Camera Settings screen (launched from Gallery / Intents),
 * backed by the exact same paginated zero-scroll Compose settings UI as ShutterActivity Tab 2.
 */
class CameraActivity : ScreenActivity() {

    private lateinit var controller: SettingsController
    private var stateTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        controller = SettingsController(this) { stateTick++ }
        val xappInstalled = packageManager.getLaunchIntentForPackage("com.fujifilm.xapp") != null

        setContent {
            FujiLinkTheme {
                val tilt = rememberDeviceTilt()
                val shaderTime by rememberShaderTime()

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .obsidianShaderBackground(
                            accent = FujiColors.Brass,
                            intensity = 0.30f,
                            tilt = tilt,
                            time = shaderTime,
                        ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .navigationBarsPadding(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TactileSurface(
                                onClick = { finish() },
                                cornerRadius = 13.dp,
                                backgroundColor = FujiColors.Surface,
                                borderColor = FujiColors.Border,
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(
                                    imageVector = FujiIcons.Back,
                                    contentDescription = stringResource(R.string.action_close),
                                    tint = FujiColors.TextPrimary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = stringResource(R.string.title_camera),
                                color = FujiColors.TextPrimary,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }

                        FujiSettingsScreen(
                            stateTick = stateTick,
                            settings = controller.state,
                            bottomPadding = 24.dp,
                            xappInstalled = xappInstalled,
                            onOpenXApp = { FujifilmCamera.openXApp(this@CameraActivity) },
                            onSelectCamera = controller::selectCamera,
                            onToggleAutoSwitch = controller::setAutoSwitch,
                            onToggleNearbyScan = controller::toggleNearbyScan,
                            onToggleShowAllNearby = controller::setShowAllNearby,
                            onPairNearby = controller::pairNearby,
                            onToggleGeo = controller::setGeoEnabled,
                            onSelectGeoInterval = controller::setGeoInterval,
                            onToggleRaw = controller::setRaw,
                            onToggleFastList = controller::setFastList,
                            onToggleGalleryFirst = controller::setGalleryFirst,
                            onToggleGalleryAutoConnect = controller::setGalleryAutoConnect,
                            onToggleCameraDelete = controller::setCameraDeleteAllowed,
                            onClearCache = controller::clearImageCache,
                            onRequestBluetooth = controller::requestBluetooth,
                            onRequestNotifications = controller::requestNotifications,
                            onRequestLocation = controller::requestLocation,
                            onRequestCompanion = controller::requestCompanion,
                            onCopyDiagnostics = controller::copyDiagnostics,
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        FujifilmCamera.onCameraChanged = { _, _ ->
            controller.refresh()
            stateTick++
        }
        controller.onResume(autoScanNearby = true)
    }

    override fun onPause() {
        super.onPause()
        FujifilmCamera.onCameraChanged = null
        controller.onPause()
        CameraAutoConnect.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.onDestroy()
    }
}
