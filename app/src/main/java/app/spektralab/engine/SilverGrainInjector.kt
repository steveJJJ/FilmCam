package app.spektralab.engine

import android.graphics.Bitmap
import kotlin.math.sqrt

/**
 * 末端亮度相关银盐颗粒（12-27 AB-B 标定，用户拍板 sigma=7.5 档）。
 *
 * ## 为什么需要 App 侧注入
 * 引擎 `grain_amount` 在 1.3 以上被拒（强梯度实测 2.0/3.0 输出与基线逐字节相同），
 * 且只有全局标量、无亮度权重接口；Gold 200 / Endura Premier 主力卷平坦区
 * 中灰 RMS 仅 2.31、暗部 0.90，缩略图完全看不出颗粒。
 *
 * ## 物理模型（Silver Halide Kodak Gold 200 实扫 + 二项分布）
 * - 亮度权重 `sqrt(l*(1-l)) * (1-l)^0.35`：中灰峰值、暗部略低、高光消失，
 *   中灰归一化到 1.0，使 sigma 对应中灰目标增量。
 * - 三通道部分去相关：共享单色分量 0.72 + 每通道独立分量 0.694（方差和≈1），
 *   避免纯灰度噪点显得「数码」，也避免三通道独立产生彩色噪点。
 * - 团簇：3×3 盒模糊与原噪声按 0.45/0.55 混合，尺度随输出长边线性缩放
 *   （1600px 标定 3×3 → 4080px 约 7×7），保持物理颗粒尺寸一致。
 * - 固定种子 0x5EED + 分块索引派生，确定性可复现；不做联网、不改色彩与曝光。
 *
 * ## 片框排除
 * 片框/齿孔属片基，不参与乳剂成像；调用侧在旋转之前注入，
 * 由 [FrameBorderLock.isFrameBand] 排除 135 齿孔带。
 *
 * 只作用于 RAW 主冲洗链路的非母片帧；母片模式留干净原片。
 */
object SilverGrainInjector {

    const val SIGMA_DEFAULT = 7.5f
    const val SIGMA_MAX = 12f
    /** 标定基准：1600px 长边对应 3×3 团簇。 */
    private const val REF_LONG_EDGE = 1600
    private const val REF_CLUSTER = 3
    private const val TILE_ROWS = 128

    private const val CORR = 0.72f
    private const val INDEP_AMP = 0.694f
    private const val RAW_MIX = 0.45f
    private const val BLUR_MIX = 0.55f
    private val MID_NORM = 2f * sqrt(0.25f) * Math.pow(0.5, 0.35).toFloat()

    /** 团簇核随最终输出分辨率缩放，奇数 3..9。 */
    fun clusterFor(finalLongEdge: Int): Int =
        ((REF_CLUSTER * finalLongEdge / REF_LONG_EDGE.toFloat()).toInt().coerceIn(3, 9)) or 1

    /** 按卷默认强度：仅主力负片（Gold 200 / UltraMax 400）启用 7.5，其余保持引擎原颗粒。 */
    fun defaultSigma(filmStockId: String): Float =
        if (filmStockId == "kodak_gold_200" || filmStockId == "kodak_ultramax_400") SIGMA_DEFAULT else 0f

    /** 亮度权重（纯函数，单测守护「中灰峰值、暗部略低、高光消失」）：中灰归一化到 1.0。 */
    fun weightAt(luma01: Float): Float {
        val lc = luma01.coerceIn(0f, 1f)
        return 2f * sqrt(lc * (1f - lc)) *
            Math.pow(1.0 - lc.toDouble(), 0.35).toFloat() / MID_NORM
    }

    /**
     * 在可变 Bitmap 上注入颗粒，返回改动像素数；sigma<=0 / 不可变 / 尺寸过小直接返回 0。
     * @param finalLongEdge 最终成片（含 RawUpscaler 放大后）的长边，用于计算团簇尺度。
     * @param skipFrameBand 是否跳过 135 片框齿孔带（旋转前横图坐标）。
     */
    fun apply(
        bmp: Bitmap,
        sigma: Float,
        finalLongEdge: Int = maxOf(bmp.width, bmp.height),
        skipFrameBand: Boolean = false,
    ): Int = runCatching {
        if (sigma <= 0f || !bmp.isMutable) return@runCatching 0
        val w = bmp.width
        val h = bmp.height
        if (w < 64 || h < 64) return@runCatching 0
        val s = sigma.coerceIn(0f, SIGMA_MAX)
        val k = clusterFor(finalLongEdge)
        val radius = k / 2
        val tileRows = TILE_ROWS.coerceAtMost(h)

        var changed = 0
        var y0 = 0
        var tileIdx = 0
        while (y0 < h) {
            val y1 = minOf(h, y0 + tileRows)
            val rows = y1 - y0
            val padded = rows + 2 * radius
            val pw = w * padded
            val mono = FloatArray(pw)
            val monoBlur = FloatArray(pw)
            val indep = FloatArray(pw)
            val indepBlur = FloatArray(pw)
            val tmp = FloatArray(pw)
            val rng = FastRng(0x5EEDL + tileIdx * 7919L)
            gaussianInto(rng, mono, pw)
            boxBlur(mono, tmp, monoBlur, w, padded, radius)
            val row = IntArray(w)

            for (ch in 0..2) {
                gaussianInto(rng, indep, pw)
                boxBlur(indep, tmp, indepBlur, w, padded, radius)
                val shift = ch * 8
                val mask = (0xFF shl shift).inv()
                for (y in y0 until y1) {
                    bmp.getPixels(row, 0, w, 0, y, w, 1)
                    val py = y - y0 + radius
                    var touched = false
                    for (x in 0 until w) {
                        if (skipFrameBand && FrameBorderLock.isFrameBand(x, y, w, h)) continue
                        val p = row[x]
                        val r = (p ushr 16) and 0xFF
                        val g = (p ushr 8) and 0xFF
                        val b = p and 0xFF
                        val l = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
                        val weight = weightAt(l)
                        val base = py * w + x
                        val noise = (CORR * (RAW_MIX * mono[base] + BLUR_MIX * monoBlur[base]) +
                            INDEP_AMP * (RAW_MIX * indep[base] + BLUR_MIX * indepBlur[base])) * s * weight
                        val orig = (p ushr shift) and 0xFF
                        val v = (orig + noise).toInt().coerceIn(0, 255)
                        if (v != orig) {
                            row[x] = (p and mask) or (v shl shift)
                            touched = true
                            if (ch == 0) changed++
                        }
                    }
                    if (touched) bmp.setPixels(row, 0, w, 0, y, w, 1)
                }
            }
            y0 = y1
            tileIdx++
        }
        changed
    }.onFailure { android.util.Log.w("SilverGrainInjector", "末端颗粒注入失败（不影响冲洗）", it) }
        .getOrDefault(0)

    /** 6 个 24-bit 均匀数之和，标准差 1；纯整数 xorshift，12MP 帧约 1 秒内完成。 */
    private class FastRng(seed: Long) {
        private var s = seed or 1L
        fun next24(): Long {
            s = s xor (s shl 13)
            s = s xor (s ushr 7)
            s = s xor (s shl 17)
            return s ushr 40
        }
    }

    private fun gaussianInto(rng: FastRng, out: FloatArray, n: Int) {
        val scale = 1.41421356f
        val denom = (1 shl 24).toFloat()
        var i = 0
        while (i < n) {
            out[i] = ((rng.next24() + rng.next24() + rng.next24() +
                rng.next24() + rng.next24() + rng.next24()) / denom - 3f) * scale
            i++
        }
    }

    /** 可分离 k×k 盒模糊，边界按 clamp 补齐，分母恒 k（与探针口径一致）。 */
    private fun boxBlur(src: FloatArray, tmp: FloatArray, dst: FloatArray, w: Int, h: Int, radius: Int) {
        val k = (radius * 2 + 1).toFloat()
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var acc = 0f
                val x0 = (x - radius).coerceAtLeast(0)
                val x1 = (x + radius).coerceAtMost(w - 1)
                for (xx in x0..x1) acc += src[row + xx]
                tmp[row + x] = acc / k
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) {
                var acc = 0f
                val y0 = (y - radius).coerceAtLeast(0)
                val y1 = (y + radius).coerceAtMost(h - 1)
                for (yy in y0..y1) acc += tmp[yy * w + x]
                dst[y * w + x] = acc / k
            }
        }
    }
}
