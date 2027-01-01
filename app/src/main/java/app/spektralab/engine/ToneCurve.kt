package app.spektralab.engine

import android.graphics.Bitmap

/**
 * 末端影调曲线重塑（2027-01-01 同口径 12-31 白天 20 张 + 夜间 6 张标定）。
 *
 * ## 要解决什么
 * 场景自适应 AE 偏置把拍摄端过曝压住后，引擎高光白点被收在 ~205（p99=203.6 /
 * p99.9=205.9，210 以上 0%），画面发闷、不通透；同时两端呈「暗部青且脏
 * （R−B=−9.9、sat 0.58）、中调暖、亮部青且去色（R−B=−8.5、sat 0.09）」的失衡。
 *
 * ## 做法（不动拍摄端曝光、不动引擎物理参数、不动片框）
 * 1. **单调保色高光展开**：Fritsch–Carlson PCHIP 预生成 256 项 LUT，
 *    L≤120 保持恒等、中灰不动；206→245，把挤在 205 的高光平滑展开到 ~235，
 *    ≥250 仍为 0。按 s=f(L)/L 等比缩放 RGB 保色相/饱和度，并对单通道做软肩
 *    避免硬截断。
 * 2. **两端按青偏强度自适应去青**：只削掉负 R−B 的 85%（降 B，不抬 R），
 *    青偏越重削得越多；中性/已暖像素完全不动。因此黑白卷 chroma 保持 0、
 *    Portra/Vision3 等中性卷不会被凭空推暖，偏蓝像素也不会被推成紫块。
 * 3. **暗部按青偏强度去脏**：L<80 向中性灰收的比例随青偏程度缩放（0..45%），
 *    Gold 200 暗部 sat 0.58→0.34，中性卷与黑白卷不受影响。
 * 4. **按卷族高光强度**（[highlightStrengthFor]）：CineStill 800T 基线白点已
 *    达 226，降至 0.25 避免 ≥250；4 支黑白卷降至 0.35 温和展开；反转片禁用。
 *
 * 顺序：片框校色后、银盐颗粒前注入；末端的银盐颗粒按新亮度计算权重，
 * 高光颗粒不会跟着放大。135 片框齿孔带由 [FrameBorderLock.isFrameBand] 排除，
 * 母片模式不注入。
 */
object ToneCurve {

    /** 只削掉青偏的比例（其余 15% 保留，维持各卷自身色温倾向）。 */
    private const val DECYAN_KEEP = 0.15f
    /** 暗部最大向灰收比例，按青偏程度线性缩放（青偏 >=10 灰阶时取满）。 */
    private const val DARK_DESAT_MAX = 0.45f
    private const val CYAN_REF = 10f

    /** 黑白卷：色偏校正对纯中性灰无意义，高光展开减半温和化。 */
    private val BW_STOCKS = setOf(
        "kodak_tri_x_400", "ilford_hp5_plus_400", "kodak_tmax_100",
        "fujifilm_neopan_acros_100_ii",
    )
    /** 反转片（UI 禁用，保险起见不注入）。 */
    private val POSITIVE_STOCKS = setOf(
        "kodak_kodachrome_64", "fujifilm_provia_100f", "fujifilm_velvia_100",
        "kodak_ektachrome_100",
    )

    /**
     * 高光展开强度：按卷基线白点分族，避免高白点卷（CineStill 800T）触顶。
     * 25 支胶卷同 DNG 实测：默认 1.0、CineStill 0.25、黑白 0.35、反转片 0。
     */
    fun highlightStrengthFor(filmStockId: String): Float = when {
        filmStockId in POSITIVE_STOCKS -> 0f
        filmStockId == "cinestill_800t" -> 0.25f
        filmStockId in BW_STOCKS -> 0.35f
        else -> 1f
    }

    /** PCHIP 单调 LUT：锚点 (0,0) (120,120) (160,160) (178,182) (192,206)
     *  (202,228) (206,245) (230,250) (255,255)。 */
    private val LUMA_LUT = floatArrayOf(
        0.00f, 1.00f, 2.00f, 3.00f, 4.00f, 5.00f, 6.00f, 7.00f,
        8.00f, 9.00f, 10.00f, 11.00f, 12.00f, 13.00f, 14.00f, 15.00f,
        16.00f, 17.00f, 18.00f, 19.00f, 20.00f, 21.00f, 22.00f, 23.00f,
        24.00f, 25.00f, 26.00f, 27.00f, 28.00f, 29.00f, 30.00f, 31.00f,
        32.00f, 33.00f, 34.00f, 35.00f, 36.00f, 37.00f, 38.00f, 39.00f,
        40.00f, 41.00f, 42.00f, 43.00f, 44.00f, 45.00f, 46.00f, 47.00f,
        48.00f, 49.00f, 50.00f, 51.00f, 52.00f, 53.00f, 54.00f, 55.00f,
        56.00f, 57.00f, 58.00f, 59.00f, 60.00f, 61.00f, 62.00f, 63.00f,
        64.00f, 65.00f, 66.00f, 67.00f, 68.00f, 69.00f, 70.00f, 71.00f,
        72.00f, 73.00f, 74.00f, 75.00f, 76.00f, 77.00f, 78.00f, 79.00f,
        80.00f, 81.00f, 82.00f, 83.00f, 84.00f, 85.00f, 86.00f, 87.00f,
        88.00f, 89.00f, 90.00f, 91.00f, 92.00f, 93.00f, 94.00f, 95.00f,
        96.00f, 97.00f, 98.00f, 99.00f, 100.00f, 101.00f, 102.00f, 103.00f,
        104.00f, 105.00f, 106.00f, 107.00f, 108.00f, 109.00f, 110.00f, 111.00f,
        112.00f, 113.00f, 114.00f, 115.00f, 116.00f, 117.00f, 118.00f, 119.00f,
        120.00f, 121.00f, 121.99f, 122.98f, 123.96f, 124.94f, 125.91f, 126.88f,
        127.85f, 128.82f, 129.79f, 130.75f, 131.71f, 132.67f, 133.64f, 134.60f,
        135.56f, 136.53f, 137.49f, 138.46f, 139.43f, 140.40f, 141.38f, 142.36f,
        143.34f, 144.33f, 145.33f, 146.32f, 147.33f, 148.34f, 149.36f, 150.38f,
        151.42f, 152.46f, 153.51f, 154.56f, 155.63f, 156.71f, 157.79f, 158.89f,
        160.00f, 161.11f, 162.23f, 163.35f, 164.48f, 165.61f, 166.76f, 167.92f,
        169.09f, 170.27f, 171.48f, 172.70f, 173.95f, 175.22f, 176.52f, 177.84f,
        179.19f, 180.58f, 182.00f, 183.46f, 184.97f, 186.52f, 188.11f, 189.74f,
        191.41f, 193.12f, 194.86f, 196.64f, 198.46f, 200.30f, 202.17f, 204.07f,
        206.00f, 207.91f, 209.80f, 211.69f, 213.62f, 215.63f, 217.75f, 220.01f,
        222.45f, 225.10f, 228.00f, 232.27f, 237.77f, 242.63f, 245.00f, 245.48f,
        245.92f, 246.31f, 246.66f, 246.98f, 247.26f, 247.51f, 247.73f, 247.93f,
        248.11f, 248.27f, 248.41f, 248.54f, 248.66f, 248.77f, 248.88f, 248.99f,
        249.10f, 249.22f, 249.34f, 249.48f, 249.64f, 249.81f, 250.00f, 250.20f,
        250.41f, 250.61f, 250.81f, 251.01f, 251.21f, 251.41f, 251.62f, 251.82f,
        252.01f, 252.21f, 252.41f, 252.61f, 252.81f, 253.01f, 253.21f, 253.41f,
        253.61f, 253.80f, 254.00f, 254.20f, 254.40f, 254.60f, 254.80f, 255.00f,
    )

    /** 单调高光亮度映射，纯函数（单测守护）。 */
    fun toneLuma(luma: Float): Float = LUMA_LUT[luma.toInt().coerceIn(0, 255)]

    /** 单 ARGB 像素映射，保留 alpha；纯函数，便于单测与探针共用同一实现。 */
    fun mapArgb(p: Int, highlightStrength: Float = 1f): Int {
        val r = (p ushr 16) and 0xFF
        val g = (p ushr 8) and 0xFF
        val b = p and 0xFF
        val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val hs = highlightStrength.coerceIn(0f, 1f)
        val target = lum + (toneLuma(lum) - lum) * hs
        var s = target / maxOf(lum, 1f)
        val mx = maxOf(r, g, b)
        if (mx * s > 255f) {
            val safe = (255f - mx) / maxOf(255f - mx * s, 1e-3f)
            s = 1f + (s - 1f) * safe.coerceIn(0f, 1f)
        }
        var r1 = r * s
        var g1 = g * s
        var b1 = b * s
        val lum1 = 0.2126f * r1 + 0.7152f * g1 + 0.0722f * b1
        val wd = 1f - smoothstep(8f, 80f, lum1)
        if (wd > 0f) {
            val cyan = maxOf(0f, -(r1 - b1)) * wd
            b1 -= (1f - DECYAN_KEEP) * cyan
            val desat = DARK_DESAT_MAX * (cyan / CYAN_REF).coerceIn(0f, 1f)
            r1 = lum1 + (r1 - lum1) * (1f - desat)
            g1 = lum1 + (g1 - lum1) * (1f - desat)
            b1 = lum1 + (b1 - lum1) * (1f - desat)
        }
        val wh = smoothstep(120f, 190f, lum1)
        if (wh > 0f) {
            val cyan = maxOf(0f, -(r1 - b1)) * wh
            b1 -= (1f - DECYAN_KEEP) * cyan
        }
        val rr = r1.toInt().coerceIn(0, 255)
        val gg = g1.toInt().coerceIn(0, 255)
        val bb = b1.toInt().coerceIn(0, 255)
        return (p and (0xFF shl 24)) or (rr shl 16) or (gg shl 8) or bb
    }

    /** 在可变 Bitmap 上应用影调曲线，返回改动像素数；失败吞异常不影响冲洗。 */
    fun apply(
        bmp: Bitmap,
        highlightStrength: Float = 1f,
        skipFrameBand: Boolean = false,
    ): Int = runCatching {
        if (!bmp.isMutable || bmp.width < 64 || bmp.height < 64) return@runCatching 0
        val w = bmp.width
        val h = bmp.height
        val row = IntArray(w)
        var changed = 0
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            var touched = false
            for (x in 0 until w) {
                if (skipFrameBand && FrameBorderLock.isFrameBand(x, y, w, h)) continue
                val p = row[x]
                val q = mapArgb(p, highlightStrength)
                if (q != p) {
                    row[x] = q
                    touched = true
                    changed++
                }
            }
            if (touched) bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        changed
    }.onFailure { android.util.Log.w("ToneCurve", "末端影调曲线失败（不影响冲洗）", it) }
        .getOrDefault(0)

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
