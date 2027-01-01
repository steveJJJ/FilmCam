package com.filmcam.app.develop

import app.spektralab.engine.FilmStockMapper
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 主冲洗参数组装契约（12-28 全量 Review P0 / P1 回归）。
 *
 * P0 根因：DevelopmentService 的五处主冲洗 buildParamsJson 无条件把
 * `scanFinishEntries(style, SCAN_LEVEL_SAFE)` 塞进 `scanExtraOverride`，
 * 绕过 buildParamsJson 的 PRINT 分支，给印相档注入 7 个店扫键
 * （`scanner_lens_blur=1.0` 让同 DNG 清晰度 LAPVAR 155.8→58.2，
 * 并让 EXIF / 母片 / 二次编辑与原始出图参数分裂）。
 *
 * P1 根因：两参 `buildParamsJson(stockId, printId)` 用 DevSettings() 写死
 * halation=1.0，导致 GalleryActivity 导入 RAW 兜底预览与按卷默认不一致。
 *
 * 这里守护的是「主冲洗实参」而不只是 buildParamsJson 默认路径，
 * 避免以后再被 override 绕过。
 */
class ActiveParamsContractTest {

    @Before
    fun setUp() {
        val f = File("src/main/assets/resources/stock_catalog.json")
        assertTrue("缺少 catalog: ${f.absolutePath}", f.exists())
        FilmStockMapper.installCatalog(
            FilmStockMapper.parseCatalog(f.readText(Charsets.UTF_8))
        )
    }

    private fun activeParams(
        filmStockId: String = "kodak_gold_200",
        printStockId: String = "kodak_endura_premier",
        style: FilmStockMapper.OutputStyle = FilmStockMapper.OutputStyle.PRINT,
        acceptedScan: List<Pair<String, String>> = emptyList(),
        extraEntries: List<Pair<String, String>> = emptyList(),
        flashShot: Boolean = false,
        flashEntries: List<Pair<String, String>>? = null,
        filmFormatMm: Float = 36f,
    ): JSONObject = JSONObject(
        FilmStockMapper.buildParamsJson(
            filmStockId, printStockId,
            FilmStockMapper.DevSettings(outputStyle = style),
            includeStyleMark = false,
            scanFinishLevel = FilmStockMapper.SCAN_LEVEL_FULL,
            scanExtraOverride = FilmStockMapper.activeScanExtraEntries(style, acceptedScan),
            extraEntries = extraEntries,
            flashShot = flashShot,
            flashEntries = flashEntries,
            filmFormatMm = filmFormatMm,
        )
    )

    private fun assertNoScanPollution(o: JSONObject, where: String) {
        // 店扫专属键（扫描仪柔化 / glare / 滤色片 / 密度曲线 / 层间效应）绝不能进印相主冲洗
        for (key in listOf(
            "scanner_lens_blur",
            "glare_active",
            "y_filter_shift",
            "m_filter_shift",
            "density_curve_gamma",
            "dir_couplers_amount",
        )) {
            assertFalse("$where 不该被店扫键「$key」污染: $o", o.has(key))
        }
        // 三档共有的曝光/白点/高光宽容度基线必须齐全
        assertTrue("$where 必须保留三档共有的白点修正", o.optBoolean("scanner_white_correction"))
        assertTrue("$where 必须保留三档共有的高光肩部激活", o.optBoolean("scene_latitude_active"))
        assertEquals(
            "$where 高光肩部 knee 与标定值一致",
            FilmStockMapper.HIGHLIGHT_SHOULDER_KNEE.toDouble(),
            o.getDouble("scene_latitude_highlight_knee"), 1e-6
        )
        assertEquals(
            "$where 高光肩部 room 与标定值一致",
            FilmStockMapper.HIGHLIGHT_SHOULDER_ROOM.toDouble(),
            o.getDouble("scene_latitude_highlight_room"), 1e-6
        )
    }

    @Test
    fun `主冲洗印相档所有变体都没有店扫键污染`() {
        val style = FilmStockMapper.OutputStyle.PRINT
        val frameEntries = listOf("overscan_active" to "true")
        val flashEntries = FilmStockMapper.flashFinishEntries()
        val variants = mapOf(
            "纯画面" to activeParams(style = style),
            "带片框" to activeParams(style = style, extraEntries = frameEntries),
            "直闪" to activeParams(style = style, flashShot = true, flashEntries = flashEntries),
            "直闪带片框" to activeParams(
                style = style, extraEntries = frameEntries,
                flashShot = true, flashEntries = flashEntries,
            ),
            "6x6 中画幅" to activeParams(style = style, filmFormatMm = 56f),
        )
        variants.forEach { (name, o) -> assertNoScanPollution(o, "印相档主冲洗/$name") }
    }

    @Test
    fun `印相档主冲洗与母片 EXIF 基线逐键一致`() {
        // 「拍摄同款」、v2 母片重渲、片边导出全用 buildParamsJson / buildExifParamsJson，
        // 主冲洗一旦被 override 注入额外键，同参数重渲就会和原片清晰度差 63%。
        val settings = FilmStockMapper.DevSettings()
        val mother = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_gold_200", "kodak_endura_premier", settings)
        )
        val active = activeParams(style = FilmStockMapper.OutputStyle.PRINT)
        val exif = JSONObject(
            FilmStockMapper.buildExifParamsJson("kodak_gold_200", "kodak_endura_premier", settings)
        )
        assertEquals("主冲洗实参必须与母片/EXIF 基线逐键一致", mother.toString(), active.toString())
        val exifEngineOnly = JSONObject(exif.toString())
        exifEngineOnly.remove("output_style")
        exifEngineOnly.remove(FilmStockMapper.MARK_EXPOSURE_EV)
        assertEquals("EXIF 去掉自有标记后必须与主冲洗实参一致", active.toString(), exifEngineOnly.toString())
    }

    @Test
    fun `scanFinishEntries 对印相档返回空表 对店扫档返回已验证键集`() {
        for (level in listOf(FilmStockMapper.SCAN_LEVEL_FULL, FilmStockMapper.SCAN_LEVEL_SAFE)) {
            assertTrue(
                "PRINT/SCAN_LEVEL_$level 不该返回任何店扫键",
                FilmStockMapper.scanFinishEntries(FilmStockMapper.OutputStyle.PRINT, level).isEmpty()
            )
        }
        assertEquals(
            5,
            FilmStockMapper.scanFinishEntries(
                FilmStockMapper.OutputStyle.FRONTIER, FilmStockMapper.SCAN_LEVEL_SAFE
            ).size
        )
        assertEquals(
            9,
            FilmStockMapper.scanFinishEntries(
                FilmStockMapper.OutputStyle.FRONTIER, FilmStockMapper.SCAN_LEVEL_FULL
            ).size
        )
    }

    @Test
    fun `activeScanExtraEntries 印相档即使误传店扫键也返回空`() {
        val stray = listOf("scanner_lens_blur" to "1.0", "scene_latitude_active" to "true")
        assertTrue(
            FilmStockMapper.activeScanExtraEntries(
                FilmStockMapper.OutputStyle.PRINT, stray
            ).isEmpty()
        )
    }

    @Test
    fun `主冲洗店扫档保留 safe 键与预检接受的完整档键`() {
        val frontier = activeParams(
            style = FilmStockMapper.OutputStyle.FRONTIER,
            acceptedScan = FilmStockMapper.fullExtraEntries(FilmStockMapper.OutputStyle.FRONTIER),
        )
        val noritsu = activeParams(
            style = FilmStockMapper.OutputStyle.NORITSU,
            acceptedScan = FilmStockMapper.fullExtraEntries(FilmStockMapper.OutputStyle.NORITSU),
        )
        for ((name, o) in listOf("FRONTIER" to frontier, "NORITSU" to noritsu)) {
            assertEquals(1.0, o.getDouble("scanner_lens_blur"), 1e-6)
            assertFalse(o.getBoolean("glare_active"))
            assertTrue(o.getBoolean("scene_latitude_active"))
            assertTrue(o.getBoolean("scanner_white_correction"))
            assertTrue("$name 必须保留完整档滤色片签名", o.has("m_filter_shift"))
            assertTrue("$name 必须保留完整档 gamma", o.has("density_curve_gamma"))
        }
        assertEquals(2.6, frontier.getDouble("scene_latitude_rolloff"), 1e-6)
        assertEquals(1.8, noritsu.getDouble("scene_latitude_rolloff"), 1e-6)

        // 预检剔掉的键不能被硬塞回来（不能因为 override 全集而复活被拒键）
        val partial = activeParams(
            style = FilmStockMapper.OutputStyle.FRONTIER,
            acceptedScan = listOf("y_filter_shift" to "1.0"),
        )
        assertEquals(1.0, partial.getDouble("y_filter_shift"), 1e-6)
        assertFalse("预检未接受的 m_filter_shift 不该出现", partial.has("m_filter_shift"))
        assertFalse("预检未接受的 density_curve_gamma 不该出现", partial.has("density_curve_gamma"))
    }

    @Test
    fun `两参 buildParamsJson 按卷 halation 默认与 readDevSettings 口径一致`() {
        // GalleryActivity 导入 RAW 的兜底预览走两参重载；写死 1.0 会让
        // Gold 200 / UltraMax 400（1.5）与 800T（0.30）预览与正式成片不一致。
        val expected = mapOf(
            "kodak_gold_200" to 1.5,
            "kodak_ultramax_400" to 1.5,
            "cinestill_800t" to 0.30,
            "kodak_portra_400" to 1.0,
        )
        for ((stockId, halation) in expected) {
            val o = JSONObject(FilmStockMapper.buildParamsJson(stockId, "kodak_endura_premier"))
            assertEquals(
                "$stockId 两参重载 halation 必须按卷取默认",
                halation,
                o.getDouble("halation_amount"),
                1e-6
            )
            assertEquals(
                "$stockId 必须与 defaultHalationAmount 同源",
                FilmStockMapper.defaultHalationAmount(stockId).toDouble(),
                o.getDouble("halation_amount"),
                1e-6
            )
        }
    }

    @Test
    fun `三档共有高光肩部且公共键不被店扫 override 重复下发`() {
        val required = listOf(
            "scene_latitude_active",
            "scene_latitude_highlight_knee",
            "scene_latitude_highlight_room",
            "scene_latitude_norm",
            "scene_latitude_rolloff",
            "scene_latitude_max_lift",
        )
        for (style in FilmStockMapper.OutputStyle.values()) {
            val json = FilmStockMapper.buildParamsJson(
                "kodak_gold_200", "kodak_endura_premier",
                FilmStockMapper.DevSettings(outputStyle = style),
                includeStyleMark = false,
                scanFinishLevel = FilmStockMapper.SCAN_LEVEL_FULL,
                scanExtraOverride = FilmStockMapper.activeScanExtraEntries(
                    style, FilmStockMapper.fullExtraEntries(style)
                ),
            )
            val o = JSONObject(json)
            for (key in required) {
                val count = Regex("\"$key\"\\s*:").findAll(json).count()
                assertEquals("$style 的 $key 必须且只下发一次", 1, count)
                assertTrue("$style 缺少 $key", o.has(key))
            }
            assertTrue(o.getBoolean("scene_latitude_active"))
            assertEquals(
                "$style 高光肩部 knee 与标定值一致",
                FilmStockMapper.HIGHLIGHT_SHOULDER_KNEE.toDouble(),
                o.getDouble("scene_latitude_highlight_knee"), 1e-6
            )
            assertEquals(
                "$style 高光肩部 room 与标定值一致",
                FilmStockMapper.HIGHLIGHT_SHOULDER_ROOM.toDouble(),
                o.getDouble("scene_latitude_highlight_room"), 1e-6
            )
        }
    }

    @Test
    fun `主冲洗五处 scanExtraOverride 全部走 activeScanExtraEntries`() {
        val source = sourceRoot()
        assertNotNull("源码扫描必须真的跑到，不能静默跳过", source)
        val dev = File(source!!, "java/com/filmcam/app/develop/DevelopmentService.kt")
        assertTrue("缺少 DevelopmentService.kt", dev.isFile)
        val text = dev.readText(Charsets.UTF_8)
        val sites = Regex("scanExtraOverride\\s*=").findAll(text).count()
        assertEquals("主冲洗参数构建点数量变化，请复核契约", 5, sites)
        assertEquals(
            "所有 scanExtraOverride 都必须经 activeScanExtraEntries 守卫，禁止直接拼 scanFinishEntries",
            sites,
            Regex("scanExtraOverride\\s*=\\s*FilmStockMapper\\.activeScanExtraEntries\\(")
                .findAll(text).count()
        )
        assertFalse("主冲洗不得再直接调用 scanFinishEntries", text.contains("scanFinishEntries("))
    }

    @Test
    fun `ISP 引导最终增益必须经非负钳制`() {
        val source = sourceRoot()
        assertNotNull("源码扫描必须真的跑到，不能静默跳过", source)
        val dev = File(source!!, "java/com/filmcam/app/develop/DevelopmentService.kt")
        val text = dev.readText(Charsets.UTF_8)
        assertTrue(
            "chosen 必须经 clampIspGuideEv 钳到非负，否则负增益 + scene_latitude 会染紫",
            Regex("val chosen\\s*=\\s*rawChosen\\?\\.let\\s*\\{[^}]*clampIspGuideEv\\(")
                .containsMatchIn(text)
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
}
