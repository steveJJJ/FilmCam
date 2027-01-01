package app.spektralab.engine

import app.spektralab.engine.FilmStockMapper.FrameFormat
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * FilmStockMapper 契约测试。
 *
 * 重点防的是刚踩过的坑：UI 胶卷名与引擎 profile 脱节（曾出现
 * "CLASSIC CHROME" 实际印 kodak_kodachrome_64、"CN800" 实际是 cinestill_800t）。
 * 因此这里用真实的 assets/resources/stock_catalog.json 做三方交叉校验：
 *   ROLL_TABLE（映射） × FilmRollRepository（UI 列表） × catalog（引擎真值）
 */
class FilmStockMapperTest {

    private lateinit var catalog: FilmStockMapper.CatalogSnapshot
    private lateinit var catalogJson: JSONObject

    private fun assetsFile(rel: String): File {
        // 单元测试工作目录 = app/（Gradle 默认）
        val f = File("src/main/assets/$rel")
        assertTrue("缺少 assets 文件: ${f.absolutePath}", f.exists())
        return f
    }

    @Before
    fun setUp() {
        val text = assetsFile("resources/stock_catalog.json").readText(Charsets.UTF_8)
        catalogJson = JSONObject(text)
        catalog = FilmStockMapper.parseCatalog(text)
        FilmStockMapper.installCatalog(catalog)
    }

    // ---------- catalog 解析 ----------

    @Test
    fun `catalog 解析出 25 支胶卷与 9 款相纸`() {
        assertEquals(25, catalogJson.getJSONArray("films").length())
        assertEquals(9, catalogJson.getJSONArray("prints").length())
        assertEquals(25, catalog.types.size)
        assertEquals(9, catalog.prints.size)
        // 相纸顺序必须与 JSON 一致（UI 下拉依赖保序）
        val expected = catalogJson.getJSONArray("prints").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
        }
        assertEquals(expected, catalog.prints.map { it.id })
    }

    @Test
    fun `非法 JSON 解析为空快照而不崩溃`() {
        val snap = FilmStockMapper.parseCatalog("{ not json")
        assertTrue(snap.types.isEmpty())
        assertTrue(snap.prints.isEmpty())
    }

    // ---------- 映射表 × UI 列表 × catalog 三方一致性 ----------

    @Test
    fun `ROLL_TABLE 的 film 与 print id 全部存在于 catalog`() {
        FilmStockMapper.rollTable().forEach { (rollName, pair) ->
            val (filmId, printId) = pair
            assertNotNull("$rollName 的 film_stock 不在 catalog: $filmId", catalog.types[filmId])
            assertNotNull("$rollName 的 print_stock 不在 catalog: $printId", catalog.names[printId])
        }
    }

    @Test
    fun `UI 胶卷列表每一项都能解析为引擎 stock`() {
        com.filmcam.app.filter.FilmRollRepository.rolls.forEach { roll ->
            val filmId = FilmStockMapper.filmStockIdFor(roll.name)
            assertTrue("${roll.name} -> 空 film id", filmId.isNotBlank())
            assertNotNull("${roll.name} -> $filmId 不在 catalog", catalog.types[filmId])
        }
    }

    @Test
    fun `UI 胶卷数量与 catalog 一致且 film id 一一对应`() {
        val rolls = com.filmcam.app.filter.FilmRollRepository.rolls
        assertEquals("UI 胶卷数应等于 catalog films 数", catalog.types.size, rolls.size)

        val mapped = rolls.map { FilmStockMapper.filmStockIdFor(it.name) }
        assertEquals("film id 有重复：$mapped", mapped.size, mapped.toSet().size)
        assertEquals("未覆盖 catalog 全部胶卷", catalog.types.keys, mapped.toSet())
    }

    @Test
    fun `UI 胶卷名唯一且描述与标签非空`() {
        val rolls = com.filmcam.app.filter.FilmRollRepository.rolls
        val names = rolls.map { it.name }
        assertEquals("胶卷名重复：$names", names.size, names.toSet().size)
        val validTags = setOf("彩色", "黑白", "电影", "反转")
        rolls.forEach {
            assertTrue("${it.name} 描述为空", it.description.isNotBlank())
            assertTrue("${it.name} 标签非法: ${it.tag}", it.tag in validTags)
        }
    }

    @Test
    fun `每支胶卷都配了适用场景与英文场景`() {
        // v16：右侧场景说明是用户「哪卷适合什么」的主要答案，任何一支空着都会露出空栏
        com.filmcam.app.filter.FilmRollRepository.rolls.forEach {
            assertTrue("${it.name} 中文场景为空", it.scene.isNotBlank())
            assertTrue("${it.name} 英文场景为空", it.sceneEn.isNotBlank())
        }
    }

    @Test
    fun `每支反转片都标记为 positive`() {
        val positives = catalog.types.filterValues { it == "positive" }.keys
        assertEquals("catalog 里应有 4 支反转片", 4, positives.size)
        positives.forEach {
            assertTrue("$it 应判定为反转片", FilmStockMapper.isPositive(it))
        }
    }

    @Test
    fun `负片不会误判为反转片`() {
        catalog.types.filterValues { it == "negative" }.keys.forEach {
            assertFalse("$it 被误判为反转片", FilmStockMapper.isPositive(it))
        }
    }

    // ---------- buildParamsJson 冻结模板 ----------

    @Test
    fun `负片参数不含 scan_film 且字段顺序固定`() {
        val json = FilmStockMapper.buildParamsJson("kodak_portra_400", "kodak_portra_endura")
        assertFalse("负片不应带 scan_film", json.contains("scan_film"))

        val order = listOf(
            "\"film_stock\"", "\"print_stock\"", "\"input_color_space\"",
            "\"input_cctf_decoding\"", "\"output_color_space\"", "\"print_exposure\"",
            "\"preview_long_edge\"", "\"grain_amount\"", "\"halation_amount\"",
            "\"glare_amount\"", "\"lens_blur_um\"", "\"film_format_mm\""
        )
        var cursor = -1
        order.forEach { key ->
            val at = json.indexOf(key)
            assertTrue("缺少字段 $key: $json", at >= 0)
            assertTrue("字段顺序被打乱（$key）: $json", at > cursor)
            cursor = at
        }
    }

    @Test
    fun `镜头层带标定过的 lens_blur_um`() {
        // Sonnar 在底片上的柔度，真机 matrix 扫描标定（0~35μm 全收）。
        // 11-28 拍板默认 4μm；12-10 拍板改为 8μm（标定 0.93）。
        // 工程师「冲洗参数」面板可全局覆盖（键 filmcam_dev_lens_blur）。
        val obj = JSONObject(FilmStockMapper.buildParamsJson("kodak_portra_400", "kodak_portra_endura"))
        assertEquals(FilmStockMapper.LENS_BLUR_UM.toDouble(), obj.optDouble("lens_blur_um"), 1e-6)
        assertEquals(8.0, obj.optDouble("lens_blur_um"), 1e-6)
        // 常量与白名单自洽：这个键必须真的在引擎白名单里
        assertTrue(FilmStockMapper.ENGINE_KNOWN_KEYS.contains("lens_blur_um"))
    }

    @Test
    fun `镜头柔度可被工程师面板全局覆盖`() {
        // DevSettings 传入 0（关）和 35（真机验证过的上限），必须原样进 JSON
        val off = JSONObject(
            FilmStockMapper.buildParamsJson(
                "kodak_portra_400", "kodak_portra_endura",
                FilmStockMapper.DevSettings(lensBlurUm = 0f)
            )
        )
        assertEquals(0.0, off.optDouble("lens_blur_um"), 1e-6)
        val max = JSONObject(
            FilmStockMapper.buildParamsJson(
                "kodak_portra_400", "kodak_portra_endura",
                FilmStockMapper.DevSettings(lensBlurUm = FilmStockMapper.LENS_BLUR_MAX_UM)
            )
        )
        assertEquals(35.0, max.optDouble("lens_blur_um"), 1e-6)
    }

    @Test
    fun `反转片参数带 scan_film true`() {
        val json = FilmStockMapper.buildParamsJson("kodak_kodachrome_64", "kodak_endura_premier")
        val obj = JSONObject(json)
        assertTrue("反转片必须 scan_film=true: $json", obj.optBoolean("scan_film", false))
        assertEquals("kodak_kodachrome_64", obj.getString("film_stock"))
    }

    @Test
    fun `直闪帧带辉光增强但不加预闪`() {
        // 自然光帧（基线）：不带预闪，辉光 = 用户设置原值
        val plain = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_portra_400", "kodak_portra_endura")
        )
        assertFalse("非闪光帧不应带 preflash_exposure", plain.has("preflash_exposure"))
        assertFalse("非闪光帧不应关引擎自动曝光", plain.has("auto_exposure"))
        assertEquals(1.0, plain.optDouble("halation_amount"), 1e-6)

        // 直闪帧：辉光 ×1.5，只关自动曝光；不再加 preflash（2027-01-01 真机同 DNG 取证：
        // 0.08 会把整幅成片压进灰雾，p99 卡死 108，输入增益加 +2EV 也救不回反差）
        val flash = JSONObject(
            FilmStockMapper.buildParamsJson(
                "kodak_portra_400", "kodak_portra_endura",
                FilmStockMapper.DevSettings(),
                includeStyleMark = false,
                flashShot = true,
                flashEntries = FilmStockMapper.flashFinishEntries(),
            )
        )
        assertEquals(1.5, flash.optDouble("halation_amount"), 1e-6)
        assertFalse("直闪帧不得再加 preflash_exposure", flash.has("preflash_exposure"))
        assertTrue("直闪帧必须显式下发 auto_exposure", flash.has("auto_exposure"))
        assertFalse("直闪帧曝光已知，引擎不得再自动评估", flash.getBoolean("auto_exposure"))
        // 直闪键必须在引擎白名单里（否则预检必拒，白搭）
        FilmStockMapper.flashFinishEntries().forEach { (k, _) ->
            assertTrue("直闪键 $k 不在引擎白名单", FilmStockMapper.ENGINE_KNOWN_KEYS.contains(k))
        }
    }

    @Test
    fun `直闪辉光增强钳在已验证区间`() {
        // 基线 2.0（顶格）× 1.5 = 3.0，必须钳回 2.0 —— 引擎区间 0~2 是真机验过的
        val flash = JSONObject(
            FilmStockMapper.buildParamsJson(
                "kodak_portra_400", "kodak_portra_endura",
                FilmStockMapper.DevSettings(halationAmount = 2.0f),
                includeStyleMark = false,
                flashShot = true,
                flashEntries = emptyList(),
            )
        )
        assertEquals(2.0, flash.optDouble("halation_amount"), 1e-6)
        // 直闪键全被预检拒掉时（空表）：辉光增强仍然生效
        assertTrue(!flash.has("preflash_exposure"))
    }

    @Test
    fun `参数默认值与冻结模板一致`() {
        val obj = JSONObject(FilmStockMapper.buildParamsJson("kodak_portra_400", "kodak_portra_endura"))
        assertEquals(1.0, obj.getDouble("grain_amount"), 1e-6)
        assertEquals(1.0, obj.getDouble("halation_amount"), 1e-6)
        assertEquals(3.0, obj.getDouble("glare_amount"), 1e-6)
        // v46：放大机曝光锁死（相纸标准浓度），曝光补偿改走输入层
        assertEquals(0.83, obj.getDouble("print_exposure"), 1e-6)
        assertEquals(36.0, obj.getDouble("film_format_mm"), 1e-6)
        assertEquals(2048, obj.getInt("preview_long_edge"))
        assertEquals("sRGB", obj.getString("input_color_space"))
    }

    @Test
    fun `按卷 halation 默认 800T 收紧 Gold 200 恢复其它不变`() {
        // 11-29 实拍标定：800T 引擎默认 1.0 的红晕半径约为实拍参考的两倍，收到 0.30。
        // 12-27 AB-B 标定：darktable 手册写明 Gold 200 / UltraMax 400 的 halation 约为
        // Portra / Ektar / Vision3 的 5 倍，而 App 此前统一下发 1.0 把它压掉了，恢复 1.5。
        // 用户显式调过的 prefs 仍可覆盖。
        assertEquals(0.30f, FilmStockMapper.defaultHalationAmount("cinestill_800t"), 1e-6f)
        assertEquals(1.5f, FilmStockMapper.defaultHalationAmount("kodak_gold_200"), 1e-6f)
        assertEquals(1.5f, FilmStockMapper.defaultHalationAmount("kodak_ultramax_400"), 1e-6f)
        assertEquals(1.0f, FilmStockMapper.defaultHalationAmount("kodak_portra_400"), 1e-6f)
        assertEquals(1.0f, FilmStockMapper.defaultHalationAmount("kodak_vision3_500t"), 1e-6f)

        val obj = JSONObject(
            FilmStockMapper.buildParamsJson(
                "cinestill_800t",
                "kodak_endura_premier",
                FilmStockMapper.DevSettings(
                    halationAmount = FilmStockMapper.defaultHalationAmount("cinestill_800t")
                ),
            )
        )
        assertEquals(0.30, obj.getDouble("halation_amount"), 1e-6)
        // 直闪仍按 1.5 倍增强，但基数已经是收紧后的值
        val flash = JSONObject(
            FilmStockMapper.buildParamsJson(
                "cinestill_800t",
                "kodak_endura_premier",
                FilmStockMapper.DevSettings(
                    halationAmount = FilmStockMapper.defaultHalationAmount("cinestill_800t")
                ),
                includeStyleMark = false,
                flashShot = true,
            )
        )
        assertEquals(0.45, flash.optDouble("halation_amount"), 1e-6)
    }

    @Test
    fun `用户覆盖相纸与曝光后按覆盖值输出`() {
        val settings = FilmStockMapper.DevSettings(
            grainAmount = 1.5f,
            exposureEv = 0.75f,
            paperOverride = "kodak_supra_endura",
        )
        val obj = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_portra_400", "kodak_portra_endura", settings)
        )
        assertEquals("kodak_supra_endura", obj.getString("print_stock"))
        // 曝光不再走 print_exposure（否则片框跟着变浓度）；它只在 EXIF 快照里留一份
        assertEquals(0.83, obj.getDouble("print_exposure"), 1e-6)
        assertEquals(1.5, obj.getDouble("grain_amount"), 1e-6)
        val exif = JSONObject(
            FilmStockMapper.buildExifParamsJson("kodak_portra_400", "kodak_portra_endura", settings)
        )
        assertEquals(0.75, exif.getDouble("exposure_ev"), 1e-6)
        assertEquals(0.83, exif.getDouble("print_exposure"), 1e-6)
    }

    @Test
    fun `数值格式化保留至少一位小数且不出现浮点尾巴`() {
        val cases = listOf(1.0f to "1.0", 0.75f to "0.75", 3.0f to "3.0", 1.2f to "1.2", 2.0f to "2.0")
        cases.forEach { (v, expect) ->
            val json = FilmStockMapper.buildParamsJson(
                "kodak_portra_400", "kodak_portra_endura",
                FilmStockMapper.DevSettings(grainAmount = v)
            )
            // 直接断言序列化文本：避免 org.json 把数字读成 Double 后丢失原始字面量格式
            assertTrue("$v 应序列化为 $expect，实际: $json", json.contains("\"grain_amount\":$expect,"))
            assertEquals(expect.toDouble(), JSONObject(json).getDouble("grain_amount"), 1e-6)
        }
    }

    // ---------- 相纸解析规则 ----------

    @Test
    fun `负片尊重用户选择的相纸`() {
        val r = FilmStockMapper.resolvePrintStock("kodak_portra_400", "kodak_portra_endura", "kodak_2383")
        assertEquals("kodak_2383", r.paperId)
        assertFalse(r.fellBack)
    }

    @Test
    fun `负片未选相纸时回退映射默认`() {
        val r = FilmStockMapper.resolvePrintStock("kodak_portra_400", "kodak_portra_endura", null)
        assertEquals("kodak_portra_endura", r.paperId)
        assertFalse(r.fellBack)

        val blank = FilmStockMapper.resolvePrintStock("kodak_portra_400", "kodak_portra_endura", "  ")
        assertEquals("kodak_portra_endura", blank.paperId)
    }

    @Test
    fun `反转片忽略用户相纸并标记回退`() {
        val r = FilmStockMapper.resolvePrintStock("kodak_kodachrome_64", "kodak_endura_premier", "kodak_2383")
        assertEquals("反转片应使用映射占位相纸", "kodak_endura_premier", r.paperId)
        assertTrue("用户选纸被忽略应标记 fellBack", r.fellBack)
    }

    @Test
    fun `反转片未选相纸不算回退`() {
        val r = FilmStockMapper.resolvePrintStock("kodak_kodachrome_64", "kodak_endura_premier", null)
        assertEquals("kodak_endura_premier", r.paperId)
        assertFalse(r.fellBack)
    }

    // ---------- 兼容别名 ----------

    @Test
    fun `历史胶卷名仍可解析（兼容旧记录）`() {
        val aliases = mapOf(
            "CLASSIC CHROME" to "kodak_kodachrome_64",
            "ETERNA" to "kodak_vision3_250d",
            "CN800" to "cinestill_800t",
        )
        aliases.forEach { (name, expect) ->
            assertEquals("旧名 $name 兼容失效", expect, FilmStockMapper.filmStockIdFor(name))
        }
    }

    @Test
    fun `大小写与首尾空格不影响解析`() {
        assertEquals(
            FilmStockMapper.filmStockIdFor("PORTRA 400"),
            FilmStockMapper.filmStockIdFor("  portra 400 ")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `未知胶卷名抛异常而不是静默返回空`() {
        FilmStockMapper.filmStockIdFor("NO SUCH FILM 999")
    }

    // ---------- 色彩微调（放大机滤色片 + 滤色强度） ----------

    @Test
    fun `色彩微调默认零偏移一个键都不发`() {
        // 冻结定值已取消（基线漂移两次：v19 恢复 HAL 加工、RAW 通路上线）：
        // 没动过滑杆 = 0/0 = 纯净基线，印相档不带任何滤色键
        val obj = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_gold_200", "kodak_endura_premier")
        )
        assertEquals(0f, FilmStockMapper.CC_Y_DEFAULT)
        assertEquals(0f, FilmStockMapper.CC_M_DEFAULT)
        assertFalse("默认零偏移不该有 y_filter_shift: $obj", obj.has("y_filter_shift"))
        assertFalse("默认零偏移不该有 m_filter_shift: $obj", obj.has("m_filter_shift"))
        assertFalse("默认零偏移不该有 filter_shift_scale: $obj", obj.has("filter_shift_scale"))
    }

    @Test
    fun `色彩微调显式归零等于关掉`() {
        // 用户在面板上全零 + 强度 0：一个滤色键都不发，回到不滤色的老成色
        val s = FilmStockMapper.DevSettings(ccY = 0f, ccM = 0f, ccScale = null)
        val obj = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_gold_200", "kodak_endura_premier", s)
        )
        assertFalse("显式关掉不该有 y_filter_shift: $obj", obj.has("y_filter_shift"))
        assertFalse("显式关掉不该有 m_filter_shift: $obj", obj.has("m_filter_shift"))
        assertFalse("显式关掉不该有 filter_shift_scale: $obj", obj.has("filter_shift_scale"))
    }

    @Test
    fun `色彩微调印相档非零直发并钳制`() {
        val s = FilmStockMapper.DevSettings(ccY = 0.6f, ccM = -0.3f, ccScale = 6f)
        val obj = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_gold_200", "kodak_endura_premier", s)
        )
        assertEquals(0.6, obj.optDouble("y_filter_shift"), 1e-3)
        assertEquals(-0.3, obj.optDouble("m_filter_shift"), 1e-3)
        assertEquals(6.0, obj.optDouble("filter_shift_scale"), 1e-3)
        // 越界值钳回引擎硬区间 [-1,1]（真机报错确认过的区间）
        val over = FilmStockMapper.DevSettings(ccY = 5f, ccM = -5f)
        val o2 = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_gold_200", "kodak_endura_premier", over)
        )
        assertEquals(1.0, o2.optDouble("y_filter_shift"), 1e-3)
        assertEquals(-1.0, o2.optDouble("m_filter_shift"), 1e-3)
    }

    @Test
    fun `店扫档不受色彩微调影响，签名保持标定值`() {
        // 店扫的滤色片签名是独立标定的（OutputStyleTest 守护），不叠全局色彩微调：
        // 全局 +1.0 会把 Noritsu 的 -1.0 暖调抵消归零，强度增益还会放大签名到失控
        val front = FilmStockMapper.DevSettings(
            outputStyle = FilmStockMapper.OutputStyle.FRONTIER,
            ccY = -0.5f, ccM = 0.45f, ccScale = 6f,
        )
        val fo = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_gold_200", "kodak_endura_premier", front)
        )
        assertEquals(1.0, fo.optDouble("y_filter_shift"), 1e-3)   // 签名原值
        assertEquals(0.8, fo.optDouble("m_filter_shift"), 1e-3)
        assertFalse("店扫档不该带滤色强度", fo.has("filter_shift_scale"))

        val nori = FilmStockMapper.DevSettings(
            outputStyle = FilmStockMapper.OutputStyle.NORITSU,
            ccY = 1.0f, ccM = -0.35f, ccScale = 15f,
        )
        val no = JSONObject(
            FilmStockMapper.buildParamsJson("kodak_gold_200", "kodak_endura_premier", nori)
        )
        assertEquals(-1.0, no.optDouble("y_filter_shift"), 1e-3)  // 签名原值，不被 +1.0 抵消
        assertFalse(no.has("filter_shift_scale"))
    }

    @Test
    fun `色彩微调三键与白名单自洽`() {
        assertTrue(FilmStockMapper.ENGINE_KNOWN_KEYS.contains("y_filter_shift"))
        assertTrue(FilmStockMapper.ENGINE_KNOWN_KEYS.contains("m_filter_shift"))
        assertTrue(FilmStockMapper.ENGINE_KNOWN_KEYS.contains("filter_shift_scale"))
    }

    @Test
    fun `三个档位的 key 都能往返还原`() {
        listOf(FrameFormat.OFF, FrameFormat.FULL, FrameFormat.WHITE).forEach { format ->
            assertEquals(format, FrameFormat.fromKey(format.key))
        }
        assertEquals(FrameFormat.OFF, FrameFormat.fromKey(null))
        assertEquals(FrameFormat.OFF, FrameFormat.fromKey("nope"))
        assertEquals(FrameFormat.FULL, FrameFormat.fromKey("135_half"))   // 旧版半格档迁移
    }

    @Test
    fun `白边档走 App 渲染而不走引擎片框`() {
        assertFalse("白边不该下发 overscan_*", FrameFormat.WHITE.isOn)
        assertTrue("白边必须触发 App 侧外扩", FrameFormat.WHITE.isWhiteBorder)
        assertTrue(FrameFormat.FULL.isOn)
        assertFalse(FrameFormat.FULL.isWhiteBorder)
        assertFalse(FrameFormat.OFF.isOn)
        assertFalse(FrameFormat.OFF.isWhiteBorder)
    }
}
