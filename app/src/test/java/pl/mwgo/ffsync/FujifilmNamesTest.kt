package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FujifilmNamesTest {

    @Test
    fun `fujifilm bodies are recognised by name`() {
        listOf("X-E5", "X-T50", "X-S20", "X-H2S", "X-Pro3", "X-M5", "X100VI", "GFX100S II", "x-t5_1234")
            .forEach { assertTrue(it, FujifilmNames.looksLikeCamera(it)) }
    }

    @Test
    fun `other devices are not`() {
        listOf(null, "", "Ford Focus", "Beoplay EX (Marcin)", "Xbox Wireless Controller", "EDIFIER STAX SPIRIT S5")
            .forEach { assertFalse(it.toString(), FujifilmNames.looksLikeCamera(it)) }
    }

    @Test
    fun `bodies naming the maker first are recognised`() {
        listOf("FUJIFILM GFX100S II", "FUJIFILM X-T5", "fujifilm x100vi", "FinePix X100")
            .forEach { assertTrue(it, FujifilmNames.looksLikeCamera(it)) }
    }

    @Test
    fun `phone name is sanitised to fuji's ascii terminal charset`() {
        assertEquals("OPPO-Find-N6", FujifilmNames.sanitizePhoneName("OPPO Find N6 卫星通信版", "PLP120"))
        assertEquals("Pixel-9-Pro", FujifilmNames.sanitizePhoneName("Pixel 9 Pro", "Pixel 9 Pro"))
        assertEquals("X_100-Pro.2026:1", FujifilmNames.sanitizePhoneName("X_100-Pro.2026:1", "PLP120"))
    }

    @Test
    fun `non-latin or blank phone name falls back to model then FFSync`() {
        assertEquals("PLP120", FujifilmNames.sanitizePhoneName("我的手机", "PLP120"))
        assertEquals("PLP120", FujifilmNames.sanitizePhoneName("我的手机 A", "PLP120"))
        assertEquals("FFSync", FujifilmNames.sanitizePhoneName("我的手机", "中文机型"))
        assertEquals("FFSync", FujifilmNames.sanitizePhoneName(null, null))
        assertEquals("FFSync", FujifilmNames.sanitizePhoneName("   ", ""))
    }

    @Test
    fun `phone name is capped to 26 ascii characters without trailing dash`() {
        val longName = "VeryLongDeviceNameThatExceedsTwentySixCharacters12345"
        val sanitized = FujifilmNames.sanitizePhoneName(longName, "PLP120")
        assertEquals(26, sanitized.length)
        assertEquals("VeryLongDeviceNameThatExce", sanitized)

        val dashAtBoundary = "ABCDEFGHIJKLMNOPQRSTUVWXYZ 12345"
        assertEquals("ABCDEFGHIJKLMNOPQRSTUVWXYZ", FujifilmNames.sanitizePhoneName(dashAtBoundary, "PLP120"))
    }
}
