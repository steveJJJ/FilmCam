package app.spektralab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.json.JSONObject
import java.io.File

/**
 * 成片「输出风格」三档（印相 / Frontier 扫描 / Noritsu 扫描）的参数生成。
 *
 * 这里只测三件事，其余交给真机：
 *  1) 通路切换字段对不对 —— scan_film 决定走扫描还是走放大机，写错了整卷味道就错了；
 *  2) 新下发的数值落在引擎硬校验区间内 —— 超出区间 setParams 会直接失败；
 *  3) **每个键都是引擎认识的** —— 引擎对未知键报 unknown parameter 并让整帧失败，
 *     output_style 就曾经这样让整卷一帧都出不来（它只该进 EXIF）。
 */
class OutputStyleTest {

    /** 装真实 catalog，让 isPositive（反转片判定）在测试里也是真的。 */
    @Before
    fun setUp() {
        val f = File("src/main/assets/resources/stock_catalog.json")
        assertTrue("缺少 catalog: ${f.absolutePath}", f.exists())
        FilmStockMapper.installCatalog(
            FilmStockMapper.parseCatalog(f.readText(Charsets.UTF_8))
        )
    }

    private fun json(style: FilmStockMapper.OutputStyle): JSONObject =
        fullJson(style, FilmStockMapper.SCAN_LEVEL_FULL)

    private fun fullJson(style: FilmStockMapper.OutputStyle, level: Int): JSONObject =
        JSONObject(
            FilmStockMapper.buildParamsJson(
                filmStockId = "kodak_portra_400",
                printStockId = "kodak_portra_endura",
                settings = FilmStockMapper.DevSettings(outputStyle = style),
                includeStyleMark = false,
                scanFinishLevel = level,
            )
        )

    private fun exifJson(style: FilmStockMapper.OutputStyle): JSONObject =
        JSONObject(
            FilmStockMapper.buildExifParamsJson(
                filmStockId = "kodak_portra_400",
                printStockId = "kodak_portra_endura",
                settings = FilmStockMapper.DevSettings(outputStyle = style),
            )
        )

    @Test
    fun engineParams_neverCarryOurOwnMarkers() {
        // 引擎遇到不认识的键会报 unknown parameter 并让整帧失败。
        // 风格标记只属于 EXIF 快照（拍摄同款要读），绝不能发给引擎。
        for (style in FilmStockMapper.OutputStyle.values()) {
            val o = json(style)
            assertFalse("$style 不该把 output_style 发给引擎", o.has("output_style"))
            assertEquals(style.wire, exifJson(style).getString("output_style"))
        }
    }

    @Test
    fun everyEngineKeyIsKnownToTheEngine() {
        // 拿引擎二进制里核对过的键名集合逐个校验，杜绝下一个 output_style。
        for (style in FilmStockMapper.OutputStyle.values()) {
            val o = json(style)
            for (k in o.keys()) {
                assertTrue(
                    "「$k」不是引擎参数（${style.wire} 档），引擎会报 unknown parameter",
                    k in FilmStockMapper.ENGINE_KNOWN_KEYS
                )
            }
        }
    }

    @Test
    fun printStyle_isNotScanAndSharesWhitePointCorrection() {
        val o = json(FilmStockMapper.OutputStyle.PRINT)
        assertFalse("印相档不该加 scan_film", o.optBoolean("scan_film", false))
        assertFalse(o.has("scanner_lens_blur"))
        assertFalse(o.has("contrast_mask_active"))
        assertFalse(o.has("y_filter_shift"))
        assertFalse(o.has("density_curve_gamma"))
        // 12-28 三档曝光基线统一：白点修正三档共有，印相档不再把高光钉死在 216 窄带
        assertTrue(o.getBoolean("scanner_white_correction"))
        // 12-29 高光宽容度肩部同样三档共有：白点拉伸后仍需把 210–225 窄带展开出层次
        assertTrue(o.getBoolean("scene_latitude_active"))
        assertEquals(FilmStockMapper.HIGHLIGHT_SHOULDER_KNEE.toDouble(), o.getDouble("scene_latitude_highlight_knee"), 1e-6)
        assertEquals(FilmStockMapper.HIGHLIGHT_SHOULDER_ROOM.toDouble(), o.getDouble("scene_latitude_highlight_room"), 1e-6)
        // 印相档必须带相纸，否则放大机那段没有介质
        assertEquals("kodak_portra_endura", o.getString("print_stock"))
    }

    @Test
    fun frontierStyle_hasSoftShoulderAndFixedScanBlur() {
        val o = json(FilmStockMapper.OutputStyle.FRONTIER)
        // 负片必须仍走印相（否则出的是底片），店扫味靠末端参数
        assertFalse(o.optBoolean("scan_film", false))
        assertEquals("kodak_portra_endura", o.getString("print_stock"))
        assertTrue(o.getBoolean("scene_latitude_active"))
        // vc120：2.2px 是真机实测的发糊真凶；vc121 按用户拍板改为 1.0（可见柔化）。
        // Frontier 的风格差异另由 scene_latitude 肩部与滤色片签名承担。
        assertEquals("vc121 起两档统一 1.0", 1.0, o.getDouble("scanner_lens_blur"), 0.001)
    }

    @Test
    fun noritsuStyle_differsByToneNotByScanBlur() {
        val f = json(FilmStockMapper.OutputStyle.FRONTIER)
        val n = json(FilmStockMapper.OutputStyle.NORITSU)
        // vc121 起两档扫描柔度都是 1.0；风格差异靠密度曲线/滤色片/肩部，
        // 不再靠「Frontier 更糊」——那正是用户实测发糊的根源。
        assertEquals(1.0, f.getDouble("scanner_lens_blur"), 0.001)
        assertEquals(1.0, n.getDouble("scanner_lens_blur"), 0.001)
        assertTrue(
            "Frontier 高光更柔 → 肩部 rolloff 更长",
            f.getDouble("scene_latitude_rolloff") > n.getDouble("scene_latitude_rolloff")
        )
        assertTrue(
            "Frontier 抬暗部更多",
            f.getDouble("scene_latitude_max_lift") > n.getDouble("scene_latitude_max_lift")
        )
    }

    @Test
    fun sceneLatitudeValues_stayInsideEngineLimits() {
        // 引擎硬校验：rolloff ∈ [1,4]、max_lift ∈ [0.25,12]、norm ∈ {power,y,max}
        for (style in listOf(
            FilmStockMapper.OutputStyle.FRONTIER,
            FilmStockMapper.OutputStyle.NORITSU,
        )) {
            val o = json(style)
            val rolloff = o.getDouble("scene_latitude_rolloff")
            val lift = o.getDouble("scene_latitude_max_lift")
            val norm = o.getString("scene_latitude_norm")
            assertTrue("$style rolloff=$rolloff 越界", rolloff >= 1.0 && rolloff <= 4.0)
            assertTrue("$style max_lift=$lift 越界", lift >= 0.25 && lift <= 12.0)
            assertTrue("$style norm=$norm 非法", norm in listOf("power", "y", "max"))
        }
    }

    @Test
    fun styleRoundTripsThroughWireValue() {
        for (style in FilmStockMapper.OutputStyle.values()) {
            assertEquals(style, FilmStockMapper.OutputStyle.fromWire(style.wire))
            assertEquals(style, FilmStockMapper.OutputStyle.fromPrefs(style.prefs))
        }
    }

    @Test
    fun dirtyPrefsAndWire_fallBackToPrint() {
        assertEquals(FilmStockMapper.OutputStyle.PRINT, FilmStockMapper.OutputStyle.fromPrefs(99))
        assertEquals(FilmStockMapper.OutputStyle.PRINT, FilmStockMapper.OutputStyle.fromPrefs(-1))
        assertEquals(FilmStockMapper.OutputStyle.PRINT, FilmStockMapper.OutputStyle.fromWire("sp3000"))
        assertEquals(FilmStockMapper.OutputStyle.PRINT, FilmStockMapper.OutputStyle.fromWire(null))
    }

    @Test
    fun negativeFilm_neverGoesThroughScanPath() {
        // 负片走 scan_film 出来的是未反相的底片（橙罩负像、没有色彩）：
        // 负→正是放大机把底片投到相纸上那一步物理完成的，跳过印相就没有正像。
        // scan_film 只属于反转片。
        for (style in FilmStockMapper.OutputStyle.values()) {
            assertFalse(
                "负片在 ${style.wire} 档不该走 scan_film",
                json(style).optBoolean("scan_film", false)
            )
        }
        // 反转片仍必须直扫
        val slide = JSONObject(
            FilmStockMapper.buildParamsJson(
                "kodak_kodachrome_64", "kodak_endura_premier",
                FilmStockMapper.DevSettings(outputStyle = FilmStockMapper.OutputStyle.FRONTIER)
            )
        )
        assertTrue("反转片必须直扫", slide.getBoolean("scan_film"))
    }

    @Test
    fun fullLevelAddsTasteParamsAndSafeLevelIsExactlyTheVerifiedSet() {
        // 完整档比保守档多出滤色片 / gamma / 层间效应；保守档必须只有真机验过的那几个键
        for (style in listOf(
            FilmStockMapper.OutputStyle.FRONTIER,
            FilmStockMapper.OutputStyle.NORITSU,
        )) {
            val full = fullJson(style, FilmStockMapper.SCAN_LEVEL_FULL)
            val safe = fullJson(style, FilmStockMapper.SCAN_LEVEL_SAFE)
            assertTrue("$style 完整档应带滤色片", full.has("y_filter_shift"))
            assertTrue("$style 完整档应带 gamma", full.has("density_curve_gamma"))
            assertTrue("$style 完整档应带层间效应", full.has("dir_couplers_amount"))
            assertFalse("$style 保守档不带滤色片", safe.has("y_filter_shift"))
            assertFalse("$style 保守档不带 gamma", safe.has("density_curve_gamma"))
            // 保守档的键 = 印相档共有白点修正 + 扫描仪模糊 / glare / 宽容度
            assertTrue(safe.has("scanner_lens_blur"))
            assertTrue(safe.has("scanner_white_correction"))
            assertTrue(safe.getBoolean("scanner_white_correction"))
            assertTrue(safe.has("scene_latitude_active"))
        }
    }

    @Test
    fun frontierAndNoritsuPushColourTemperatureOppositeWays() {
        // 方向全部来自真机对照实验的像素统计（matrix_out），别按暗房直觉改：
        //   y_filter_shift 正 = 冷、负 = 暖（效果弱，给到边界 ±1.0）；
        //   m_filter_shift 正 = 青绿、负 = 洋红。
        // 目标味道：Frontier 冷（青绿）、Noritsu 暖（洋红）。
        val f = fullJson(FilmStockMapper.OutputStyle.FRONTIER, FilmStockMapper.SCAN_LEVEL_FULL)
        val n = fullJson(FilmStockMapper.OutputStyle.NORITSU, FilmStockMapper.SCAN_LEVEL_FULL)
        assertTrue("Frontier 偏冷 → 黄滤片给正", f.getDouble("y_filter_shift") > 0)
        assertTrue("Noritsu 偏暖 → 黄滤片给负", n.getDouble("y_filter_shift") < 0)
        assertTrue(
            "Frontier 偏青绿 → 品红滤片给正",
            f.getDouble("m_filter_shift") > n.getDouble("m_filter_shift")
        )
        assertTrue(
            "Frontier 对比更强 → gamma 更大",
            f.getDouble("density_curve_gamma") > n.getDouble("density_curve_gamma")
        )
        assertTrue(
            "Frontier 对比更强 → gamma 更大",
            f.getDouble("density_curve_gamma") > n.getDouble("density_curve_gamma")
        )
    }

    @Test
    fun allOutputStylesShareSameExposureBaseline() {
        // 12-28 三档曝光基线统一：旧的 Frontier +0.18 / Noritsu −0.15 EV 档位偏移
        // 造成同场景印相偏亮、店扫正常，已移除。档位味道只由末端参数承担。
        val p = FilmStockMapper.inputEvFor(
            FilmStockMapper.DevSettings(outputStyle = FilmStockMapper.OutputStyle.PRINT)
        )
        val f = FilmStockMapper.inputEvFor(
            FilmStockMapper.DevSettings(outputStyle = FilmStockMapper.OutputStyle.FRONTIER)
        )
        val n = FilmStockMapper.inputEvFor(
            FilmStockMapper.DevSettings(outputStyle = FilmStockMapper.OutputStyle.NORITSU)
        )
        assertEquals(0f, p, 1e-6f)
        assertEquals("三档曝光基线必须一致（$f vs $p）", p, f, 1e-6f)
        assertEquals("三档曝光基线必须一致（$n vs $p）", p, n, 1e-6f)
    }

    @Test
    fun printExposureNeverMovesWithExposureKnob() {
        // 用户 11-07：「加大是降低曝光…这个也不应该作用于胶片框」。
        // 不管旋钮拧到哪、走哪个店扫档，发给引擎的 print_exposure 必须是同一个数，
        // 否则片框浓度会跟着曝光一起变。
        val locked = FilmStockMapper.PRINT_EXPOSURE_LOCKED.toDouble()
        for (style in FilmStockMapper.OutputStyle.values()) {
            for (ev in listOf(-1.5f, -0.5f, 0f, 0.7f, 1.5f)) {
                val o = JSONObject(
                    FilmStockMapper.buildParamsJson(
                        "kodak_portra_400", "kodak_portra_endura",
                        FilmStockMapper.DevSettings(exposureEv = ev, outputStyle = style),
                    )
                )
                assertEquals("$style / EV=$ev 必须锁死", locked, o.getDouble("print_exposure"), 1e-6)
            }
        }
    }

    @Test
    fun bothScanStylesKeepFullCouplerStrength() {
        // dir_couplers_amount 是**色彩浓度**，1.0 = 胶片自身强度（也是引擎默认值）。
        // 往下调会让画面褪色发冷：实测 0.2 时 R−B 掉 8 个色阶，Noritsu 曾经给 0.6
        // 就被褪冷了，肉眼误判成"色温不对"。浓度属于胶片特性，不用来区分两家扫描仪。
        for (style in listOf(
            FilmStockMapper.OutputStyle.FRONTIER,
            FilmStockMapper.OutputStyle.NORITSU,
        )) {
            assertEquals("$style 必须保持满浓度 1.0", 1.0, json(style).getDouble("dir_couplers_amount"), 1e-9)
        }
    }

    @Test
    fun tasteParams_stayInsideEngineLimitsLearnedOnDevice() {
        // 两个区间都是真机报错原文给的，别再靠猜：
        //   'y_filter_shift'=12.000000 is outside [-1.000000, 1.000000]
        //   DIR couplers 滑杆止于 1.0（超过胶片本身强度后反解曲线无解）
        for (style in listOf(
            FilmStockMapper.OutputStyle.FRONTIER,
            FilmStockMapper.OutputStyle.NORITSU,
        )) {
            val o = json(style)
            val shift = o.getDouble("y_filter_shift")
            assertTrue("$style y_filter_shift=$shift 越界（引擎区间 [-1,1]）", shift >= -1.0 && shift <= 1.0)
            assertTrue("$style 滤色片不该是 0（那样就没色温差了）", shift != 0.0)
            val magenta = o.getDouble("m_filter_shift")
            assertTrue("$style m_filter_shift=$magenta 越界（引擎区间 [-1,1]）", magenta >= -1.0 && magenta <= 1.0)
            val couplers = o.getDouble("dir_couplers_amount")
            assertTrue("$style dir_couplers_amount=$couplers 越界（上限 1.0）", couplers in 0.0..1.0)
        }
    }

    @Test
    fun scanStylesDropPaperGlareAndShareSafeScanBlur() {
        // glare 是纸面反射的环境光；店扫拿的是数字图，没有印相表面
        val f = json(FilmStockMapper.OutputStyle.FRONTIER)
        val n = json(FilmStockMapper.OutputStyle.NORITSU)
        assertFalse(f.getBoolean("glare_active"))
        assertFalse(n.getBoolean("glare_active"))
        // vc121：两档都是 1.0（用户拍板：接受可见柔化换胶片味）。
        // 旧的「Frontier 2.2 抹颗粒」被证实是把 12MP 糊穿的真凶，已弃用。
        assertEquals(1.0, f.getDouble("scanner_lens_blur"), 0.001)
        assertEquals(1.0, n.getDouble("scanner_lens_blur"), 0.001)
    }

    @Test
    fun scanStylesStillShipAValidPrintStock() {
        // 引擎要求 print_stock 是能加载的合法 profile（反转片也是这么兜底的），
        // 扫描档靠 scan_film 跳过放大机，不能靠把 print_stock 留空来切换通路。
        for (style in FilmStockMapper.OutputStyle.values()) {
            assertEquals(style.wire, "kodak_portra_endura", json(style).getString("print_stock"))
        }
    }
}
