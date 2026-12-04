package app.spektralab.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 方案 A（12-05 RAW 全场景发糊）契约：
 *
 * 真机 S25U 定量 —— T3 1.52× zoom 在 Bayer 域预裁把 12.48MP 砍到 5.4MP，
 * 同尺寸锐度 72.4；全分辨率冲洗后再输出裁切 182.8（2.53 倍）。
 *
 * 守护两条不可退让的线：
 *  1. 无片框/无日期走新路径；有片框/有日期必须退回旧预裁（引擎在边缘画的
 *     齿孔/片基/日期会被输出裁切撕掉）。
 *  2. 新路径的裁切矩形与旧 Bayer 预裁**逐像素同一块画面**——视角不漂移，
 *     下游 gateCrop / RawUpscaler / EXIF 口径一寸不动。
 */
class RawOutputCropTest {

    // ---------- 1) 分流规则 ----------

    @Test
    fun `纯色彩母片与默认机身帧走全分辨率新路径`() {
        assertTrue(SpektraProcessor.useFullResThenCrop("""{}"""))
        assertTrue(
            SpektraProcessor.useFullResThenCrop(
                """{"input_cctf_decoding":true,"overscan_active":false,"scanning_unsharp":0}"""
            )
        )
    }

    @Test
    fun `片框开着必须退回旧预裁 否则输出裁切撕掉齿孔片基`() {
        assertTrue(!SpektraProcessor.useFullResThenCrop("""{"overscan_active":true}"""))
        assertTrue(!SpektraProcessor.useFullResThenCrop("""{"overscan_active":true,"overscan_format":"135"}"""))
    }

    @Test
    fun `日期印着必须退回旧预裁 否则输出裁切撕掉引擎印字`() {
        assertTrue(!SpektraProcessor.useFullResThenCrop("""{"date_imprint_active":true}"""))
    }

    @Test
    fun `参数解析不动保守走旧路径`() {
        assertTrue(!SpektraProcessor.useFullResThenCrop("不是 JSON"))
        assertTrue(!SpektraProcessor.useFullResThenCrop(""))
    }

    // ---------- 2) 新路径不改 Bayer 域几何 ----------

    @Test
    fun `跳过zoom预裁时ActiveArea原样保留且无需工作副本`() {
        val dir = createTempDir("fullres")
        val src = java.io.File(dir, "frame_01.dng").apply {
            writeBytes(TestDngFactory.dng160x120(intArrayOf(0, 0, 120, 160)))
        }
        val work = SpektraProcessor.prepareGateDng(
            src.absolutePath, dir, """{"overscan_active":false}""",
            zoomRatio = 1.52f, skipZoomCrop = true,
        )
        // 输入层曝光为 0、也不裁片门 → 没有理由复制 DNG，原底片直接进引擎
        assertEquals(src.absolutePath, work)
        val geo = TestDngFactory.geometry(src.readBytes())!!
        assertEquals(160 to 120, geo.width to geo.height)
        assertEquals(intArrayOf(0, 0, 120, 160).toList(), geo.activeArea!!.toList())
    }

    @Test
    fun `旧路径仍然做zoom预裁 方案A不能波及片框与日期帧`() {
        val dir = createTempDir("legacy")
        val src = java.io.File(dir, "framed.dng").apply {
            writeBytes(TestDngFactory.dng160x120(intArrayOf(0, 0, 120, 160)))
        }
        val work = SpektraProcessor.prepareGateDng(
            src.absolutePath, dir, """{"overscan_active":true,"overscan_format":"135"}""",
            zoomRatio = 1.52f, skipZoomCrop = false,
        )
        assertTrue(work != src.absolutePath)
        val geo = TestDngFactory.geometry(java.io.File(work).readBytes())!!
        // 与 RawGateCropTest 同口径：zoom + 3:2 片门
        assertEquals(102 to 68, geo.width to geo.height)
    }

    // ---------- 3) 输出裁切与旧预裁的几何一致性 ----------

    @Test
    fun `输出裁切矩形与旧Bayer预裁逐像素同一块画面`() {
        // 旧路径：prepareGateDng 把这 16 字节写进 ActiveArea
        val dir = createTempDir("same")
        val src = java.io.File(dir, "frame.dng").apply {
            writeBytes(TestDngFactory.dng160x120(intArrayOf(0, 0, 120, 160)))
        }
        val work = SpektraProcessor.prepareGateDng(
            src.absolutePath, dir, """{"overscan_active":false}""", zoomRatio = 1.35f,
        )
        val aa = TestDngFactory.geometry(java.io.File(work).readBytes())!!.activeArea!!
        // 新路径：cropOutputZoom 内部用的就是同一个 zoomCrop
        val r = SpektraProcessor.zoomCrop(160, 120, 1.35f)
        // ActiveArea(top,left,bottom,right) = (y, x, y+h, x+w)
        assertEquals(r[0], aa[1])            // left = x
        assertEquals(r[1], aa[0])            // top  = y
        assertEquals(r[0] + r[2], aa[3])     // right  = x + w
        assertEquals(r[1] + r[3], aa[2])     // bottom = y + h
    }

    @Test
    fun `真机4080x3060裁到35mm视角尺寸与旧链路一致`() {
        val r = SpektraProcessor.zoomCrop(4080, 3060, FilmStockMapper.T3_ZOOM_RATIO)
        // 旧链路实测：变焦后 2684x2013（4:3），下游片门裁 3:2 → RawUpscaler 补回 4080 级
        assertEquals(2684, r[2])
        assertEquals(2013, r[3])
        assertEquals(0, r[0] % 2)
        assertEquals(0, r[1] % 2)
    }
}
