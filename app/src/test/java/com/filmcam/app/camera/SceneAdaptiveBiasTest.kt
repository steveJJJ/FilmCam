package com.filmcam.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * 12-31 A 方案标定契约：暗/中 0 EV、亮场景最多 -1.0 EV，平滑且不动点稳定。
 * 数值均取自 12-28 夜间过曝 A/B、12-29 白天 0 EV 基线与 12-30 白天 -1.0 EV 复核的 ISP 报告。
 */
class SceneAdaptiveBiasTest {

    @Test
    fun calibratedScenes_produceExpectedBias() {
        // 12-29 白天 0 EV 基线（p50 中位 110.8）：不收紧
        assertEquals(0f, SceneAdaptiveBias.targetBiasEv(110.8f, 210f), 1e-6f)
        // 12-28 22:57 台灯桌面（0 EV 下 p50=175.8/p90=212.8，-1.0 救回层次）
        assertEquals(-1.0f, SceneAdaptiveBias.targetBiasEv(175.8f, 212.8f), 1e-6f)
        // 12-28 22:58 「福」门（0 EV 下 p50=182.1/p90=255.3，-1.0 救回层次）
        assertEquals(-1.0f, SceneAdaptiveBias.targetBiasEv(182.1f, 255.3f), 1e-6f)
        // 12-30 白天欠曝帧反解回 0 EV（p50≈101 / p90≈211）→ 基本不收紧
        assertEquals(0f, SceneAdaptiveBias.targetBiasEv(101f, 211f), 1e-6f)
        // 12-30 18:18 极亮帧反解回 0 EV（p50=255 / p90=255）→ 顶格收紧
        assertEquals(-1.0f, SceneAdaptiveBias.targetBiasEv(255f, 255f), 1e-6f)
    }

    @Test
    fun p90Guard_onlyHelpsHighContrastScenes() {
        // 中灰不高但高光挤满 255：贡献 70% 收紧
        assertEquals(-0.7f, SceneAdaptiveBias.targetBiasEv(120f, 255f), 1e-6f)
        // 高光未到 225：完全不触发
        assertEquals(0f, SceneAdaptiveBias.targetBiasEv(120f, 224f), 1e-6f)
        // 过渡区平滑
        assertEquals(-0.5f, SceneAdaptiveBias.targetBiasEv(152.5f, 200f), 1e-6f)
    }

    @Test
    fun unbiasedLuma_invertsAppliedCompensation() {
        // -1.0 EV 下测到 128 → 反解回 0 EV 约 175（gamma 2.2）
        val u = SceneAdaptiveBias.unbiasedLuma(128f, -1.0f)
        assertEquals(175f, u, 1.5f)
        // +1.5 EV 用户拨盘下测到 220 → 反解后应回到约 137（220 × 2^(-1.5/2.2)）
        val u2 = SceneAdaptiveBias.unbiasedLuma(220f, 1.5f)
        assertEquals(137f, u2, 3f)
        assertEquals(0f, SceneAdaptiveBias.unbiasedLuma(0f, -1f), 1e-6f)
    }

    @Test
    fun controller_reachesFixedPointAndStaysThere() {
        val c = SceneAdaptiveBias.Controller()
        // 场景 0 EV 等效 p50=175：反复喂「在 -1.0 EV 偏置下测得的 128」，不应震荡
        var changed = true
        for (i in 0..40) {
            // 模拟真实测量：0 EV 等效亮度 × 2^(bias/2.2)
            val realMeasured = 175f * 2f.pow(c.biasEv / SceneAdaptiveBias.DISPLAY_GAMMA)
            changed = c.onFrame(realMeasured, 210f, 0f, 0f, 0f)
            if (i > 20) assertFalse("第 $i 帧不应继续震荡", changed)
        }
        assertEquals(-1.0f, c.biasEv, 0.05f)
    }

    @Test
    fun controller_darkSceneStaysAtZero() {
        val c = SceneAdaptiveBias.Controller()
        repeat(20) { c.onFrame(100f, 180f, 0f, 0f, 0f) }
        assertEquals(0f, c.biasEv, 1e-6f)
    }

    @Test
    fun controller_userEvDialDoesNotTriggerAdaptiveBias() {
        val c = SceneAdaptiveBias.Controller()
        // 场景 p50=110，用户拨 +1.5 EV 后预览 p50 变 160，仍应保持自适应偏置 0
        val dialEv = 3 * FilmExposure.EV_STEP_EV
        val measured = 110f * 2f.pow(dialEv / SceneAdaptiveBias.DISPLAY_GAMMA)
        repeat(20) { c.onFrame(measured, 210f, 0f, 0f, dialEv) }
        assertEquals(0f, c.biasEv, 1e-6f)
    }

    @Test
    fun controller_biasBoundedAndRateLimited() {
        val c = SceneAdaptiveBias.Controller()
        assertTrue(c.onFrame(255f, 255f, 0f, 0f, 0f))
        assertTrue(c.biasEv >= SceneAdaptiveBias.MAX_BRIGHT_BIAS_EV - 1e-6f)
        assertTrue(c.biasEv >= -SceneAdaptiveBias.MAX_STEP_EV - 1e-6f)
        repeat(10) { c.onFrame(255f, 255f, 0f, 0f, 0f) }
        assertEquals(-1.0f, c.biasEv, 1e-6f)
        c.reset()
        assertEquals(0f, c.biasEv, 1e-6f)
    }

    @Test
    fun controller_resetEma_keepsBiasButForgetsTransientFrames() {
        val c = SceneAdaptiveBias.Controller()
        repeat(10) { c.onFrame(255f, 255f, 0f, 0f, 0f) }
        assertEquals(-1.0f, c.biasEv, 1e-6f)
        c.resetEma()
        assertEquals(-1.0f, c.biasEv, 1e-6f)
        // 清 EMA 后喂一帧暗场景（在 -1.0 偏置下测得 110，反解回 0 EV ≈151），
        // 应立即从新帧起算而不是被历史高亮拖住；onFrame 内部已计入 biasEv
        repeat(10) { c.onFrame(110f, 180f, 0f, 0f, 0f) }
        assertEquals(0f, c.biasEv, 1e-6f)
    }

    @Test
    fun highlightSqueeze_extendsBiasBeyondBase() {
        // 中灰不高但 p99 顶满且亮部占 5%：基础 0 + 附加 -1.0
        assertEquals(-1.0f, SceneAdaptiveBias.targetBiasEv(120f, 220f, 255f, 0.05f), 1e-6f)
        // 小面积点光源（亮部 0.2% < 0.3%）：门控关闭，不压
        assertEquals(0f, SceneAdaptiveBias.targetBiasEv(120f, 220f, 255f, 0.002f), 1e-6f)
        // 基础已 -1.0 + 高光满格（亮部 10%）→ 顶格 -2.0
        assertEquals(-2.0f, SceneAdaptiveBias.targetBiasEv(180f, 255f, 255f, 0.10f), 1e-6f)
        // 亮部占比在线性过渡区（0.3%~2%）平滑
        val mid = SceneAdaptiveBias.targetBiasEv(120f, 220f, 255f, 0.0115f)
        assertEquals(-0.5f, mid, 1e-4f)
        // p99 未到 242：不附加
        assertEquals(0f, SceneAdaptiveBias.targetBiasEv(120f, 220f, 241f, 0.10f), 1e-6f)
    }

    @Test
    fun controller_highlightSceneConvergesToExtraBiasAndStays() {
        val c = SceneAdaptiveBias.Controller()
        // 实测自拍人像类场景（0 EV 等效 p50=168 / p90=220 / p99=255 / 亮部 5%）：
        // 基础 -0.84 + 附加 -1.0 → -1.8（量化 0.1 EV），应单调收敛且不震荡
        var changed = true
        for (i in 0..40) {
            val scale = 2f.pow(c.biasEv / SceneAdaptiveBias.DISPLAY_GAMMA)
            changed = c.onFrame(168f * scale, 220f, 255f * scale, 0.05f, 0f)
            if (changed) c.resetEma()   // 与 Camera2Controller 生产路径一致
            if (i > 20) assertFalse("第 $i 帧不应继续震荡", changed)
        }
        assertEquals(-1.8f, c.biasEv, 0.11f)
        // 阶梯下调途中（只落到 -1.0）不应算已稳定，拍照守卫靠它挡住半截曝光
        val s1 = SceneAdaptiveBias.Controller()
        assertTrue(s1.onFrame(168f, 220f, 255f, 0.05f, 0f))
        assertFalse(s1.isSettled)
        // 收敛后进入不动点，守卫放行
        s1.resetEma()
        s1.onFrame(168f * 2f.pow(s1.biasEv / SceneAdaptiveBias.DISPLAY_GAMMA), 220f,
            255f * 2f.pow(s1.biasEv / SceneAdaptiveBias.DISPLAY_GAMMA), 0.05f, 0f)
        assertTrue(s1.isSettled)
        // 附加偏置不得超过总上限
        val hi = SceneAdaptiveBias.Controller()
        repeat(20) { hi.onFrame(255f, 255f, 255f, 0.2f, 0f) }
        assertEquals(SceneAdaptiveBias.MAX_BRIGHT_BIAS_EV, hi.biasEv, 1e-6f)
        assertTrue(hi.isSettled)
    }
}
