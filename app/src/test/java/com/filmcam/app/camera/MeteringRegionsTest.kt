package com.filmcam.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 中心重点测光区域几何契约（12-06「成片过曝」层 2 的拍摄端修复）。
 *
 * 守三件事：① 区域永远以 active array 中心为心（横竖屏一致）；
 * ② 面积温和（默认边长一半 ≈ 1/4 面积，不是点屏那种小方块）；
 * ③ 尺寸非法时返回 null，让调用侧**不下发**，行为退回 HAL 默认而不是下发垃圾值。
 */
class MeteringRegionsTest {

    @Test
    fun `默认取中心四分之一面积且严格居中`() {
        // S25U 主摄 active array 形态（横）
        val r = MeteringRegions.centerWeighted(0, 0, 4080, 3060)!!
        assertEquals(2040, r[2])
        assertEquals(1530, r[3])
        assertEquals((4080 - 2040) / 2, r[0])
        assertEquals((3060 - 1530) / 2, r[1])
        // 中心点必须与 active array 中心重合
        assertEquals(4080 / 2, r[0] + r[2] / 2)
        assertEquals(3060 / 2, r[1] + r[3] / 2)
        // 面积占比 ≈ 1/4
        val area = r[2].toDouble() * r[3] / (4080.0 * 3060.0)
        assertTrue("面积占比 $area 应约等于 0.25", kotlin.math.abs(area - 0.25) < 0.01)
    }

    @Test
    fun `非零原点与竖屏都不改变中心`() {
        val r = MeteringRegions.centerWeighted(16, 32, 3000, 4000)!!
        assertEquals(16 + (3000 - 1500) / 2, r[0])
        assertEquals(32 + (4000 - 2000) / 2, r[1])
        assertEquals(1500, r[2])
        assertEquals(2000, r[3])
    }

    @Test
    fun `比例被钳在合法区间且不越出 active array`() {
        val tiny = MeteringRegions.centerWeighted(0, 0, 1000, 800, 0.001f)!!
        assertTrue(tiny[2] >= 1 && tiny[3] >= 1)
        val huge = MeteringRegions.centerWeighted(0, 0, 1000, 800, 9f)!!
        assertEquals(1000, huge[2])
        assertEquals(800, huge[3])
        assertEquals(0, huge[0])
        assertEquals(0, huge[1])
        // 任何比例都不能越界
        listOf(0.05f, 0.2f, 0.5f, 0.9f, 1f).forEach { f ->
            val r = MeteringRegions.centerWeighted(10, 20, 4000, 3000, f)!!
            assertTrue(r[0] >= 10 && r[1] >= 20)
            assertTrue(r[0] + r[2] <= 10 + 4000)
            assertTrue(r[1] + r[3] <= 20 + 3000)
        }
    }

    @Test
    fun `尺寸非法返回 null 不下发垃圾测光区`() {
        assertNull(MeteringRegions.centerWeighted(0, 0, 0, 3060))
        assertNull(MeteringRegions.centerWeighted(0, 0, 4080, 0))
        assertNull(MeteringRegions.centerWeighted(0, 0, -1, -1))
    }

    @Test
    fun `权重取 HAL 规范上限`() {
        assertEquals(1000, MeteringRegions.WEIGHT_MAX)
    }
}
