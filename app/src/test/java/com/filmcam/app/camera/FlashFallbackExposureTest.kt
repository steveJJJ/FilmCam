package com.filmcam.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TTL 回退路径的直闪锚定曝光量（2027-01-01 19:40~19:43 真机 10 张）。
 *
 * 同房间 10 张直闪，TTL 差分 9 张失败（ratio≈1.0），全部走回退。实测好片只有两张：
 *  - 1798803646046/01：d=0.403m P_a=2568 → 旧回退 2102 → ISO253×8.4ms → 观感最好
 *  - 1798803646046/04：TTL 命中 targetP=2338 → ISO250×9.35ms → 观感同样最好
 * 其余因回退挂在 ALWAYS_FLASH 预览 AE 的环境量上，目标 510~1595 全线欠曝：
 *  - 02/03：819 / 1059 → 偏暗
 *  - 05/06：1503 / 1595（d≈0.55m）→ 主体欠曝 1.3EV
 *  - 07/08：510 / 512 → 近黑
 *  - 09/10：1299 / 1131 → 主体暗
 * 锚定后 10 张目标统一落在 2250（与两张好片同量级），不再随环境读数抖动。
 */
class FlashFallbackExposureTest {

    /** ISO·ms，对照日志里的 product */
    private fun p(iso: Int, sec: Float, d: Float?) = FlashTtl.fallbackTargetProduct(iso, sec, d)

    @Test
    fun `暗场十张全部锚定到已验证的好片曝光量`() {
        // (iso, sec) 取自 19:40~19:43 十张日志里的 ambIso×ambSec
        val cases = listOf(
            Triple(257, 0.009991324f, 0.403f),
            Triple(89, 0.009991324f, 0.380f),
            Triple(120, 0.009991324f, 0.357f),
            Triple(162, 0.009991324f, 0.542f),
            Triple(172, 0.009991324f, 0.557f),
            Triple(52, 0.009991324f, 0.636f),
            Triple(52, 0.009991324f, 0.690f),
            Triple(137, 0.009991324f, 0.598f),
            Triple(118, 0.009991324f, 0.626f)
        )
        for ((iso, sec, d) in cases) {
            val v = p(iso, sec, d)
            assertEquals("iso=$iso d=$d", FlashTtl.FALLBACK_ANCHOR_PRODUCT, v, 0.5f)
        }
        // 第二轮真机（19:49 8 张 P=2250）偏亮约 0.35EV，锚点回收到 1800
        assertTrue(FlashTtl.FALLBACK_ANCHOR_PRODUCT == 1800f)
    }

    @Test
    fun `白天强环境光按环境量收回防止过曝`() {
        // 室外 ISO 25 × 1ms = 25 ISO·ms：远低于锚点，且快门极短，必须跟着环境压回去
        val day = p(25, 0.001f, 0.5f)
        assertTrue("day=$day", day in 25f..40f)
        val day2 = p(100, 0.002f, 0.5f) // 200 ISO·ms，快门 2ms 仍属强光
        assertEquals(200f * 1.2f, day2, 1f)
    }

    @Test
    fun `HAL 压低 ISO 但快门正常时不许按强光收回`() {
        // 01-01 20:11 真机 492515/03：ambIso=34 ambSec=8.33ms → P_a=283，
        // 旧护栏收到 340（1.36ms）导致成片全黑（mean 10.9）
        val low = p(34, 0.0083337f, 0.395f)
        assertEquals(FlashTtl.FALLBACK_ANCHOR_PRODUCT, low, 0.5f)
        // 同样 P_a 但快门 2ms → 真强光，照常收回
        assertEquals(340f, p(142, 0.002f, 0.395f), 2f)
    }

    @Test
    fun `极近距沿用距离帽防贴脸冲白`() {
        val d02 = p(250, 0.01f, 0.20f)
        val d024 = p(250, 0.01f, 0.24f)
        assertTrue("d02=$d02", d02 <= 40000f * 0.20f * 0.20f + 0.5f)
        assertTrue("d024=$d024", d024 <= 40000f * 0.24f * 0.24f + 0.5f)
        // 0.25m 及以上不介入距离帽，仍用锚点
        assertEquals(FlashTtl.FALLBACK_ANCHOR_PRODUCT, p(250, 0.01f, 0.30f), 0.5f)
        // 超近/无效距离读数不触发距离帽
        assertEquals(FlashTtl.FALLBACK_ANCHOR_PRODUCT, p(250, 0.01f, 0.02f), 0.5f)
        assertEquals(FlashTtl.FALLBACK_ANCHOR_PRODUCT, p(250, 0.01f, null), 0.5f)
    }

    @Test
    fun `锚点不高于历史过曝下界且安全余量充足`() {
        // vc87 实测主体过曝下界 5609；锚点应落在不过曝带内并留出 >=1EV 余量
        assertTrue(FlashTtl.FALLBACK_ANCHOR_PRODUCT * 2f <= 5609f)
        // 既要压住 2250 的洗白（-0.32EV），也不能把暗房好片（2102~2338）砍暗超过 0.4EV
        assertTrue(FlashTtl.FALLBACK_ANCHOR_PRODUCT in 1700f..1950f)
        assertTrue(FlashTtl.FALLBACK_ANCHOR_PRODUCT >= 2102f * 0.8f)
    }

    @Test
    fun `非法曝光输入返回零`() {
        assertEquals(0f, FlashTtl.fallbackTargetProduct(0, 0.02f, 0.4f), 0.001f)
        assertEquals(0f, FlashTtl.fallbackTargetProduct(300, 0f, 0.4f), 0.001f)
    }
}
