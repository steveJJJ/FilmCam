package com.filmcam.app

import com.filmcam.app.ui.BitmapSampling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Play Android Vitals「通过位图降采样来提升应用性能」整改契约。
 *
 * 告警命中面是两处**显示用**小 View 的裸解码，其余全分辨率解码属冲洗/导出
 * 像素级后处理（降采样会毁成片），不在此整改范围。这里守住：
 *  1) 采样算法保证「采样后 ≥ 目标」，且始终是 2 的幂；
 *  2) 两处源码确实接了探测 + inSampleSize，且旧图标会回收。
 */
class BitmapDownsampleVitalsContractTest {

    // ---------- 采样算法 ----------

    @Test
    fun sampleKeepsDecodedLongEdgeAtLeastTarget() {
        // 规则：采样后长边仍 >= 目标，不能再翻倍（否则会小于目标、小图发糊）
        val cases = listOf(
            Triple(1536, 288, 4),      // 图标：xxhdpi 放大后 1536² → 96dp(288px) → 384 ≥ 288
            Triple(4000, 192, 16),     // 普通缩略图：64dp(192px) → 250 ≥ 192
            Triple(30000, 192, 64),    // 超大导入图撞 maxSample=64 上限 → 468 ≥ 192，仍降 64 倍
            Triple(8000, 192, 32),     // 非正方形按长边算
        )
        for ((src, target, expected) in cases) {
            val s = BitmapSampling.sampleForLongEdge(src, src, target)
            assertEquals("src=$src target=$target", expected, s)
            assertTrue("采样后必须仍 >= 目标", src / s >= target)
        }
    }

    @Test
    fun sampleIsPowerOfTwoAndHandlesBadInput() {
        assertEquals(1, BitmapSampling.sampleForLongEdge(0, 0, 288))
        assertEquals(1, BitmapSampling.sampleForLongEdge(100, 100, 0))
        assertEquals(1, BitmapSampling.sampleForLongEdge(200, 200, 288)) // 比目标还小 → 不采样
        for (src in listOf(512, 1536, 4000, 30000)) {
            val s = BitmapSampling.sampleForLongEdge(src, src, 192)
            assertTrue("sample 必须是 2 的幂", s > 0 && (s and (s - 1)) == 0)
        }
    }

    @Test
    fun sampleRespectsMaxCap() {
        assertEquals(64, BitmapSampling.sampleForLongEdge(1_000_000, 1_000_000, 192, 64))
    }

    // ---------- 源码接线（本项目测试为源码级契约，不跑 Android 解码） ----------

    private fun src(path: String): String =
        java.io.File("src/main/java/com/filmcam/app/$path").readText()

    @Test
    fun filmReelIconProbesThenDownsamplesAndRecyclesOld() {
        val s = src("ui/FilmReelView.kt")
        assertTrue("必须先探测资源尺寸", s.contains("inJustDecodeBounds = true"))
        assertTrue("必须按显示长边算采样", s.contains("BitmapSampling.sampleForLongEdge"))
        assertTrue("解码时必须带 inSampleSize", s.contains("inSampleSize = sample"))
        assertTrue("换卷必须回收旧图标", s.contains("old.recycle()"))
    }

    @Test
    fun calibThumbUsesDynamicSampleNotFixed16() {
        val s = src("CalibListActivity.kt")
        assertTrue("缩略图必须按目标动态采样", s.contains("BitmapSampling.sampleForLongEdge"))
        assertTrue("解码时必须带 inSampleSize", s.contains("inSampleSize = sample"))
        assertTrue("按 64dp 缩略图目标算", s.contains("64f * ctx.resources.displayMetrics.density"))
    }
}
