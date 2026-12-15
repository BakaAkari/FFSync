package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraModelTest {

    @Test
    fun `gfx slr bodies match gfx hero and medium format specs`() {
        listOf("GFX100S II", "FUJIFILM GFX100S II", "GFX100 II", "GFX100S", "GFX100_A1B2").forEach { name ->
            val profile = CameraModel.identify(name)
            assertEquals(name, CameraModel.BodyFamily.GFX_SLR, profile.family)
            assertEquals(name, R.drawable.art_gfx_hero, profile.heroRes)
            assertEquals(name, "MEDIUM FORMAT · 44×33 · 102MP", profile.specLabel)
        }
        val gfx50s = CameraModel.identify("GFX50S II")
        assertEquals(CameraModel.BodyFamily.GFX_SLR, gfx50s.family)
        assertEquals("MEDIUM FORMAT · 44×33 · 51MP", gfx50s.specLabel)
    }

    @Test
    fun `gfx rangefinder bodies match flat-top rangefinder hero`() {
        val rf = CameraModel.identify("FUJIFILM GFX100RF")
        assertEquals(CameraModel.BodyFamily.GFX_RANGEFINDER, rf.family)
        assertEquals(R.drawable.art_rangefinder_hero, rf.heroRes)
        assertEquals("MEDIUM FORMAT · 35MM F4 · 102MP", rf.specLabel)

        val gfx50r = CameraModel.identify("GFX 50R")
        assertEquals(CameraModel.BodyFamily.GFX_RANGEFINDER, gfx50r.family)
        assertEquals("MEDIUM FORMAT · 44×33 · 51MP", gfx50r.specLabel)
    }

    @Test
    fun `x100 series bodies match x100 hero and exact megapixel specs`() {
        val vi = CameraModel.identify("X100VI")
        assertEquals(CameraModel.BodyFamily.X100, vi.family)
        assertEquals(R.drawable.art_x100_hero, vi.heroRes)
        assertEquals("APS-C · 23MM F2 · 40MP", vi.specLabel)

        val v = CameraModel.identify("fujifilm x100v")
        assertEquals(CameraModel.BodyFamily.X100, v.family)
        assertEquals("APS-C · 23MM F2 · 26MP", v.specLabel)

        val f = CameraModel.identify("FinePix X100F")
        assertEquals(CameraModel.BodyFamily.X100, f.family)
        assertEquals("APS-C · 23MM F2 · 24MP", f.specLabel)
    }

    @Test
    fun `x-t series bodies match classic dial hero`() {
        listOf("X-T5", "x-t5_1234", "FUJIFILM X-T50").forEach { name ->
            val profile = CameraModel.identify(name)
            assertEquals(name, CameraModel.BodyFamily.XT_CLASSIC, profile.family)
            assertEquals(name, R.drawable.art_xt_hero, profile.heroRes)
            assertEquals(name, "APS-C · X-TRANS V · 40MP", profile.specLabel)
        }
        val xt4 = CameraModel.identify("X-T4")
        assertEquals(CameraModel.BodyFamily.XT_CLASSIC, xt4.family)
        assertEquals("APS-C · X-TRANS IV · 26MP", xt4.specLabel)

        val xt30ii = CameraModel.identify("X-T30 II")
        assertEquals(CameraModel.BodyFamily.XT_CLASSIC, xt30ii.family)
        assertEquals("APS-C · X-TRANS IV · 26MP", xt30ii.specLabel)
    }

    @Test
    fun `x-h and x-s bodies match flagship grip hero`() {
        val xh2s = CameraModel.identify("X-H2S")
        assertEquals(CameraModel.BodyFamily.XH_PRO, xh2s.family)
        assertEquals(R.drawable.art_xh_hero, xh2s.heroRes)
        assertEquals("APS-C · STACKED · 26MP", xh2s.specLabel)

        val xh2 = CameraModel.identify("X-H2")
        assertEquals(CameraModel.BodyFamily.XH_PRO, xh2.family)
        assertEquals("APS-C · X-TRANS V · 40MP", xh2.specLabel)

        val xs20 = CameraModel.identify("X-S20")
        assertEquals(CameraModel.BodyFamily.XH_PRO, xs20.family)
        assertEquals("APS-C · X-TRANS IV · 26MP", xs20.specLabel)
    }

    @Test
    fun `x-pro, x-e and x-m bodies match rangefinder hero`() {
        val xe5 = CameraModel.identify("X-E5")
        assertEquals(CameraModel.BodyFamily.RANGEFINDER, xe5.family)
        assertEquals(R.drawable.art_rangefinder_hero, xe5.heroRes)
        assertEquals("APS-C · X-TRANS V · 40MP", xe5.specLabel)

        listOf("X-Pro3", "X-E4", "X-M5").forEach { name ->
            val profile = CameraModel.identify(name)
            assertEquals(name, CameraModel.BodyFamily.RANGEFINDER, profile.family)
            assertEquals(name, "APS-C · X-TRANS IV · 26MP", profile.specLabel)
        }
    }

    @Test
    fun `blank or unknown names fall back cleanly to generic profile`() {
        listOf(null, "", "   ", "My Phone").forEach { name ->
            val profile = CameraModel.identify(name)
            assertEquals(CameraModel.BodyFamily.GENERIC, profile.family)
            assertEquals(CameraModel.SPEC_GENERIC, profile.specLabel)
        }
    }
}
