package com.filmcam.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 直闪目标统一收口（2027-01-01 19:55~19:57 真机 6 张，roll_1798804520694）。
 *
 * 该轮锚点 1800，成片反馈闭环判定 over×1 / dark×5、scale 推到 1.516，但乘子
 * 只乘 3600 安全帽 → 实际目标 900~1800 永远碰不到帽，闭环空转。更糟的是 TTL
 * 命中的 03/06 给出 targetP=900/989，比回退暗近 1EV：DNG p90 196/197（回退帧
 * 336~342），成片中心 mean 40/21，03 变剪影、06 近黑。
 *
 * 修法：命中目标不得低于同场景回退目标；同一闭环乘子作用到直闪目标，
 * 暗场可上探、亮场可回收，两端有护栏。
 */
class FlashTtlFinalizeTest {

    /** 03 号：ambProd=1748 flashProd=819 ratio=2.1 targetP=900, d=0.679 */
    private val hit03 = FlashTtl.solve(175, 0.009991324f, 82, 0.009991324f, 0.679f)!!

    /** 06 号：ambProd=2868 flashProd=989 ratio=2.9 targetP=989, d=0.626 */
    private val hit06 = FlashTtl.solve(287, 0.009991324f, 99, 0.009991324f, 0.626f)!!

    @Test
    fun `本轮两张差分命中的目标与日志一致`() {
        assertEquals(900f, hit03.targetProduct, 1f)
        assertEquals(989f, hit06.targetProduct, 1f)
        assertTrue(hit03.ratio >= FlashTtl.MIN_RATIO)
        assertTrue(hit06.ratio >= FlashTtl.MIN_RATIO)
    }

    @Test
    fun `命中目标不得低于同场景回退目标`() {
        val floor = FlashTtl.fallbackTargetProduct(175, 0.009991324f, 0.679f)
        assertEquals(FlashTtl.FALLBACK_ANCHOR_PRODUCT, floor, 0.5f)
        // 拍摄时进程刚重启，闭环 scale=1.0：命中帧应被托到锚点，与回退帧同亮度
        assertEquals(floor, FlashTtl.finalizeTargetProduct(hit03.targetProduct, floor, 1f), 0.5f)
        assertEquals(floor, FlashTtl.finalizeTargetProduct(hit06.targetProduct, floor, 1f), 0.5f)
        assertEquals(floor, FlashTtl.finalizeTargetProduct(floor, floor, 1f), 0.5f)
    }

    @Test
    fun `闭环顶格能真正上探 但距过曝线仍留一档`() {
        // 20:10~20:19 真机 13 张：硬顶 2100 把顶格 2729 砍回 2100，
        // 暗场黑衣帧连续 10 次判 dark 却再也上探不动
        val scale = Math.pow(2.0, 0.6).toFloat()
        assertTrue(scale > 1.5f)
        val hit = FlashTtl.finalizeTargetProduct(hit06.targetProduct, 1800f, scale)
        val fb = FlashTtl.finalizeTargetProduct(1800f, 1800f, scale)
        assertEquals(1800f * scale, hit, 1f)
        assertEquals(fb, hit, 0.5f)
        assertTrue("顶格要高于旧硬顶 2100", hit > 2600f)
        assertTrue("仍在硬顶之下", hit < FlashTtl.FEEDBACK_MAX_TARGET)
        // 距 vc87 实测主体过曝下界 5609 仍有 >=1EV（2729×2=5458）
        assertTrue(hit * 2f <= 5609f)
        assertTrue(FlashTtl.FEEDBACK_MAX_TARGET <= 3200f)
    }

    @Test
    fun `亮场景 over 回收有效但不会近黑`() {
        val low = FlashTtl.finalizeTargetProduct(1800f, 1800f, 0.5f)
        assertEquals(900f, low, 0.5f)
        assertTrue(low >= FlashTtl.MIN_PRODUCT)
        val mild = FlashTtl.finalizeTargetProduct(1800f, 1800f, 0.841f)
        assertTrue(mild in 1400f..1600f)
    }

    @Test
    fun `白天强光与极近距护栏不被闭环抬穿`() {
        // 室外 ISO25×1ms：回退按 amb×1.2 收回，闭环顶格也不许把它抬回 900
        val dayFloor = FlashTtl.fallbackTargetProduct(25, 0.001f, 0.5f)
        assertTrue(dayFloor < FlashTtl.FALLBACK_AMBIENT_TRUST_BELOW)
        assertEquals(dayFloor, FlashTtl.finalizeTargetProduct(dayFloor, dayFloor, 1.516f), 0.5f)
        // 0.20m 距离帽 1600，同样原样保留
        val nearFloor = FlashTtl.fallbackTargetProduct(250, 0.01f, 0.20f)
        assertEquals(1600f, nearFloor, 1f)
        assertEquals(nearFloor, FlashTtl.finalizeTargetProduct(nearFloor, nearFloor, 1.516f), 0.5f)
    }

    @Test
    fun `统一口径后当前闭环状态落在历史好片带`() {
        // 20:30:32 最后一次判定 over → corrEv=0.35、scale=1.275。
        // 命中/回退统一传 floorP 后，下一批所有帧都是 1800×1.275=2295，
        // 正好落在 19:40 轮实测好片 2102~2338 内，且远低于硬顶 3200。
        val scale = Math.pow(2.0, 0.35).toFloat()
        val p = FlashTtl.finalizeTargetProduct(1800f, 1800f, scale)
        assertTrue("p=$p", p in 2102f..2338f)
        assertTrue(p < FlashTtl.FEEDBACK_MAX_TARGET)
        // 差分诊断值 7553 若被直采会撞硬顶 3200：正是它不能参与决策的原因
        val diagOnly = FlashTtl.finalizeTargetProduct(7553f, 1800f, scale)
        assertEquals(FlashTtl.FEEDBACK_MAX_TARGET, diagOnly, 0.5f)
        assertTrue(p < diagOnly)
    }

    @Test
    fun `非法输入与越界乘子`() {
        assertEquals(0f, FlashTtl.finalizeTargetProduct(0f, 1800f, 1f), 0.001f)
        assertEquals(
            1800f * FlashTtl.FEEDBACK_MAX_SCALE,
            FlashTtl.finalizeTargetProduct(1800f, 1800f, 99f), 0.5f
        )
        assertEquals(900f, FlashTtl.finalizeTargetProduct(1800f, 1800f, -99f), 0.5f)
    }
}
