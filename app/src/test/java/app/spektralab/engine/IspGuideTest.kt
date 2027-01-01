package app.spektralab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v33「设备定标」的纯函数契约。
 *
 * 这条链把「引擎逐张猜曝光」换成「同帧 ISP JPEG 报曝光」：目标分位来自
 * 三星 ISP 的 JPEG，候选分位来自逐档渲出的 RAW 小图，选最接近的一档
 * print_exposure。这里守住分位计算、选优权重、参数注入与跳过条件，
 * 保证失败时能干净回落到 v32 参数链。
 */
class IspGuideTest {

    private val base = """{"film_stock":"kodak_gold_200",""" +
        """"print_exposure":0.83,"grain_amount":1.0,""" +
        """"input_cctf_decoding":true,"auto_exposure_method":"balanced"}"""

    @Test
    fun `直方图分位数按累计桶计算`() {
        val hist = IntArray(256).also { for (i in 0..99) it[i] = 1 }
        val (p50, p90) = SpektraProcessor.luminancePercentiles(hist)
        assertEquals(50.0, p50, 1e-6)
        assertEquals(90.0, p90, 1e-6)
    }

    @Test
    fun `空直方图与非法长度返回零不炸`() {
        assertEquals(0.0 to 0.0, SpektraProcessor.luminancePercentiles(IntArray(256)))
        assertEquals(0.0 to 0.0, SpektraProcessor.luminancePercentiles(IntArray(10)))
    }

    @Test
    fun `选最接近目标分位的一档且 p90 参与约束`() {
        val target = 100.0 to 180.0
        val points = listOf(
            SpektraProcessor.IspGuidePoint(-1.0, 60.0, 120.0),
            SpektraProcessor.IspGuidePoint(0.0, 95.0, 175.0),
            SpektraProcessor.IspGuidePoint(1.0, 130.0, 210.0),
        )
        assertEquals(0.0, SpektraProcessor.pickIspGuideEv(target, points)!!, 1e-9)

        // p50 打平的时候，高光更接近目标的那一档胜出（防白墙被推到发白）
        val tie = listOf(
            SpektraProcessor.IspGuidePoint(-0.5, 100.0, 240.0),
            SpektraProcessor.IspGuidePoint(0.5, 100.0, 182.0),
        )
        assertEquals(0.5, SpektraProcessor.pickIspGuideEv(target, tie)!!, 1e-9)
    }

    @Test
    fun `v40 固定放大机曝光不随输入增益变`() {
        val a = org.json.JSONObject(SpektraProcessor.withFixedPrintExposure(base))
        assertFalse(a.getBoolean("auto_exposure"))
        assertEquals(0.83, a.getDouble("print_exposure"), 1e-9)
        // 实测无效的拍摄层 EV 显式归零，避免脏值
        assertEquals(0.0, a.getDouble("exposure_compensation_ev"), 1e-9)
        assertEquals("balanced", a.getString("auto_exposure_method"))
    }

    @Test
    fun `输入层增益按黑位线性缩放并受白位钳制`() {
        // Black64 / White1023：gain=2 → 净信号翻倍，黑位不动
        assertEquals(64, SpektraProcessor.gainSample(64, 64, 1023, 2.0))
        assertEquals(114, SpektraProcessor.gainSample(89, 64, 1023, 2.0))
        assertEquals(1023, SpektraProcessor.gainSample(900, 64, 1023, 4.0))
        assertEquals(64, SpektraProcessor.gainSample(64, 64, 1023, 0.5))
    }

    @Test
    fun `候选增益覆盖负一点三到加二档 EV`() {
        val g = SpektraProcessor.ISP_GUIDE_GAIN_EVS
        // 12-06：负档是「成片过曝」层 1 的修复（0 档已超目标却无档可压）
        assertEquals(-1.3, g.first(), 1e-9)
        assertEquals(2.0, g.last(), 1e-9)
        assertTrue(g.any { it == 0.0 })
        for (i in 1 until g.size) assertTrue(g[i] > g[i - 1])
        // 追平目标所需负增益中位 -0.52~-0.70 EV、最深 -1.39 EV，最深档必须够得着
        assertTrue(g.first() <= -1.3)
    }

    @Test
    fun `负档能把 0 档已超目标的帧压回目标`() {
        // 真实取证形态：0 档 p50=131 已高于目标 112，负档线性压暗
        val points = listOf(
            SpektraProcessor.IspGuidePoint(-1.3, 52.0, 130.0),
            SpektraProcessor.IspGuidePoint(-0.7, 88.0, 160.0),
            SpektraProcessor.IspGuidePoint(0.0, 131.0, 196.0),
            SpektraProcessor.IspGuidePoint(0.7, 172.0, 214.0),
            SpektraProcessor.IspGuidePoint(1.3, 205.0, 226.0),
            SpektraProcessor.IspGuidePoint(2.0, 228.0, 232.0),
        )
        val ev = SpektraProcessor.interpolateIspGuideEv(112.0, points)!!
        // 目标落在 -0.7(88) → 0.0(131) 之间，插值必须给出**负** EV（旧的四档只会给 0.0）
        assertTrue("期望负增益，实际 $ev", ev < 0.0)
        assertEquals(-0.7 + ((112.0 - 88.0) / (131.0 - 88.0)) * 0.7, ev, 1e-9)
        // 压暗不会碰黑位：负增益只缩放净信号
        assertEquals(64, SpektraProcessor.gainSample(64, 64, 1023, Math.pow(2.0, -1.3)))
        assertTrue(SpektraProcessor.gainSample(89, 64, 1023, Math.pow(2.0, -1.3)) < 89)
    }

    @Test
    fun `传感器饱和判定只在零档顶死且斜率塌陷时报真`() {
        // 12-06 层 2 的 6 帧形态：0 档 p50=208，2.0 档只到 221（斜率 ≈6.5/EV）
        val saturated = listOf(
            SpektraProcessor.IspGuidePoint(-1.3, 150.0, 180.0),
            SpektraProcessor.IspGuidePoint(-0.7, 180.0, 190.0),
            SpektraProcessor.IspGuidePoint(0.0, 208.0, 212.0),
            SpektraProcessor.IspGuidePoint(0.7, 212.0, 215.0),
            SpektraProcessor.IspGuidePoint(1.3, 218.0, 220.0),
            SpektraProcessor.IspGuidePoint(2.0, 221.0, 224.0),
        )
        assertTrue(SpektraProcessor.isSensorSaturated(saturated))

        // 正常高调帧：0 档 p50 高但增益仍有响应（斜率 > 25/EV）→ 不误报
        val responsive = listOf(
            SpektraProcessor.IspGuidePoint(-1.3, 60.0, 140.0),
            SpektraProcessor.IspGuidePoint(-0.7, 110.0, 170.0),
            SpektraProcessor.IspGuidePoint(0.0, 185.0, 200.0),
            SpektraProcessor.IspGuidePoint(0.7, 215.0, 220.0),
            SpektraProcessor.IspGuidePoint(1.3, 240.0, 244.0),
            SpektraProcessor.IspGuidePoint(2.0, 252.0, 253.0),
        )
        assertFalse(SpektraProcessor.isSensorSaturated(responsive))

        // 普通帧：0 档 p50 远低于地板
        val normal = listOf(
            SpektraProcessor.IspGuidePoint(0.0, 96.0, 180.0),
            SpektraProcessor.IspGuidePoint(0.7, 140.0, 205.0),
            SpektraProcessor.IspGuidePoint(2.0, 200.0, 225.0),
        )
        assertFalse(SpektraProcessor.isSensorSaturated(normal))

        // 缺 0 档 / 只有负档 / 空列表都返回 false，绝不误报
        assertFalse(SpektraProcessor.isSensorSaturated(emptyList()))
        assertFalse(
            SpektraProcessor.isSensorSaturated(
                listOf(SpektraProcessor.IspGuidePoint(-1.3, 200.0, 210.0))
            )
        )
        assertFalse(
            SpektraProcessor.isSensorSaturated(
                listOf(
                    SpektraProcessor.IspGuidePoint(0.0, 210.0, 215.0),
                    SpektraProcessor.IspGuidePoint(0.2, 214.0, 218.0),
                )
            )
        )
    }

    @Test
    fun `候选全渲染失败时返回 null 让调用侧回落 v32`() {
        assertNull(SpektraProcessor.pickIspGuideEv(100.0 to 180.0, emptyList()))
    }

    @Test
    fun `基础放大机曝光基线可读且缺键兜底`() {
        assertEquals(0.83, SpektraProcessor.basePrintExposure(base), 1e-9)
        assertEquals(0.83, SpektraProcessor.basePrintExposure("{}"), 1e-9)
    }

    @Test
    fun `v39 定标把 ΔEV 放拍摄层且 print_exposure 恒定`() {
        val out = SpektraProcessor.withIspGuidedExposure(base, -0.25)
        val o = org.json.JSONObject(out)
        assertFalse(o.getBoolean("auto_exposure"))
        // 放大机曝光恒定 → 印相阶段叠上去的片框颜色不随逐帧 ΔEV 变
        assertEquals(0.83, o.getDouble("print_exposure"), 1e-9)
        assertEquals(0.25, o.getDouble("exposure_compensation_ev"), 1e-9)
        assertEquals(1, Regex("\"print_exposure\"").findAll(out).count())
        assertEquals(1, Regex("\"auto_exposure\"(?!_)").findAll(out).count())
        // v32 的测光方式保留（AE 关掉时不生效），原基础串其它键不动
        assertEquals("balanced", o.getString("auto_exposure_method"))
        assertEquals(1.0, o.getDouble("grain_amount"), 1e-9)
        assertTrue(o.getBoolean("input_cctf_decoding"))
    }

    @Test
    fun `热回退走回 v34 的 print_exposure 路径`() {
        val o = org.json.JSONObject(
            SpektraProcessor.withIspGuidedExposure(base, -0.25, useEc = false)
        )
        assertEquals(0.58, o.getDouble("print_exposure"), 1e-9)
        assertEquals(0.0, o.getDouble("exposure_compensation_ev"), 1e-9)
    }

    @Test
    fun `拍摄层 EV 被钳在 ±3EV 且放大机曝光恒定`() {
        val hi = org.json.JSONObject(SpektraProcessor.withIspGuidedExposure(base, 100.0))
        val lo = org.json.JSONObject(SpektraProcessor.withIspGuidedExposure(base, -100.0))
        assertEquals(-3.0, hi.getDouble("exposure_compensation_ev"), 1e-9)
        assertEquals(3.0, lo.getDouble("exposure_compensation_ev"), 1e-9)
        // 无论 ΔEV 多大，印相层的旋钮都不动 → 片框浓度恒定
        assertEquals(0.83, hi.getDouble("print_exposure"), 1e-9)
        assertEquals(0.83, lo.getDouble("print_exposure"), 1e-9)
    }

    @Test
    fun `目标分位被钳制以挡住过曝的 ISP 参考`() {
        val normal = SpektraProcessor.clampIspTarget(103.3, 200.0)
        assertEquals(103.3, normal.first, 1e-9)
        assertEquals(200.0, normal.second, 1e-9)
        // v33 #2：同帧 JPEG 自己全白，照抄就把成片推到 meanL 171
        // 12-27 收紧到 p50≤130 / p90≤200，主动给高光留余量
        val blown = SpektraProcessor.clampIspTarget(202.8, 255.6)
        assertEquals(130.0, blown.first, 1e-9)
        assertEquals(200.0, blown.second, 1e-9)
        // 真机最近 12 帧里被旧上限 150 钳住的亮帧，新上限给到 130
        val bright = SpektraProcessor.clampIspTarget(175.8, 212.8)
        assertEquals(130.0, bright.first, 1e-9)
        assertEquals(200.0, bright.second, 1e-9)
        val dark = SpektraProcessor.clampIspTarget(12.0, 60.0)
        assertEquals(40.0, dark.first, 1e-9)
        assertEquals(100.0, dark.second, 1e-9)
    }

    @Test
    fun `相邻档之间按 p50 插值出精确 EV`() {
        val points = listOf(
            SpektraProcessor.IspGuidePoint(-0.5, 200.0, 215.0),
            SpektraProcessor.IspGuidePoint(-0.25, 140.0, 212.0),
            SpektraProcessor.IspGuidePoint(0.0, 50.0, 100.0),
            SpektraProcessor.IspGuidePoint(0.25, 20.0, 60.0),
        )
        // target 103 落在 140→50 之间：t=(103-140)/(50-140)=0.411
        val ev = SpektraProcessor.interpolateIspGuideEv(103.0, points)!!
        assertTrue(ev > -0.25 && ev < 0.0)
        assertEquals(-0.25 + ((103.0 - 140.0) / (50.0 - 140.0)) * 0.25, ev, 1e-9)
        // 超出覆盖范围时退化为最接近的一档，不炸
        assertEquals(-0.5, SpektraProcessor.interpolateIspGuideEv(240.0, points)!!, 1e-9)
        assertNull(SpektraProcessor.interpolateIspGuideEv(100.0, emptyList()))
    }

    @Test
    fun `直闪帧与热关开关都不跑引导`() {
        assertTrue(SpektraProcessor.shouldUseIspGuide(isFlash = false, guideEnabled = true))
        assertFalse(SpektraProcessor.shouldUseIspGuide(isFlash = true, guideEnabled = true))
        assertFalse(SpektraProcessor.shouldUseIspGuide(isFlash = false, guideEnabled = false))
    }

    @Test
    fun `候选档位恒正加密且含零档`() {
        val offsets = SpektraProcessor.ISP_GUIDE_EV_OFFSETS
        assertEquals(5, offsets.size)
        assertTrue(offsets.any { it == 0.0 })
        assertEquals(-0.5, offsets.first(), 1e-9)
        assertEquals(0.5, offsets.last(), 1e-9)
        assertEquals(0.25, offsets[1] - offsets[0], 1e-9)
        // 每档落到 print_exposure 都必须是正数，负值会被引擎整帧拒掉（v33 FAIL）
        offsets.forEach { assertTrue(0.83 + it > 0.0) }
    }

    @Test
    fun `生产引导增益钳到非负避免高光肩部与负 DNG 增益染紫`() {
        // 12-29 同 DNG 取证：node_scene_latitude 在 gain < -0.2EV 时把白墙染紫；
        // 最终选中的增益必须 >= 0，负值只保留作插值候选与饱和诊断。
        assertEquals(0.0, SpektraProcessor.clampIspGuideEv(-1.0886), 1e-9)
        assertEquals(0.0, SpektraProcessor.clampIspGuideEv(-0.7446), 1e-9)
        assertEquals(0.0, SpektraProcessor.clampIspGuideEv(0.0), 1e-9)
        assertEquals(0.7217, SpektraProcessor.clampIspGuideEv(0.7217), 1e-9)
        assertEquals(1.3, SpektraProcessor.clampIspGuideEv(1.3), 1e-9)
    }
}
