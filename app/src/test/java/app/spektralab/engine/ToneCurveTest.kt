package app.spektralab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** 末端影调曲线契约：单调保色高光展开 + 两端去青 + 不新增紫块/过曝。 */
class ToneCurveTest {

    private fun luma(r: Int, g: Int, b: Int): Float =
        0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun rgb(p: Int): IntArray = intArrayOf((p ushr 16) and 0xFF, (p ushr 8) and 0xFF, p and 0xFF)

    private fun sat(r: Int, g: Int, b: Int): Float {
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        return if (mx == 0) 0f else (mx - mn).toFloat() / mx
    }

    private fun isPurple(r: Int, g: Int, b: Int): Boolean =
        r - g > 14 && b - g > 14 && luma(r, g, b) >= 120f

    @Test
    fun `高光亮度映射严格单调且中灰不动白点展开`() {
        assertEquals(0f, ToneCurve.toneLuma(0f), 1e-6f)
        assertEquals(60f, ToneCurve.toneLuma(60f), 1e-6f)
        assertEquals(120f, ToneCurve.toneLuma(120f), 1e-6f)
        assertEquals(245f, ToneCurve.toneLuma(206f), 1e-6f)
        assertEquals(255f, ToneCurve.toneLuma(255f), 1e-6f)
        for (l in 1..255) {
            assertTrue("LUT 必须非递减 @$l", ToneCurve.toneLuma(l.toFloat()) >= ToneCurve.toneLuma((l - 1).toFloat()))
        }
        assertTrue(ToneCurve.toneLuma(190f) >= 200f)
        assertTrue(ToneCurve.toneLuma(200f) >= 220f)
    }

    @Test
    fun `中灰与暗部中灰不漂移`() {
        val p = ToneCurve.mapArgb((0xFF shl 24) or (100 shl 16) or (100 shl 8) or 100)
        assertEquals(0xFF, p ushr 24)
        val c = rgb(p)
        assertEquals(100, c[0])
        assertEquals(100, c[1])
        assertEquals(100, c[2])
    }

    @Test
    fun `高光展开到235左右且不裁到255`() {
        val p = ToneCurve.mapArgb((0xFF shl 24) or (205 shl 16) or (205 shl 8) or 205)
        val c = rgb(p)
        val l = luma(c[0], c[1], c[2])
        assertTrue("高光应展开至 >=232，实际 $l", l >= 232f)
        assertTrue("高光不应裁到 255，实际 $l", l <= 250f)
    }

    @Test
    fun `暗部去青去脏但不强推暖`() {
        val src = (10 shl 16) or (18 shl 8) or 19
        val c = rgb(ToneCurve.mapArgb(src))
        assertTrue("暗部青偏应大幅收敛，实际 ${c[0] - c[2]}", c[0] - c[2] > -3)
        assertTrue("暗部不应被推成明显暖色", c[0] - c[2] <= 2)
        assertTrue("暗部饱和度应下降", sat(c[0], c[1], c[2]) < sat(10, 18, 19))
    }

    @Test
    fun `亮部去青且保住色彩`() {
        val src = (188 shl 16) or (193 shl 8) or 193
        val c = rgb(ToneCurve.mapArgb(src))
        assertTrue("亮部青偏应收敛，实际 ${c[0] - c[2]}", abs(c[0] - c[2]) < 2)
        assertTrue("亮部不应溢出", maxOf(c[0], c[1], c[2]) <= 255)
    }

    @Test
    fun `中性灰与黑白卷不被染暖`() {
        for (v in intArrayOf(18, 60, 120, 190, 205)) {
            val c = rgb(ToneCurve.mapArgb((v shl 16) or (v shl 8) or v))
            assertEquals("中性灰 $v 不应出现色偏", 0, c[0] - c[2])
            assertEquals("中性灰 $v 不应出现色偏", 0, c[0] - c[1])
        }
    }

    @Test
    fun `高光强度按卷族分档`() {
        assertEquals(1f, ToneCurve.highlightStrengthFor("kodak_gold_200"), 1e-6f)
        assertEquals(1f, ToneCurve.highlightStrengthFor("kodak_portra_400"), 1e-6f)
        assertEquals(0.25f, ToneCurve.highlightStrengthFor("cinestill_800t"), 1e-6f)
        assertEquals(0.35f, ToneCurve.highlightStrengthFor("kodak_tri_x_400"), 1e-6f)
        assertEquals(0.35f, ToneCurve.highlightStrengthFor("ilford_hp5_plus_400"), 1e-6f)
        assertEquals(0f, ToneCurve.highlightStrengthFor("fujifilm_velvia_100"), 1e-6f)
        assertEquals(0f, ToneCurve.highlightStrengthFor("kodak_kodachrome_64"), 1e-6f)
        // 高白点卷降低强度后不应继续推高到 245+
        val hi = (205 shl 16) or (205 shl 8) or 205
        val cFull = rgb(ToneCurve.mapArgb(hi, 1f))
        val cSoft = rgb(ToneCurve.mapArgb(hi, 0.25f))
        val full = luma(cFull[0], cFull[1], cFull[2])
        val soft = luma(cSoft[0], cSoft[1], cSoft[2])
        assertTrue("CineStill 强度应显著低于默认强度", soft < full - 5f)
    }

    @Test
    fun `已暖像素不被额外推暖`() {
        val src = (200 shl 16) or (180 shl 8) or 160
        val c = rgb(ToneCurve.mapArgb(src))
        val before = 200 - 160
        assertTrue("已暖像素 R-B 不应显著增加", c[0] - c[2] <= before + 2)
    }

    @Test
    fun `去青策略不新增紫块`() {
        val samples = listOf(
            intArrayOf(188, 193, 193), intArrayOf(175, 185, 190),
            intArrayOf(120, 140, 165), intArrayOf(90, 100, 130),
            intArrayOf(10, 18, 19), intArrayOf(60, 80, 110),
            intArrayOf(200, 180, 160), intArrayOf(170, 150, 180),
        )
        for (s in samples) {
            val src = (s[0] shl 16) or (s[1] shl 8) or s[2]
            val c = rgb(ToneCurve.mapArgb(src))
            assertFalse("像素 ${s.toList()} 不应被推成紫块 ${c.toList()}",
                !isPurple(s[0], s[1], s[2]) && isPurple(c[0], c[1], c[2]))
        }
    }

    @Test
    fun `映射不改变整体亮度中位数`() {
        val mid = (95 shl 16) or (95 shl 8) or 95
        val c = rgb(ToneCurve.mapArgb(mid))
        assertTrue(abs(luma(c[0], c[1], c[2]) - 95f) < 1f)
    }
}
