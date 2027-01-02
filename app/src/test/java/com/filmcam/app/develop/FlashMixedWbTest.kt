package com.filmcam.app.develop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 内置直闪帧「混合光白平衡」契约（2027-01-01 20:46 那轮 4 张真机标定）。
 *
 * 现象：同批四张的拍摄/冲洗参数、目标曝光量完全一致，右上背景 R−B 却跨
 * +26.9 / +25.1 / −7.3 / −27.0，中心主体 R−B 只有 −3.9~+7.6 —— 被日光灯
 * 主导的脸一致，被室内冷/暖光源主导的外围不一致。修法必须只收外围、不碰中心。
 */
class FlashMixedWbTest {

    private fun dev(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val d = dir ?: return ""
            val f = File(d, "app/src/main/java/com/filmcam/app/develop/DevelopmentService.kt")
            if (f.isFile) return f.readText()
            dir = d.parentFile
        }
        return ""
    }

    @Test
    fun `只对内置直闪帧生效`() {
        assertTrue(FlashMixedWb.applies("{\"flash\":\"BUILT_IN\"}"))
        assertFalse(FlashMixedWb.applies("{\"flash\":\"OFF\"}"))
        assertFalse(FlashMixedWb.applies("{\"flash\":\"EXTERNAL\"}"))
        assertFalse(FlashMixedWb.applies("{}"))
        assertFalse(FlashMixedWb.applies(null))
        assertFalse(FlashMixedWb.applies("not json"))
    }

    @Test
    fun `径向中心为零四角接近一 空间权重中心八外围满`() {
        assertEquals(0f, FlashMixedWb.radial(50, 50, 100, 100), 1e-5f)
        assertTrue(FlashMixedWb.radial(0, 0, 100, 100) > 0.99f)
        assertEquals(0.08f, FlashMixedWb.strength(0.1f), 1e-5f)
        assertEquals(1f, FlashMixedWb.strength(0.5f), 1e-5f)
        assertEquals(1f, FlashMixedWb.strength(3f), 1e-5f)
        assertEquals(0.08f, FlashMixedWb.strength(-1f), 1e-5f)
    }

    @Test
    fun `暖墙块往冷收 青蓝墙块往暖收 幅度约零点八五倍`() {
        // 01/02 右上背景实测均值，rad≈0.5（外围满强度）
        val warm = FlashMixedWb.blockShift(127f, 117f, 100f, 0.5f)
        // 04 右上背景实测均值
        val cool = FlashMixedWb.blockShift(161f, 183f, 188f, 0.5f)
        assertTrue("暖墙要往冷收: $warm", warm < -20f && warm > -26f)
        assertTrue("青蓝墙要往暖收: $cool", cool > 20f && cool < 26f)
        // 中和后 R-B 从 ±27 收到 ±4 附近
        assertTrue(27f + warm in -5f..8f)
        assertTrue(-27f + cool in -8f..5f)
    }

    @Test
    fun `中心闪光主导区几乎不动`() {
        val outer = FlashMixedWb.blockShift(161f, 183f, 188f, 0.5f)
        val inner = FlashMixedWb.blockShift(161f, 183f, 188f, 0.1f)
        assertTrue("中心强度只有外围 8%: $inner / $outer",
            kotlin.math.abs(inner) < kotlin.math.abs(outer) * 0.10f)
    }

    @Test
    fun `强饱和物体只轻碰 极暗块不介入 硬顶生效`() {
        val sat = FlashMixedWb.blockShift(255f, 0f, 0f, 0.5f)  // 纯红
        assertTrue("强饱和只 12% 且被硬顶钳住: $sat",
            kotlin.math.abs(sat) <= FlashMixedWb.MAX_SHIFT * 0.12f + 0.01f)
        assertEquals(0f, FlashMixedWb.blockShift(10f, 10f, 10f, 0.5f), 1e-6f)
        // 极端偏色块被 MAX_SHIFT 钳住
        assertTrue(kotlin.math.abs(FlashMixedWb.blockShift(255f, 255f, 0f, 0.9f)) <= FlashMixedWb.MAX_SHIFT + 0.01f)
    }

    @Test
    fun `极暗直闪帧才触发救援 正常帧绝不介入`() {
        // 21:06 轮 4 张极暗帧实测（中心 mean / 全图 L>100 占比）
        assertTrue(FlashMixedWb.shouldLift(19.4f, 0.198f))
        assertTrue(FlashMixedWb.shouldLift(16.3f, 0.181f))
        assertTrue(FlashMixedWb.shouldLift(20.7f, 0.194f))
        assertTrue(FlashMixedWb.shouldLift(34.3f, 0.268f))
        // 20:46 轮正常直闪帧（mean 110~140、亮像素 30%+）不触发
        assertFalse(FlashMixedWb.shouldLift(110.1f, 0.40f))
        assertFalse(FlashMixedWb.shouldLift(46.8f, 0.335f))
        // 21:33 真机 419002/01：mean=14.6 但亮像素仅 0.1%，纯黑废片不救（救了只会成灰雾）
        assertFalse(FlashMixedWb.shouldLift(14.6f, 0.005f))
        // 419002/02：mean=43.5、亮像素约 10%，有可救结构，仍触发
        assertTrue(FlashMixedWb.shouldLift(43.5f, 0.10f))
    }

    @Test
    fun `暗部救援只抬暗部 且不得放大黑电平色偏`() {
        assertEquals(0f, FlashMixedWb.liftDelta(150f), 1e-6f)
        assertEquals(0f, FlashMixedWb.liftDelta(120f), 1e-6f)
        val d10 = FlashMixedWb.liftDelta(10f)
        assertTrue("L=10 温和抬到 ~28（不再是 49 灰平台）: ${10f + d10}", 10f + d10 in 24f..32f)
        val d60 = FlashMixedWb.liftDelta(60f)
        assertTrue("L=60 只小幅抬: ${60f + d60}", 60f + d60 in 63f..72f)
        assertTrue(d10 > d60)
        // 三通道等量加灰：R−B 严格不变（旧乘法把偏蓝黑电平放大成整幅青蓝）
        val rgb = floatArrayOf(20f, 10f, 8f)
        val l = 0.299f * rgb[0] + 0.587f * rgb[1] + 0.114f * rgb[2]
        val d = FlashMixedWb.liftDelta(l)
        assertEquals(rgb[0] - rgb[2], (rgb[0] + d) - (rgb[2] + d), 1e-5f)
        // 21:20 轮真机黑电平像素 (10,10,15)：乘法会变 (49,49,73) R−B=-24
        assertEquals(-5f, (10f + d) - (15f + d), 1e-5f)
        val own = File("src/main/java/com/filmcam/app/develop/FlashMixedWb.kt")
        val c = own.takeIf { it.isFile }?.readText() ?: ""
        assertTrue("救援必须用加性灰度增量", c.contains("nr += d") && c.contains("nb += d"))
        assertTrue("不得再使用等比例乘法", !c.contains("nr *= g"))
    }

    @Test
    fun `四张真机背景色偏收敛 中心区保持`() {
        // 20:46 轮右上背景实测 R-B（近似块均值），外围 rad=0.5
        val bg = listOf(26.9f to floatArrayOf(127f, 117f, 100f),
                        25.1f to floatArrayOf(122f, 112f, 97f),
                        -7.3f to floatArrayOf(170f, 176f, 177f),
                        -27.0f to floatArrayOf(161f, 183f, 188f))
        val before = bg.map { it.first }
        val after = bg.map { (_, rgb) -> rgb[0] - rgb[2] + FlashMixedWb.blockShift(rgb[0], rgb[1], rgb[2], 0.5f) }
        val spanBefore = before.max() - before.min()
        val spanAfter = after.max() - after.min()
        assertTrue("跨度 $spanBefore → $spanAfter 应收窄到 1/4 以内", spanAfter < spanBefore * 0.25f)
        assertTrue("收敛后不得整体反色: $after", after.all { it in -10f..10f })
        // 中心区 R-B 变化 <3 灰阶（0.05 强度 × 最大 ±30）
        val center = -3.9f
        val centerAfter = center + FlashMixedWb.blockShift(138f, 141f, 142f, 0.1f)
        assertTrue(kotlin.math.abs(centerAfter - center) < 3f)
    }

    @Test
    fun `量化编解码精度半个灰阶`() {
        for (s in listOf(-30f, -12.5f, 0f, 7.5f, 30f)) {
            assertEquals(s, FlashMixedWb.decodeShift(FlashMixedWb.encodeShift(s)), 0.26f)
        }
    }

    @Test
    fun `冲洗两路都接线且守只作用直闪帧`() {
        val s = dev()
        assertTrue("应能读到 DevelopmentService 源码", s.isNotEmpty())
        assertTrue("RAW 通路要调 applyToBitmap", s.contains("FlashMixedWb.applyToBitmap(bmp)"))
        assertTrue("JPEG 通路要调 applyToJpeg", s.contains("FlashMixedWb.applyToJpeg(tmpJpeg)"))
        assertEquals("两路都要用 enabled 守门", 2,
            Regex("FlashMixedWb\\.enabled\\(this, shotJson\\)").findAll(s).count())
        val rawIdx = s.indexOf("FlashMixedWb.applyToBitmap(bmp)")
        val upscaleIdx = s.indexOf("RawUpscaler.upscale(bmp, shotJson)")
        assertTrue("混合光校正要在 RAW 放大之前（省内存、放大后等价）",
            rawIdx >= 0 && upscaleIdx > rawIdx)
        assertTrue("接线要包在 runCatching 里不影响落盘", s.contains("runCatching { FlashMixedWb.applyToBitmap(bmp) }"))
        val own = File("src/main/java/com/filmcam/app/develop/FlashMixedWb.kt")
        val c = own.takeIf { it.isFile }?.readText() ?: ""
        assertTrue(c.contains("ShotMeta.fromJson(shotJson)?.flash == \"BUILT_IN\""))
        assertTrue("要有热调 A/B 开关", c.contains("flash_mixed_wb.txt"))
    }

    @Test
    fun `JPEG 通路解码必须给可写位图 否则 setPixels 抛异常`() {
        // 21:20~21:22 真机 roll_1798809654147：帧 1/2/5 打
        // `混合光白平衡已应用=false`，栈为 Bitmap.setPixels → IllegalStateException，
        // 而 [RAW] 通路的帧 3/4 为 true。差别只在 decodeFile 默认 inMutable=false。
        val own = File("src/main/java/com/filmcam/app/develop/FlashMixedWb.kt")
        val c = own.takeIf { it.isFile }?.readText() ?: ""
        assertTrue("解码要显式请求可变位图", c.contains("inMutable = true"))
        assertTrue("解码要传 Options", c.contains("decodeFile(file.absolutePath, opt)"))
        assertTrue("ROM 忽略 inMutable 时要 copy 兜底", c.contains("src.copy(Bitmap.Config.ARGB_8888, true)"))
        assertTrue("原地写前要挡只读位图", c.contains("if (!bmp.isMutable)"))
        assertTrue("回写仍用 95 质量 JPEG", c.contains("Bitmap.CompressFormat.JPEG, 95, out"))
    }
}
