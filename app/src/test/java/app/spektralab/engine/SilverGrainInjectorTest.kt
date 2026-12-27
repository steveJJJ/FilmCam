package app.spektralab.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/** 12-27 AB-B 标定的末端银盐颗粒契约：按卷启用、亮度权重形状、团簇尺度。 */
class SilverGrainInjectorTest {

    @Test
    fun `仅主力负片默认启用 7_5 档其余保持引擎原颗粒`() {
        assertEquals(7.5f, SilverGrainInjector.defaultSigma("kodak_gold_200"), 1e-6f)
        assertEquals(7.5f, SilverGrainInjector.defaultSigma("kodak_ultramax_400"), 1e-6f)
        assertEquals(0f, SilverGrainInjector.defaultSigma("kodak_portra_400"), 1e-6f)
        assertEquals(0f, SilverGrainInjector.defaultSigma("kodak_portra_160"), 1e-6f)
        assertEquals(0f, SilverGrainInjector.defaultSigma("kodak_ektachrome_100"), 1e-6f)
        assertEquals(0f, SilverGrainInjector.defaultSigma("cinestill_800t"), 1e-6f)
    }

    @Test
    fun `亮度权重中灰峰值暗部略低高光消失`() {
        assertEquals(1.0f, SilverGrainInjector.weightAt(0.5f), 1e-4f)
        val dark = SilverGrainInjector.weightAt(0.15f)
        val mid = SilverGrainInjector.weightAt(0.5f)
        val bright = SilverGrainInjector.weightAt(0.85f)
        val hi = SilverGrainInjector.weightAt(0.98f)
        assertEquals(true, dark < mid)
        assertEquals(true, bright < mid)
        assertEquals(true, hi < bright)
        assertEquals(true, hi < 0.2f)
    }

    @Test
    fun `团簇随输出长边缩放并钳在 3 到 9 的奇数`() {
        assertEquals(3, SilverGrainInjector.clusterFor(1600))
        assertEquals(5, SilverGrainInjector.clusterFor(2400))
        assertEquals(7, SilverGrainInjector.clusterFor(3600))
        assertEquals(7, SilverGrainInjector.clusterFor(4080))
        assertEquals(9, SilverGrainInjector.clusterFor(6000))
        assertEquals(3, SilverGrainInjector.clusterFor(100))
    }
}
