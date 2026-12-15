package pl.mwgo.ffsync

import androidx.annotation.DrawableRes
import java.util.Locale

/**
 * Recognises a Fujifilm camera model from its Bluetooth or display name so the
 * studio home and multi-camera switcher show a matching body silhouette and
 * sensor specification plate. Pure Kotlin so every mapping is JVM-tested.
 */
object CameraModel {

    enum class BodyFamily(@get:DrawableRes val heroRes: Int) {
        GFX_SLR(R.drawable.art_gfx_hero),
        GFX_RANGEFINDER(R.drawable.art_rangefinder_hero),
        X100(R.drawable.art_x100_hero),
        XT_CLASSIC(R.drawable.art_xt_hero),
        XH_PRO(R.drawable.art_xh_hero),
        RANGEFINDER(R.drawable.art_rangefinder_hero),
        GENERIC(R.drawable.art_gfx_hero),
    }

    data class Profile(
        val family: BodyFamily,
        val specLabel: String,
    ) {
        @get:DrawableRes
        val heroRes: Int get() = family.heroRes
    }

    private val makerPrefix = Regex("^(FUJIFILM|FINEPIX)\\s+", RegexOption.IGNORE_CASE)
    private val trailingSerial = Regex("_[A-Za-z0-9]{4,}$")

    /**
     * Normalises a raw Bluetooth name (e.g. `"FUJIFILM GFX100S II"`, `"x-t5_1234"`)
     * into a compact uppercase token without spaces, hyphens or underscores
     * (`"GFX100SII"`, `"XT5"`).
     */
    internal fun normalizeToken(raw: String?): String {
        val stripped = raw.orEmpty()
            .trim()
            .replace(makerPrefix, "")
            .trim()
            .replace(trailingSerial, "")
        return stripped
            .uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9]+"), "")
    }

    fun identify(rawName: String?): Profile {
        val token = normalizeToken(rawName)
        if (token.isEmpty()) return Profile(BodyFamily.GENERIC, SPEC_GENERIC)

        // Medium format GFX series
        if (token.startsWith("GFX")) {
            return when {
                token.startsWith("GFX100RF") -> Profile(BodyFamily.GFX_RANGEFINDER, "MEDIUM FORMAT · 35MM F4 · 102MP")
                token.startsWith("GFX50R") -> Profile(BodyFamily.GFX_RANGEFINDER, "MEDIUM FORMAT · 44×33 · 51MP")
                token.startsWith("GFX100") -> Profile(BodyFamily.GFX_SLR, "MEDIUM FORMAT · 44×33 · 102MP")
                token.startsWith("GFX50") -> Profile(BodyFamily.GFX_SLR, "MEDIUM FORMAT · 44×33 · 51MP")
                else -> Profile(BodyFamily.GFX_SLR, "MEDIUM FORMAT · 44×33")
            }
        }

        // Fixed-lens X100 rangefinder series
        if (token.startsWith("X100")) {
            return when {
                token.startsWith("X100VI") -> Profile(BodyFamily.X100, "APS-C · 23MM F2 · 40MP")
                token.startsWith("X100V") -> Profile(BodyFamily.X100, "APS-C · 23MM F2 · 26MP")
                token.startsWith("X100F") -> Profile(BodyFamily.X100, "APS-C · 23MM F2 · 24MP")
                token.startsWith("X100T") || token.startsWith("X100S") -> Profile(BodyFamily.X100, "APS-C · 23MM F2 · 16MP")
                else -> Profile(BodyFamily.X100, "APS-C · 23MM F2")
            }
        }

        // Flagship gripped X-H and X-S series
        if (token.startsWith("XH") || token.startsWith("XS")) {
            return when {
                token.startsWith("XH2S") -> Profile(BodyFamily.XH_PRO, "APS-C · STACKED · 26MP")
                token.startsWith("XH2") -> Profile(BodyFamily.XH_PRO, "APS-C · X-TRANS V · 40MP")
                token.startsWith("XH1") -> Profile(BodyFamily.XH_PRO, "APS-C · X-TRANS III · 24MP")
                token.startsWith("XS20") || token.startsWith("XS10") -> Profile(BodyFamily.XH_PRO, "APS-C · X-TRANS IV · 26MP")
                else -> Profile(BodyFamily.XH_PRO, "APS-C · X SERIES")
            }
        }

        // Classic SLR-style dial X-T series
        if (token.startsWith("XT")) {
            return when {
                token.startsWith("XT50") || token.startsWith("XT5") -> Profile(BodyFamily.XT_CLASSIC, "APS-C · X-TRANS V · 40MP")
                token.startsWith("XT4") || token.startsWith("XT30") || token.startsWith("XT3") ->
                    Profile(BodyFamily.XT_CLASSIC, "APS-C · X-TRANS IV · 26MP")
                token.startsWith("XT200") || token.startsWith("XT20") || token.startsWith("XT2") || token.startsWith("XT100") ->
                    Profile(BodyFamily.XT_CLASSIC, "APS-C · 24MP")
                token.startsWith("XT10") || token.startsWith("XT1") -> Profile(BodyFamily.XT_CLASSIC, "APS-C · X-TRANS II · 16MP")
                else -> Profile(BodyFamily.XT_CLASSIC, "APS-C · X SERIES")
            }
        }

        // Flat-top rangefinder & compact interchangeable-lens series (X-Pro, X-E, X-M, X-A, X-Half)
        if (token.startsWith("XPRO") || token.startsWith("XE") || token.startsWith("XM") || token.startsWith("XA") || token.startsWith("XHALF") || token.startsWith("XHF")) {
            return when {
                token.startsWith("XE5") -> Profile(BodyFamily.RANGEFINDER, "APS-C · X-TRANS V · 40MP")
                token.startsWith("XPRO3") || token.startsWith("XE4") || token.startsWith("XM5") ->
                    Profile(BodyFamily.RANGEFINDER, "APS-C · X-TRANS IV · 26MP")
                token.startsWith("XPRO2") || token.startsWith("XE3") || token.startsWith("XA7") || token.startsWith("XA5") ->
                    Profile(BodyFamily.RANGEFINDER, "APS-C · 24MP")
                token.startsWith("XHALF") || token.startsWith("XHF") ->
                    Profile(BodyFamily.RANGEFINDER, "1-INCH · HALF-FRAME · 18MP")
                else -> Profile(BodyFamily.RANGEFINDER, "APS-C · RANGEFINDER")
            }
        }

        // Any other recognisable X-series body (X70, XF10, X30, ...)
        if (token.startsWith("X") && FujifilmNames.looksLikeCamera(rawName)) {
            return Profile(BodyFamily.RANGEFINDER, "FUJIFILM · X SERIES")
        }

        return Profile(BodyFamily.GENERIC, SPEC_GENERIC)
    }

    const val SPEC_GENERIC = "FUJIFILM · DIGITAL CAMERA"
}
