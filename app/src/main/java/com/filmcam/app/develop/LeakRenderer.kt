package com.filmcam.app.develop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random
import java.io.File
import java.io.FileOutputStream

/**
 * 与 SpektraLab 引擎 `spk_overscan_light` 同构的本地漏光（11-28 对齐）。
 *
 * ## 为什么弃用 Remotion 分形
 * `@remotion/light-leaks` 是**视频转场**：随机相位 + 阈值浸染会把半幅画面
 * 整体染成橙红，边界是一条斜切线；它不是「光从片边漏进来」。真机对照：
 * 引擎 `overscan_leaks=0..4` 的成片只在**片卷长边**出现暖光斑，向画面内指数衰减，
 * 画面中央几乎不受影响。用户 11-28 指出两者效果不一致，故改为逐字对齐引擎算法。
 *
 * ## 引擎真值（上游 `engine/src/pipeline/overscan.cpp` + `engine/src/shaders/overscan.metal`）
 * ```
 * n      = min(12, round(min(6, 1 + 2*leaks) * len))
 * side   = 80% 同一侧，20% 另一侧        // 片卷长边（0=上, 1=下）
 * s      = U(s_lo, s_hi)                 // 沿长边的位置
 * amp    = leaks * kMidGrey * 2^U(0.5, 2.5)
 * sigS   = U(1.2, 4.0)                   // 沿长边的扩散
 * sigT   = U(0.4, 1.3)                   // 向画面内的扩散
 * fog   += amp * exp(-ds^2 / (2*sigS^2)) * exp(-dd / sigT)
 * e     += fog * fog_rgb                 // 2800K 经胶片灵敏度，暖琥珀
 * ```
 * 本地没有片基几何，把 mm 坐标换成归一化画面坐标（长边/短边各按自身尺度缩放），
 * 保留三条不变：**边缘高斯光斑、向内指数衰减、暖色线性加色**。
 *
 * 竖幅片卷的长边在画面左右，横幅在上下——真机竖拍成片的漏光就出现在左右片边。
 *
 * 性能：光斑数固定 <= 8，逐像素先做包围盒早退，只有边缘附近的像素才算 exp，
 * 4K 导出与预览都不需要额外大数组；patternAt/leakAt 是纯函数，供 JVM 单测复现。
 */
object LeakRenderer {

    private const val JPEG_QUALITY = 95
    private const val LINEAR_SCALE = 1024

    // sRGB 8bit → linear(0..1)
    private val S2L = FloatArray(256) { i ->
        val c = i / 255f
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }
    // linear(0..1) → sRGB 8bit（索引步长必须与 encode 的 LINEAR_SCALE 一致）
    private val L2S = ByteArray(LINEAR_SCALE + 1) { i ->
        val c = i / LINEAR_SCALE.toFloat()
        val s = if (c <= 0.0031308f) c * 12.92f
        else 1.055f * c.pow(1f / 2.4f) - 0.055f
        (min(1f, kotlin.math.max(0f, s)) * 255f).roundToInt().toByte()
    }

    private fun Float.pow(p: Float): Float = Math.pow(this.toDouble(), p.toDouble()).toFloat()

    internal fun encode(linear: Float): Int =
        L2S[min(L2S.lastIndex, kotlin.math.max(0, (linear * LINEAR_SCALE).roundToInt()))].toInt() and 0xFF

    /** 一个片边漏光斑：与引擎 OverscanLayout::Leak 字段一一对应。坐标均为归一化 0..1。 */
    data class Blob(
        val s: Float,      // 沿长边的位置
        val side: Int,     // 0=上/左，1=下/右
        val amp: Float,    // 线性加色强度
        val sigS: Float,   // 沿长边扩散（占长边比例）
        val sigT: Float,   // 向内扩散（占短边比例）
    )

    /** seed → 一组光斑。同一 seed 必须与引擎一样完全复现。 */
    internal fun buildBlobs(p: LeakRecipe.Params): List<Blob> {
        val rnd = Random(p.seed xor 0x5EED_1234_5678_9ABCL)
        // 引擎按片长算数量；本地没有物理长度，用强度映射到 2..8 个，避免预览/导出尺寸影响形态。
        val n = (1f + 2f * p.engineLeaks).roundToInt().coerceIn(2, 8)
        val sideBias = rnd.nextInt(2)
        return (0 until n).map {
            Blob(
                s = 0.02f + 0.96f * rnd.nextFloat(),
                side = if (rnd.nextFloat() < 0.8f) sideBias else 1 - sideBias,
                amp = p.localAmount * 2f.pow(0.5f + 2f * rnd.nextFloat()),
                sigS = 0.03f + 0.09f * rnd.nextFloat(),
                sigT = 0.025f + 0.075f * rnd.nextFloat(),
            )
        }
    }

    /** 2800K 暖琥珀经胶片灵敏度后的近似色（线性域），四档只在暖色系内变化，绝不出现绿。 */
    private fun warmRgb(p: LeakRecipe.Params): FloatArray = when (p.paletteIndex) {
        0 -> floatArrayOf(1f, 0.62f, 0.24f)
        1 -> floatArrayOf(1f, 0.56f, 0.20f)
        2 -> floatArrayOf(1f, 0.48f, 0.17f)
        else -> floatArrayOf(1f, 0.40f, 0.14f)
    }

    /**
     * 单个归一化 uv 点的漏光加色（线性域），供 JVM 单测复现。
     * @param portrait true=竖幅（长边在左右），false=横幅（长边在上下）
     */
    internal fun leakAt(u: Float, v: Float, p: LeakRecipe.Params, portrait: Boolean = true): FloatArray {
        val out = FloatArray(3)
        sample(u, v, buildBlobs(p), warmRgb(p), portrait, out)
        return out
    }

    /** 写入调用方提供的 out，逐像素渲染时零分配。 */
    private fun sample(
        u: Float, v: Float, blobs: List<Blob>, warm: FloatArray, portrait: Boolean, out: FloatArray
    ) {
        var sum = 0f
        for (b in blobs) {
            val s = if (portrait) v else u
            val ds = s - b.s
            if (abs(ds) > 3f * b.sigS) continue
            val dd = if (portrait) {
                if (b.side == 0) u else 1f - u
            } else {
                if (b.side == 0) v else 1f - v
            }
            if (dd > 5f * b.sigT) continue
            val q = ds / b.sigS
            sum += b.amp * exp(-0.5f * q * q - dd / b.sigT)
        }
        val a = min(1f, sum)
        out[0] = a * warm[0]
        out[1] = a * warm[1]
        out[2] = a * warm[2]
    }

    /** 原地叠加漏光到可变 Bitmap（inMutable=true）。Screen 混合 + 早退，逐像素零分配。 */
    fun apply(src: Bitmap, params: LeakRecipe.Params): Bitmap {
        require(src.isMutable) { "漏光叠加要求 inMutable=true 的 Bitmap" }
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val blobs = buildBlobs(params)
        val warm = warmRgb(params)
        val portrait = h >= w
        val invW = 1f / w
        val invH = 1f / h
        val add = FloatArray(3)   // 复用，逐像素零分配
        var i = 0
        for (y in 0 until h) {
            val v = (y + 0.5f) * invH
            for (x in 0 until w) {
                val u = (x + 0.5f) * invW
                sample(u, v, blobs, warm, portrait, add)
                if (add[0] > 0f) {
                    val p = pixels[i]
                    // Screen：1-(1-dst)*(1-leak)，光加上去让高光溢出（与引擎「额外曝光」同向）
                    val r = 1f - (1f - S2L[(p shr 16) and 0xFF]) * (1f - add[0])
                    val g = 1f - (1f - S2L[(p shr 8) and 0xFF]) * (1f - add[1])
                    val b = 1f - (1f - S2L[p and 0xFF]) * (1f - add[2])
                    pixels[i] = (0xFF000000.toInt()) or
                        (encode(r) shl 16) or (encode(g) shl 8) or encode(b)
                }
                i++
            }
        }
        src.setPixels(pixels, 0, w, 0, 0, w, h)
        return src
    }

    /** JPEG 通路：解码 → 叠加 → 回写（与白边档同一口径的二次 95 压缩）。 */
    fun applyToJpeg(file: File, params: LeakRecipe.Params) {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: throw IllegalStateException("漏光叠加：解码失败 ${file.absolutePath}")
        val mutable = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
        try {
            apply(mutable, params)
            FileOutputStream(file).use { out ->
                check(mutable.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                    "漏光叠加：JPEG 压缩失败"
                }
            }
        } finally {
            if (mutable !== bmp && !mutable.isRecycled) mutable.recycle()
            if (!bmp.isRecycled) bmp.recycle()
        }
    }
}
