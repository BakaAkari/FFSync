package pl.mwgo.ffsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.mwgo.ffsync.RegionMath.Box
import pl.mwgo.ffsync.RegionMath.IntBox

class RegionMathTest {

    /** A GFX100S II frame as the sensor saw it. */
    private val rawW = 11648
    private val rawH = 8736

    @Test
    fun `every orientation goes there and back`() {
        for (orientation in 1..8) {
            val (u, v) = RegionMath.rawToUpright(1000f, 200f, rawW, rawH, orientation)
            val (x, y) = RegionMath.uprightToRaw(u, v, rawW, rawH, orientation)
            assertEquals("orientation $orientation x", 1000f, x, 0.001f)
            assertEquals("orientation $orientation y", 200f, y, 0.001f)
        }
    }

    @Test
    fun `upright sizes swap only on the side`() {
        assertEquals(11648 to 8736, RegionMath.uprightSize(rawW, rawH, 1))
        assertEquals(11648 to 8736, RegionMath.uprightSize(rawW, rawH, 3))
        assertEquals(8736 to 11648, RegionMath.uprightSize(rawW, rawH, 6))
        assertEquals(8736 to 11648, RegionMath.uprightSize(rawW, rawH, 8))
    }

    @Test
    fun `upright corners land on the right corner of the file`() {
        val topLeft = Box(0f, 0f, 400f, 400f)
        assertEquals(Box(0f, 0f, 400f, 400f), RegionMath.uprightToRaw(topLeft, rawW, rawH, 1))
        // Turned half round: the upright top left is the file's bottom right.
        assertEquals(Box(11248f, 8336f, 11648f, 8736f), RegionMath.uprightToRaw(topLeft, rawW, rawH, 3))
        // Turned a quarter clockwise: the upright top left was the file's bottom left.
        assertEquals(Box(0f, 8336f, 400f, 8736f), RegionMath.uprightToRaw(topLeft, rawW, rawH, 6))
        // A quarter the other way: the file's top right.
        assertEquals(Box(11248f, 0f, 11648f, 400f), RegionMath.uprightToRaw(topLeft, rawW, rawH, 8))
    }

    @Test
    fun `out of bounds is clamped to whole pixels`() {
        assertEquals(IntBox(0, 0, 11, 6), RegionMath.clampOut(Box(-5f, -0.5f, 10.2f, 5.9f), 100, 100))
        assertEquals(IntBox(90, 90, 100, 100), RegionMath.clampOut(Box(90.4f, 90.6f, 140f, 120f), 100, 100))
        assertNull(RegionMath.clampOut(Box(120f, 0f, 140f, 10f), 100, 100))
    }

    @Test
    fun `sample sizes are powers of two never coarser than the screen`() {
        assertEquals(1, RegionMath.sampleSize(0.4f))
        assertEquals(1, RegionMath.sampleSize(1f))
        assertEquals(1, RegionMath.sampleSize(1.9f))
        assertEquals(2, RegionMath.sampleSize(2f))
        assertEquals(2, RegionMath.sampleSize(3.9f))
        assertEquals(4, RegionMath.sampleSize(4.2f))
    }

    @Test
    fun `zoomed in close on a GFX100S II frame reads every pixel`() {
        // The base is the frame cut by four, 2912 × 2184; 300 of its pixels across a 1200 pixel wide screen.
        val plan = RegionMath.plan(Box(1000f, 800f, 1300f, 1450f), 2912, 2184, rawW, rawH, 1, 1200, 2600)
        assertNotNull(plan)
        plan!!
        assertEquals(1, plan.sample)
        // Padded by 15 %: 45 base pixels each side, 180 of the file's.
        assertEquals(IntBox(3820, 2810, 5380, 6190), plan.raw)
        assertEquals(955f, plan.inBase.left, 0.01f)
        assertEquals(1345f, plan.inBase.right, 0.01f)
    }

    @Test
    fun `halfway in reads every other pixel`() {
        // 600 base pixels across 1200: two of the file's for each of the screen's.
        val plan = RegionMath.plan(Box(0f, 0f, 600f, 1300f), 2912, 2184, rawW, rawH, 1, 1200, 2600)!!
        assertEquals(2, plan.sample)
        assertEquals(0, plan.raw.left)
        assertEquals(0, plan.raw.top)
    }

    @Test
    fun `fitted to the screen the base is sharp enough`() {
        assertNull(RegionMath.plan(Box(0f, 0f, 2912f, 2184f), 2912, 2184, rawW, rawH, 1, 1200, 2600))
    }

    @Test
    fun `a frame shot upright maps back into the file on its side`() {
        // Orientation 6: the base is 2184 × 2912 upright; its top left corner zoomed in.
        val plan = RegionMath.plan(Box(0f, 0f, 300f, 600f), 2184, 2912, rawW, rawH, 6, 1200, 2400)!!
        assertEquals(1, plan.sample)
        // Upright top left was the file's bottom left.
        assertEquals(0, plan.raw.left)
        assertEquals(rawH, plan.raw.bottom)
        assertEquals(0f, plan.inBase.left, 0.01f)
        assertEquals(0f, plan.inBase.top, 0.01f)
        assertEquals(345f, plan.inBase.right, 0.01f)
        assertEquals(690f, plan.inBase.bottom, 0.01f)
    }

    @Test
    fun `orientations 3 and 8 come back to the same place on the base`() {
        for (orientation in listOf(3, 8)) {
            val (w, h) = if (orientation == 8) 2184 to 2912 else 2912 to 2184
            val visible = Box(500f, 500f, 800f, 900f)
            val plan = RegionMath.plan(visible, w, h, rawW, rawH, orientation, 1200, 1600)!!
            assertEquals(1, plan.sample)
            assertEquals(455f, plan.inBase.left, 0.01f)
            assertEquals(440f, plan.inBase.top, 0.01f)
            assertEquals(845f, plan.inBase.right, 0.01f)
            assertEquals(960f, plan.inBase.bottom, 0.01f)
        }
    }

    @Test
    fun `a huge region is sampled down to stay in memory`() {
        // A base cut by eight: two of the file's pixels to each of the screen's, 1380 × 1035 of them once read.
        val plan = RegionMath.plan(Box(0f, 0f, 300f, 225f), 1456, 1092, rawW, rawH, 1, 1200, 900, maxPixels = 1_000_000)!!
        assertEquals(4, plan.sample)
        assertTrue(plan.raw.width.toLong() / plan.sample * (plan.raw.height / plan.sample) <= 1_000_000)
    }

    @Test
    fun `nothing to plan without sizes`() {
        assertNull(RegionMath.plan(Box(0f, 0f, 10f, 10f), 0, 0, rawW, rawH, 1, 1200, 2600))
        assertNull(RegionMath.plan(Box(0f, 0f, 0f, 10f), 2912, 2184, rawW, rawH, 1, 1200, 2600))
    }
}
