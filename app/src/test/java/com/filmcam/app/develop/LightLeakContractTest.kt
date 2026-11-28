package com.filmcam.app.develop

import app.spektralab.engine.FilmStockMapper
import com.filmcam.app.film.MotherFilmRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 随机漏光契约（vc115，用户 11-27 拍板：三档都能加 + 开关式 UI + 每次保存随机）。
 *
 * 锁四条命脉：
 *  1) seed 每次 freshSeed() 不同、同一 seed 配方完全复现（预览/导出/验真重导一致）；
 *  2) seed 入指纹——用户每次保存都换 seed，幂等必须放行重导；
 *  3) 片边档把漏光参数传给引擎、预渲染图路径必须关闭（否则吃掉漏光）；
 *  4) 无框/白边档走本地线性加色、不下发任何 overscan_*（母片纯净契约不被破坏）。
 */
class LightLeakContractTest {

    @Before
    fun setUp() {
        val f = File("src/main/assets/resources/stock_catalog.json")
        assertTrue("缺少 catalog: ${f.absolutePath}", f.exists())
        FilmStockMapper.installCatalog(
            FilmStockMapper.parseCatalog(f.readText(Charsets.UTF_8))
        )
    }

    private fun sourceRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val d = dir ?: return null
            val main = File(d, "app/src/main")
            if (main.isDirectory) return main
            dir = d.parentFile
        }
        return null
    }

    private fun read(rel: String): String? {
        val root = sourceRoot() ?: return null
        return File(root, rel).takeIf { it.isFile }?.readText()
    }

    // ---------- 1) 随机 + 复现 ----------

    @Test
    fun `每次新 seed 都不同且同 seed 配方完全复现`() {
        val seeds = (0 until 32).map { LeakRecipe.freshSeed() }.toSet()
        assertEquals("32 次 freshSeed 不应有重复", 32, seeds.size)

        val seed = 123456789L
        val a = LeakRecipe.fromSeed(seed)
        val b = LeakRecipe.fromSeed(seed)
        assertEquals(a, b)
        val other = LeakRecipe.fromSeed(seed + 1)
        assertNotEquals("不同 seed 必须产生不同配方", a, other)
    }

    @Test
    fun `漏光参数落在安全区间`() {
        (0 until 64).forEach { i ->
            val p = LeakRecipe.fromSeed(i * 7919L + 13)
            assertTrue(p.engineLeaks in 0.5f..3.0f)
            assertTrue(p.localAmount in 0.1f..0.5f)
            assertTrue(p.angleDeg in 0f..360f)
            assertTrue(p.paletteIndex in LeakRecipe.PALETTES.indices)
            assertTrue(p.engineSeed >= 1)
        }
    }

    // ---------- 1b) 引擎同构漏光（11-28 对齐 spk_overscan_light） ----------

    @Test
    fun `本地漏光必须与引擎 spk_overscan_light 同构 不再是分形转场`() {
        assertNotNull("源码扫描必须真的跑到", sourceRoot())
        val src = read("java/com/filmcam/app/develop/LeakRenderer.kt") ?: return
        // 引擎真值：overscan.cpp 生成 n 个光斑；overscan.metal 用
        // exp(-ds²/(2sigS²)) * exp(-dd/sigT) 沿长边 Gaussian、向画面内指数衰减。
        assertTrue("必须注明引擎来源", src.contains("spk_overscan_light"))
        assertTrue("必须有 seed 驱动的光斑列表", src.contains("fun buildBlobs("))
        assertTrue("必须有沿边高斯 x 向内指数衰减",
            src.contains("exp(-0.5f * q * q - dd / b.sigT)"))
        assertTrue("必须 80% 同一侧（引擎 side 偏置）", src.contains("0.8f"))
        assertTrue("必须用 Screen 混合（光加上去）", src.contains("1f - (1f - S2L"))
        // Remotion 视频转场痕迹必须清掉——它会把半幅画面整体染色，不是片边漏光
        assertFalse("不得残留分形浸染算法",
            src.contains("computePattern") || src.contains("rotateHue") ||
                src.contains("smoothstep") || src.contains("FIELD_W"))
    }

    @Test
    fun `线性转 sRGB 查表步长必须一致 否则漏光区域整体变暗`() {
        // 11-28 真机灰块根因：L2S 按 1/4096 建表，encode 却按 1/1024 取索引，
        // 0.5 线性被读成 0.125 → 188 变 99，漏光覆盖区整片发灰。
        assertEquals(188, LeakRenderer.encode(0.5f))
        assertEquals(255, LeakRenderer.encode(1f))
        assertEquals(0, LeakRenderer.encode(0f))
    }

    @Test
    fun `同一 seed 光斑可复现 且只在片边发亮`() {
        val p = LeakRecipe.fromSeed(20261128L)
        val p2 = LeakRecipe.fromSeed(20261129L)
        assertEquals("同 seed 光斑列表必须逐值一致", LeakRenderer.buildBlobs(p), LeakRenderer.buildBlobs(p))
        assertNotEquals("不同 seed 光斑形态必须不同", LeakRenderer.buildBlobs(p), LeakRenderer.buildBlobs(p2))

        var edge = 0f
        var center = 0f
        var diff = false
        for (i in 0 until 32) {
            val v = (i + 0.5f) / 32f
            val a = LeakRenderer.leakAt(0.005f, v, p)          // 竖幅左边（片边）
            val c = LeakRenderer.leakAt(0.5f, v, p)            // 画面正中
            edge += a[0]
            center += c[0]
            if (!a.contentEquals(LeakRenderer.leakAt(0.005f, v, p2))) diff = true
        }
        assertTrue("片边必须有漏光", edge > 0f)
        assertTrue("画面中央不得被整体染色（$edge vs $center）", center < edge * 0.05f)
        assertTrue("不同 seed 漏光形状必须不同", diff)
    }

    // ---------- 2) 指纹 ----------

    @Test
    fun `漏光开关与 seed 都进指纹`() {
        val base = MotherFilmRegistry.editFingerprint("fp", 0, false, 1)
        val leakOn = MotherFilmRegistry.editFingerprint("fp", 0, false, 1, true, 111L)
        val leakOnOther = MotherFilmRegistry.editFingerprint("fp", 0, false, 1, true, 222L)
        assertNotEquals("开漏光必须换指纹", base, leakOn)
        assertNotEquals("换 seed 必须换指纹（否则每次保存不会重导）", leakOn, leakOnOther)
        assertEquals("同 seed 指纹稳定", leakOn,
            MotherFilmRegistry.editFingerprint("fp", 0, false, 1, true, 111L))
        // 老调用（4 参）行为不变
        assertEquals(base, MotherFilmRegistry.editFingerprint("fp", 0, false, 1, false, 0L))
    }

    @Test
    fun `编辑数据往返保留漏光字段`() {
        val edits = EditsCodec.RollEdits("r1")
        edits.frames[1] = EditsCodec.FrameEdit(EditsCodec.FRAME_FILM, true, true, 987654321L)
        val copy = EditsCodec.fromJson(edits.rollId, EditsCodec.toJson(edits))
        val e = copy.frames[1]!!
        assertTrue(e.leakOn)
        assertEquals(987654321L, e.leakSeed)
        assertTrue(e.dateOn)
        assertEquals(EditsCodec.FRAME_FILM, e.frame)
        assertFalse(EditsCodec.isDefault(e))
    }

    // ---------- 3) 片边档引擎漏光 ----------

    @Test
    fun `片边档把漏光参数下发给引擎`() {
        val leak = LeakRecipe.fromSeed(42L)
        val entries = FilmStockMapper.frameBorderEntries(
            "kodak_portra_400", 1, FilmStockMapper.OVERSCAN_FORMAT_FULL,
            leak = leak.engineLeaks to leak.engineSeed,
        )
        val json = JSONObject(FilmStockMapper.buildParamsJson(
            "kodak_portra_400", "kodak_portra_endura",
            FilmStockMapper.DevSettings(),
            includeStyleMark = false,
            extraEntries = entries,
        ))
        assertTrue(json.getBoolean("overscan_active"))
        assertEquals(leak.engineLeaks, json.getDouble("overscan_leaks").toFloat(), 0.01f)
        assertEquals(leak.engineSeed, json.getInt("overscan_frame_seed"))
        // 所有键都在白名单
        json.keys().asSequence().filter { it.startsWith("overscan") }.forEach {
            assertTrue("$it 不在引擎白名单", it in FilmStockMapper.ENGINE_KNOWN_KEYS)
        }
    }

    @Test
    fun `不漏光时片框参数保持原样 无新增 seed 键`() {
        val entries = FilmStockMapper.frameBorderEntries("kodak_portra_400")
        assertFalse(entries.any { it.first == "overscan_frame_seed" })
        assertEquals("0.0", entries.first { it.first == "overscan_leaks" }.second)
    }

    // ---------- 4) 三档导出 + 母片纯净 ----------

    @Test
    fun `导出链路三档都处理漏光且预渲染图路径关闭`() {
        assertNotNull("源码扫描必须真的跑到", sourceRoot())
        val svc = read("java/com/filmcam/app/develop/EditExportService.kt") ?: return
        // 指纹入参
        assertTrue("指纹必须带漏光字段",
            svc.contains("edit.leakOn, edit.leakSeed"))
        // 预渲染图在漏光开启时禁用
        assertTrue("预渲染图必须因漏光禁用",
            svc.contains("dateImprint == null && leak == null"))
        // 片边档引擎参数
        assertTrue("片边档必须把漏光参数传给引擎",
            svc.contains("leak = engineLeak"))
        // 无框/白边档本地叠加
        assertTrue("无框/白边档必须本地叠漏光",
            svc.contains("LeakRenderer.applyToJpeg(tmpOut, leak)") &&
                svc.contains("edit.frame != EditsCodec.FRAME_FILM"))
        // 引擎拒收漏光参数时降级无漏光片框 + 本地补漏光
        assertTrue("必须支持引擎拒收漏光后的降级",
            svc.contains("localLeakFallback") && svc.contains("leak = null"))
        // 验真重导后不丢漏光（源码里出现次数 >=3：主路径 + fast-path 重导 + engine 重导）
        val leakApplyCount = Regex("LeakRenderer\\.applyToJpeg\\(tmpOut, leak\\)").findAll(svc).count()
        assertTrue("验真重导分支必须补回漏光（实际 $leakApplyCount 处）", leakApplyCount >= 3)
    }

    @Test
    fun `UI 开关存在且保存时换 seed`() {
        assertNotNull("源码扫描必须真的跑到", sourceRoot())
        val act = read("java/com/filmcam/app/develop/EditActivity.kt") ?: return
        val layout = read("res/layout/activity_edit.xml") ?: return
        assertTrue("布局必须有漏光开关", layout.contains("rgEditLeak") &&
            layout.contains("rbLeakOn") && layout.contains("rbLeakOff"))
        assertTrue("编辑页必须读漏光开关", act.contains("rgLeak.checkedRadioButtonId"))
        assertTrue("保存时必须生成新 seed", act.contains("LeakRecipe.freshSeed()"))
    }

    @Test
    fun `预览漏光必须在白边之前叠加 不染相纸留白`() {
        assertNotNull("源码扫描必须真的跑到", sourceRoot())
        val act = read("java/com/filmcam/app/develop/EditActivity.kt") ?: return
        // 11-28 真机 bug：预览先白边后漏光导致白边发灰绿，与成片不一致。
        // 现在必须先在 src 上叠漏光，再 WhiteBorderRenderer.apply(out)。
        val leakPos = act.indexOf("LeakRenderer.apply(src")
        val borderPos = act.indexOf("FRAME_WHITE -> WhiteBorderRenderer.apply(out)")
        assertTrue("必须存在先叠漏光的路径", leakPos >= 0)
        assertTrue("必须存在白边外扩", borderPos >= 0)
        assertTrue("漏光必须先于白边（src→漏光→白边）", leakPos < borderPos)
    }

    @Test
    fun `漏光色相只在暖色系 不出现绿色`() {
        assertNotNull("源码扫描必须真的跑到", sourceRoot())
        val src = read("java/com/filmcam/app/develop/LeakRenderer.kt") ?: return
        assertTrue("必须注明 2800K 经胶片灵敏度", src.contains("2800K"))
        assertTrue("必须只在暖色系内变化", src.contains("暖色系"))
        // 引擎 fog_rgb 是暖琥珀：线性域 R > G > B，绿通道不能反超红通道
        LeakRecipe.PALETTES.indices.forEach { i ->
            val p = LeakRecipe.fromSeed(11L + i)
            val c = LeakRenderer.leakAt(0.001f, 0.5f, p)
            // 有光斑时逐通道必须暖；没光斑时全 0 也算通过
            if (c[0] > 0f) {
                assertTrue("G 不得反超 R", c[1] < c[0])
                assertTrue("B 不得反超 G", c[2] < c[1])
            }
        }
    }

    @Test
    fun `母片纯净契约不被漏光打破`() {
        assertNotNull("源码扫描必须真的跑到", sourceRoot())
        val dev = read("java/com/filmcam/app/develop/DevelopmentService.kt") ?: return
        val core = read("java/com/filmcam/app/develop/EditRenderCore.kt") ?: return
        // 冲洗侧不许出现漏光调用
        assertFalse("冲洗侧不得注入漏光", dev.contains("LeakRecipe") || dev.contains("LeakRenderer"))
        // 预览兜底依旧空表
        assertTrue("预览兜底必须仍是空表", core.contains("extraEntries = emptyList()"))
        // 11-28 真机 bug：日期开启时预览没把漏光下发给引擎，只有保存才出现。
        assertTrue("片边档预览必须把漏光下发给引擎",
            core.contains("frameBorderEntries(") && core.contains("leak = leak"))
        assertTrue("编辑页预览必须传引擎漏光参数",
            read("java/com/filmcam/app/develop/EditActivity.kt")?.contains("engineLeak") == true)
    }
}
