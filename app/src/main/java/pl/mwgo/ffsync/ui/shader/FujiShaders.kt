package pl.mwgo.ffsync.ui.shader

import android.content.Context
import android.graphics.RuntimeShader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import pl.mwgo.ffsync.ui.theme.FujiColors
import pl.mwgo.ffsync.ui.theme.FujiMotion

/**
 * Smoothly filtered normalized device tilt (-1..1 on X/Y), lifecycle-aware so
 * sensors unregister automatically when the app enters background.
 */
data class DeviceTilt(val x: Float = 0f, val y: Float = 0f)

@Composable
fun rememberDeviceTilt(): DeviceTilt {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var rawX by remember { mutableFloatStateOf(0f) }
    var rawY by remember { mutableFloatStateOf(0f) }

    DisposableEffect(context, lifecycleOwner) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                rawX = (-event.values[0] / 6.5f).coerceIn(-1f, 1f)
                rawY = ((event.values[1] - 5.2f) / 6.5f).coerceIn(-1f, 1f)
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        fun register() {
            if (sm != null && sensor != null) {
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
            }
        }
        fun unregister() {
            sm?.unregisterListener(listener)
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> register()
                Lifecycle.Event.ON_PAUSE -> unregister()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) register()

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            unregister()
        }
    }

    val smoothX by animateFloatAsState(rawX, FujiMotion.spatialDefault(), label = "tiltX")
    val smoothY by animateFloatAsState(rawY, FujiMotion.spatialDefault(), label = "tiltY")
    return DeviceTilt(smoothX, smoothY)
}

/** Shared continuous slow clock (0..62.83 rad) for subtle ambient optical breathing. */
@Composable
fun rememberShaderTime(): State<Float> {
    val transition = rememberInfiniteTransition(label = "shaderClock")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 62.83185f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 48_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shaderTime",
    )
}

/**
 * AGSL Shader 1: Deep Obsidian ambient field with ultra-subtle optical bloom
 * and classic analog silver-halide film grain. Shifts warmth smoothly with link state.
 */
private const val OBSIDIAN_MESH_AGSL = """
    uniform float2 iResolution;
    uniform float iTime;
    uniform float2 iTilt;
    uniform float3 iAccent;
    uniform float iIntensity;

    float hash(float2 p) {
        return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453123);
    }

    half4 main(float2 fragCoord) {
        float2 uv = fragCoord / max(iResolution, float2(1.0));
        float3 base = float3(0.038, 0.043, 0.053);

        float2 p1 = float2(0.76 + sin(iTime * 0.24) * 0.07 + iTilt.x * 0.10,
                           0.15 + cos(iTime * 0.19) * 0.06 + iTilt.y * 0.08);
        float2 p2 = float2(0.18 + cos(iTime * 0.17) * 0.08 - iTilt.x * 0.08,
                           0.85 + sin(iTime * 0.21) * 0.05 - iTilt.y * 0.06);

        float aspect = iResolution.y / max(iResolution.x, 1.0);
        float d1 = length((uv - p1) * float2(1.0, aspect));
        float d2 = length((uv - p2) * float2(1.0, aspect));

        float g1 = exp(-d1 * 2.65) * (0.12 + iIntensity * 0.09);
        float g2 = exp(-d2 * 3.15) * 0.07;

        float3 warmSlate = float3(0.17, 0.19, 0.24);
        float3 col = base + iAccent * g1 + warmSlate * g2;

        float grain = (hash(fragCoord + fract(iTime) * 100.0) - 0.5) * 0.015;
        col += grain;

        return half4(half3(clamp(col, 0.0, 1.0)), 1.0);
    }
"""

/**
 * AGSL Shader 2: Tilt-reactive brushed titanium & Fujifilm accent specular rim
 * for hardware hero cards, glass docks, and machined surfaces.
 */
private const val METALLIC_RIM_AGSL = """
    uniform float2 iResolution;
    uniform float2 iTilt;
    uniform float iTime;
    uniform float3 iRimColor;
    uniform float iGlow;

    half4 main(float2 fragCoord) {
        float2 uv = fragCoord / max(iResolution, float2(1.0));
        float2 centered = uv - 0.5;

        float angle = 0.65 + iTilt.x * 0.95 + sin(iTime * 0.45) * 0.18;
        float2 dir = float2(cos(angle), sin(angle));
        float sweep = dot(centered, dir);

        float spec1 = pow(max(0.0, 1.0 - abs(sweep - iTilt.y * 0.22) * 3.2), 3.0);
        float spec2 = pow(max(0.0, 1.0 - abs(sweep + 0.42) * 4.0), 4.0) * 0.55;

        float3 brushedSilver = float3(0.80, 0.83, 0.88);
        float3 baseStroke = float3(0.15, 0.18, 0.23);

        float3 col = baseStroke + brushedSilver * (spec1 * 0.56) + iRimColor * (spec2 * (0.55 + iGlow * 0.65));
        float alpha = clamp(0.45 + spec1 * 0.48 + spec2 * 0.35 + iGlow * 0.15, 0.0, 1.0);
        return half4(half3(clamp(col, 0.0, 1.0)), half(alpha));
    }
"""

/**
 * AGSL Shader 3: Fujinon Super EBC optical multi-layer anti-reflective coating sheen
 * (warm brass/amber to Fujinon emerald flare) over the active camera body showcase card.
 */
private const val EBC_LENS_COATING_AGSL = """
    uniform float2 iResolution;
    uniform float2 iTilt;
    uniform float iTime;
    uniform float iLinked;

    half4 main(float2 fragCoord) {
        float2 uv = fragCoord / max(iResolution, float2(1.0));
        float aspect = iResolution.x / max(iResolution.y, 1.0);

        float2 center = float2(0.73, 0.52);
        float2 d = (uv - center) * float2(aspect, 1.0);
        float r = length(d);

        float2 flarePos = center + float2(iTilt.x * 0.09, iTilt.y * 0.07);
        float flareDist = length((uv - flarePos) * float2(aspect, 1.0));

        float ring = exp(-pow((r - 0.35) * 14.0, 2.0));
        float innerFlare = exp(-flareDist * 5.2) * smoothstep(0.55, 0.10, r);

        float3 brassCoat = float3(0.84, 0.66, 0.42);
        float3 emeraldCoat = float3(0.02, 0.78, 0.56);
        float3 coat = mix(brassCoat, emeraldCoat, clamp(0.32 + iLinked * 0.52 + iTilt.x * 0.32, 0.0, 1.0));

        float sweep = exp(-pow((uv.x * 0.7 + uv.y * 0.5 - (0.72 + iTilt.x * 0.18 + sin(iTime * 0.3) * 0.04)) * 5.5, 2.0));

        float3 col = coat * (innerFlare * 0.22 + ring * 0.11) + float3(0.96, 0.97, 1.0) * (sweep * 0.065);
        float alpha = clamp(innerFlare * 0.30 + ring * 0.17 + sweep * 0.085, 0.0, 0.40);
        return half4(half3(col), half(alpha));
    }
"""

/** Full-screen Obsidian Studio GPU shader background (compiled once per Node; falls back below API 33). */
fun Modifier.obsidianShaderBackground(
    accent: Color,
    intensity: Float,
    tilt: DeviceTilt,
    time: Float,
): Modifier = this then ObsidianShaderElement(accent, intensity, tilt, time)

private data class ObsidianShaderElement(
    val accent: Color,
    val intensity: Float,
    val tilt: DeviceTilt,
    val time: Float,
) : ModifierNodeElement<ObsidianShaderNode>() {
    override fun create() = ObsidianShaderNode(accent, intensity, tilt, time)
    override fun update(node: ObsidianShaderNode) {
        node.accent = accent
        node.intensity = intensity
        node.tilt = tilt
        node.time = time
        node.invalidateDraw()
    }
    override fun InspectorInfo.inspectableProperties() { name = "obsidianShaderBackground" }
}

private class ObsidianShaderNode(
    var accent: Color,
    var intensity: Float,
    var tilt: DeviceTilt,
    var time: Float,
) : Modifier.Node(), DrawModifierNode {
    private val shader: RuntimeShader? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) RuntimeShader(OBSIDIAN_MESH_AGSL) else null

    override fun ContentDrawScope.draw() {
        val s = shader
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && s != null) {
            s.setFloatUniform("iResolution", size.width, size.height)
            s.setFloatUniform("iTime", time)
            s.setFloatUniform("iTilt", tilt.x, tilt.y)
            s.setFloatUniform("iAccent", accent.red, accent.green, accent.blue)
            s.setFloatUniform("iIntensity", intensity)
            drawRect(brush = ShaderBrush(s))
        } else {
            drawRect(FujiColors.Bg)
            drawRect(
                Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = 0.13f + intensity * 0.08f), FujiColors.Bg),
                    center = Offset(size.width * 0.78f, size.height * 0.15f),
                    radius = size.maxDimension * 0.85f,
                ),
            )
        }
        drawContent()
    }
}

/** Tilt-reactive AGSL metallic rim highlight drawn along rounded card borders (zero shader recompile). */
fun Modifier.metallicRimBorder(
    cornerRadius: Dp,
    strokeWidth: Dp = 1.2.dp,
    rimColor: Color = FujiColors.Brass,
    glow: Float = 0.35f,
    tilt: DeviceTilt = DeviceTilt(),
    time: Float = 0f,
): Modifier = this then MetallicRimElement(cornerRadius, strokeWidth, rimColor, glow, tilt, time)

private data class MetallicRimElement(
    val cornerRadius: Dp,
    val strokeWidth: Dp,
    val rimColor: Color,
    val glow: Float,
    val tilt: DeviceTilt,
    val time: Float,
) : ModifierNodeElement<MetallicRimNode>() {
    override fun create() = MetallicRimNode(cornerRadius, strokeWidth, rimColor, glow, tilt, time)
    override fun update(node: MetallicRimNode) {
        node.cornerRadius = cornerRadius
        node.strokeWidth = strokeWidth
        node.rimColor = rimColor
        node.glow = glow
        node.tilt = tilt
        node.time = time
        node.invalidateDraw()
    }
    override fun InspectorInfo.inspectableProperties() { name = "metallicRimBorder" }
}

private class MetallicRimNode(
    var cornerRadius: Dp,
    var strokeWidth: Dp,
    var rimColor: Color,
    var glow: Float,
    var tilt: DeviceTilt,
    var time: Float,
) : Modifier.Node(), DrawModifierNode {
    private val shader: RuntimeShader? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) RuntimeShader(METALLIC_RIM_AGSL) else null

    override fun ContentDrawScope.draw() {
        drawContent()
        val strokePx = strokeWidth.toPx()
        val radiusPx = cornerRadius.toPx()
        val s = shader
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && s != null) {
            s.setFloatUniform("iResolution", size.width, size.height)
            s.setFloatUniform("iTilt", tilt.x, tilt.y)
            s.setFloatUniform("iTime", time)
            s.setFloatUniform("iRimColor", rimColor.red, rimColor.green, rimColor.blue)
            s.setFloatUniform("iGlow", glow)
            drawRoundRect(
                brush = ShaderBrush(s),
                cornerRadius = CornerRadius(radiusPx, radiusPx),
                style = Stroke(width = strokePx),
            )
        } else {
            drawRoundRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.24f),
                        FujiColors.Border,
                        rimColor.copy(alpha = 0.35f + glow * 0.3f),
                    ),
                ),
                cornerRadius = CornerRadius(radiusPx, radiusPx),
                style = Stroke(width = strokePx),
            )
        }
    }
}

/** Fujinon Super EBC optical anti-reflective lens sheen overlay for the hardware hero card. */
fun Modifier.lensCoatingOverlay(
    tilt: DeviceTilt,
    time: Float,
    linked: Boolean,
): Modifier = this then LensCoatingElement(tilt, time, linked)

private data class LensCoatingElement(
    val tilt: DeviceTilt,
    val time: Float,
    val linked: Boolean,
) : ModifierNodeElement<LensCoatingNode>() {
    override fun create() = LensCoatingNode(tilt, time, linked)
    override fun update(node: LensCoatingNode) {
        node.tilt = tilt
        node.time = time
        node.linked = linked
        node.invalidateDraw()
    }
    override fun InspectorInfo.inspectableProperties() { name = "lensCoatingOverlay" }
}

private class LensCoatingNode(
    var tilt: DeviceTilt,
    var time: Float,
    var linked: Boolean,
) : Modifier.Node(), DrawModifierNode {
    private val shader: RuntimeShader? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) RuntimeShader(EBC_LENS_COATING_AGSL) else null

    override fun ContentDrawScope.draw() {
        drawContent()
        val s = shader
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && s != null) {
            s.setFloatUniform("iResolution", size.width, size.height)
            s.setFloatUniform("iTilt", tilt.x, tilt.y)
            s.setFloatUniform("iTime", time)
            s.setFloatUniform("iLinked", if (linked) 1f else 0f)
            drawRect(brush = ShaderBrush(s))
        }
    }
}
