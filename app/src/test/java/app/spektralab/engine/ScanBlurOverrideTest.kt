package app.spektralab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.json.JSONObject
import java.io.File

/**
 * 扫描柔度（scanner_lens_blur）机身旋钮的契约。
 *
 * 背景：S25U「全场景发糊」真凶是 FRONTIER 档写死的 2.2px 像素级柔化
 * （真机梯度：LAPVAR 从 336 → 7，砍掉 98%）。vc120 先降到 0.3，
 * vc121 按用户拍板改为 1.0；工程面板旋钮仍可手动覆盖（含调回 2.2 做对比）。
 *
 * 这里守护四条不能回归的线：
 *  1) 不设旋钮 = vc121 起两档均用 1.0（vc120 为 0.3，更早 FRONTIER 2.2）；
 *  2) 显式值在**主冲洗路径**（显式传 scanExtraOverride）也必须生效——
 *     只改 scanFinishEntries 会被绕过，这是最容易写错的地方；
 *  3) 印相档没有扫描柔化键，旋钮不得无中生有塞进去。
 */
class ScanBlurOverrideTest {

    @Before
    fun setUp() {
        val f = File("src/main/assets/resources/stock_catalog.json")
        assertTrue("缺少 catalog: ${f.absolutePath}", f.exists())
        FilmStockMapper.installCatalog(
            FilmStockMapper.parseCatalog(f.readText(Charsets.UTF_8))
        )
    }

    private fun json(
        style: FilmStockMapper.OutputStyle,
        blur: Float?,
        useOverride: Boolean = false,
    ): JSONObject {
        val settings = FilmStockMapper.DevSettings(
            outputStyle = style,
            scanLensBlur = blur,
        )
        val override = if (useOverride) {
            FilmStockMapper.scanFinishEntries(style, FilmStockMapper.SCAN_LEVEL_SAFE)
        } else null
        return JSONObject(
            FilmStockMapper.buildParamsJson(
                filmStockId = "kodak_gold_200",
                printStockId = "kodak_gold_200",
                settings = settings,
                includeStyleMark = false,
                scanFinishLevel = FilmStockMapper.SCAN_LEVEL_FULL,
                scanExtraOverride = override,
            )
        )
    }

    @Test
    fun `不设旋钮 FRONTIER 默认已是 1_0`() {
        assertEquals(FilmStockMapper.SCAN_BLUR_DEFAULT.toDouble(),
            json(FilmStockMapper.OutputStyle.FRONTIER, null)
                .getDouble("scanner_lens_blur"), 0.001)
    }

    @Test
    fun `不设旋钮 NORITSU 保持 1_0 现状`() {
        assertEquals(1.0, json(FilmStockMapper.OutputStyle.NORITSU, null)
            .getDouble("scanner_lens_blur"), 0.001)
    }

    @Test
    fun `显式值覆盖 FRONTIER 默认 1_0`() {
        assertEquals(2.2, json(FilmStockMapper.OutputStyle.FRONTIER, 2.2f)
            .getDouble("scanner_lens_blur"), 0.001)
    }

    @Test
    fun `显式 0 是关不是回落档位`() {
        assertEquals(0.0, json(FilmStockMapper.OutputStyle.FRONTIER, 0f)
            .getDouble("scanner_lens_blur"), 0.001)
    }

    @Test
    fun `主冲洗路径 scanExtraOverride 也必须被覆盖`() {
        // 这是最关键的一条：主冲洗显式传 scanExtraOverride，
        // 若覆盖只写在 scanFinishEntries 里，这条会失败。
        val j = json(FilmStockMapper.OutputStyle.FRONTIER, 0.5f, useOverride = true)
        assertEquals(0.5, j.getDouble("scanner_lens_blur"), 0.001)
    }

    @Test
    fun `主冲洗路径不设旋钮仍走档位默认 1_0`() {
        assertEquals(FilmStockMapper.SCAN_BLUR_DEFAULT.toDouble(),
            json(FilmStockMapper.OutputStyle.FRONTIER, null, useOverride = true)
                .getDouble("scanner_lens_blur"), 0.001)
    }

    @Test
    fun `两档柔度一致但风格签名仍拉开`() {
        // vc120 起两档在 scanner_lens_blur 上已无差异（vc121 统一为 1.0），
        // 但 Frontier（对比强）与 Noritsu（平）的味道必须靠其它参数保留，不能被误删。
        val f = json(FilmStockMapper.OutputStyle.FRONTIER, null)
        val n = json(FilmStockMapper.OutputStyle.NORITSU, null)
        assertEquals(1.0, f.getDouble("scanner_lens_blur"), 0.001)
        assertEquals(1.0, n.getDouble("scanner_lens_blur"), 0.001)
        assertTrue(f.getDouble("scene_latitude_rolloff") > n.getDouble("scene_latitude_rolloff"))
        assertTrue(f.getDouble("scene_latitude_max_lift") > n.getDouble("scene_latitude_max_lift"))
    }

    @Test
    fun `印相档不产生扫描柔化键`() {
        val j = json(FilmStockMapper.OutputStyle.PRINT, 1.0f)
        assertFalse("印相档不该有 scanner_lens_blur", j.has("scanner_lens_blur"))
    }

    @Test
    fun `覆盖不影响其它店扫参数`() {
        val j = json(FilmStockMapper.OutputStyle.FRONTIER, 0.3f)
        assertTrue(j.getBoolean("glare_active") == false)
        assertTrue(j.has("scene_latitude_active"))
        assertEquals(2.6, j.getDouble("scene_latitude_rolloff"), 0.001)
    }
}
