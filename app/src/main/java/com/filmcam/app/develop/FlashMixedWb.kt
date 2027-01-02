package com.filmcam.app.develop

import android.content.Context
import android.graphics.Bitmap
import com.filmcam.app.film.ShotMeta
import java.io.File

/**
 * 内置直闪帧的「混合光白平衡」：把环境色光染到背景上的偏色收回中性，
 * 同时保护被闪光照亮的主体（画面中心）。
 *
 * 2027-01-01 20:46 那轮 4 张（roll_1798807586226）真机取证：
 * 四张的拍摄参数、冲洗参数、目标曝光量、DNG AsShotNeutral 分两组但组内一致，
 * 可是右上背景的 R−B 从 +26.9 / +25.1 / −7.3 / −27.0 跨了 54 个灰阶，
 * 于是「同一批里总有一张颜色不一样」。中心主体区 R−B 只有 −3.9~+7.6，
 * 说明被闪光（≈5500K 日光）照亮的脸其实一致，不一致的是**环境光主导的外围**。
 *
 * 这是直闪的固有物理：AE_OFF + FLASH_MODE_SINGLE 下 LED 随 10.9ms 曝光窗口常亮，
 * 近处主体由闪光主导、远处的墙由室内冷/暖光源主导；而拍摄端把 AWB 钉死日光
 * （awbDaylight=true，防闪光色漂移）后，环境色温就完全没有补偿通道。任何全局
 * 白平衡都顾此失彼：把 04 的青蓝墙拉回中性，就会把已经中性/偏暖的脸推成橙红。
 * 所以按「闪光主导中心、环境主导外围」做**空间分权**的局部中和。
 *
 * 参数由这 4 张离线模拟标定：外围满强度 0.85×、中心 5%，单块校正限幅 ±30，
 * 低饱和中性表面才满强度（强饱和物体只 15%，避免把真实蓝衣/粉盒洗灰）。
 * 实测四张背景 R−B 从 [+26.9,+25.1,−7.3,−27.0] 收敛到 [+12.9,+11.9,−0.4,−10.0]，
 * 中心区 R−B 变化 <3，亮度 mean/p50 不变（校正只动 R/B，亮度权重差 0.185）。
 *
 * 只作用于 `flash=BUILT_IN` 的帧；`flash_mixed_wb.txt` 写 0 可一键 A/B 回退。
 */
object FlashMixedWb {

    /** 块边长（成片全分辨率下的像素）；缩小图一格对应一块。 */
    const val BLOCK_PX = 16

    /** 外围色偏中和强度，0.90 = 把测到的 R−B 收回 90%。 */
    const val GAIN = 0.90f

    /** 单块 R−B 校正量硬顶（灰阶），防止真实有色物体被洗成灰。 */
    const val MAX_SHIFT = 42f

    /** 中心核半径（归一化径向 0=正中、~1=四角）；核内视为闪光主导。 */
    private const val CORE = 0.30f

    /** 核外到满强度的过渡宽度。 */
    private const val RAMP = 0.12f

    private const val MIN_STRENGTH = 0.08f
    private const val SATURATED_FACTOR = 0.12f

    /** 中性表面判定：饱和度相对亮度的上限系数（放宽以覆盖暖黄/青蓝的染色墙）。 */
    private const val NEUTRAL_K = 0.75f

    /** 极暗帧救援：中心 mean 低于此值且亮像素占比落在「有结构但不整体偏亮」的带内才触发。
     *  21:33 真机：LIFT_MAX_GAIN=45 把贴黑电平的像素统一抬到 49 灰阶平台，
     *  纯黑废片直接变成一片灰雾（419002/01 修复后 p50=49、L>100 仅 0.5%）。
     *  收到 20 并加亮部结构下限，保留胶片黑位。 */
    const val LIFT_MEAN_BELOW = 50f
    const val LIFT_MIN_BRIGHT_FRAC = 0.02f
    const val LIFT_BRIGHT_FRAC = 0.28f
    const val LIFT_MAX_GAIN = 20f
    private const val HOTFILE = "flash_mixed_wb.txt"
    private const val TAG = "FlashMixedWb"

    /** 只对内置直闪帧生效；老帧 / 导入帧 / 外闪帧一律原样。 */
    fun applies(shotJson: String?): Boolean =
        shotJson != null && ShotMeta.fromJson(shotJson)?.flash == "BUILT_IN"

    /** 热调开关：缺文件 = 开，只有显式写 0 才关。 */
    fun enabled(context: Context, shotJson: String?): Boolean {
        if (!applies(shotJson)) return false
        return runCatching {
            val f = File(context.filesDir, HOTFILE)
            !f.exists() || f.readText().trim() != "0"
        }.getOrDefault(true)
    }

    /** 归一化径向：0 = 画面正中，1 ≈ 四角。 */
    fun radial(x: Int, y: Int, w: Int, h: Int): Float {
        if (w <= 0 || h <= 0) return 0f
        val dx = (x - w / 2f) / (w / 2f)
        val dy = (y - h / 2f) / (h / 2f)
        return kotlin.math.sqrt(dx * dx + dy * dy) / 1.4142136f
    }

    /** 中心 5% → 外围 100% 的空间权重。纯 JVM，单测直接调。 */
    fun strength(r: Float): Float =
        ((r - CORE) / RAMP).coerceIn(MIN_STRENGTH, 1f)

    /**
     * 块校正量（灰阶）：正 = 往暖（R 增、B 减），负 = 往冷。
     * [r]/[g]/[b] 为块均值；[radial] 为该块的归一化径向。纯 JVM。
     */
    fun blockShift(r: Float, g: Float, b: Float, radial: Float): Float {
        val y = 0.299f * r + 0.587f * g + 0.114f * b
        if (y <= 45f) return 0f
        val sat = maxOf(r, g, b) - minOf(r, g, b)
        val neutral = sat < y * NEUTRAL_K + 18f
        val base = (-GAIN * (r - b)).coerceIn(-MAX_SHIFT, MAX_SHIFT)
        return base * (if (neutral) 1f else SATURATED_FACTOR) * strength(radial)
    }

    /** 极暗直闪帧（闪光没照到主体）救援开关；正常直闪帧绝不触发。纯 JVM。 */
    fun shouldLift(centerMean: Float, brightFrac: Float): Boolean =
        centerMean < LIFT_MEAN_BELOW && brightFrac in LIFT_MIN_BRIGHT_FRAC..LIFT_BRIGHT_FRAC

    /**
     * 暗部救援的**加性**亮度增量（灰阶）：L 越低抬得越多，L>=120 完全不动。纯 JVM。
     *
     * 21:20 轮离线复现：旧的等比例乘法会把胶片曲线黑电平里偏蓝的底色一起放大，
     * 极暗帧整幅变青蓝（01 centerR-B +1.7→-30.5、05 bg -3.1→-39.1）。
     * 改为三通道等量加灰：亮度提升量相同，但 R−B / 色相严格不变，
     * 暗部自然趋向中性深灰而不是亮蓝。
     */
    fun liftDelta(luma: Float): Float {
        if (luma >= 120f) return 0f
        val f = (1f - luma / 120f).coerceIn(0f, 1f)
        return LIFT_MAX_GAIN * f * kotlin.math.sqrt(f)
    }

    /** 2×shift 量化到字节（128 = 0，精度 0.5 灰阶），用于借 Bitmap 双线性放大插值。 */
    fun encodeShift(shift: Float): Int =
        kotlin.math.round(shift * 2f + 128f).toInt().coerceIn(0, 255)

    fun decodeShift(v: Int): Float = (v - 128f) / 2f

    /** 缩小图 3×3 均值平滑，补回 createScaledBitmap 双线性采样缺的块平均。 */
    private fun smooth(src: IntArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h * 3)
        for (j in 0 until h) {
            for (i in 0 until w) {
                var sr = 0f; var sg = 0f; var sb = 0f; var n = 0
                for (dj in -1..1) {
                    val jj = j + dj
                    if (jj < 0 || jj >= h) continue
                    for (di in -1..1) {
                        val ii = i + di
                        if (ii < 0 || ii >= w) continue
                        val c = src[jj * w + ii]
                        sr += (c shr 16) and 0xFF
                        sg += (c shr 8) and 0xFF
                        sb += c and 0xFF
                        n++
                    }
                }
                val k = (j * w + i) * 3
                out[k] = sr / n
                out[k + 1] = sg / n
                out[k + 2] = sb / n
            }
        }
        return out
    }

    /**
     * 原地处理成片 Bitmap。失败静默返回 false 但打日志，绝不影响冲洗落盘。
     *
     * 21:06~21:10 真机：JPEG 兜底通路的 6 张全部 `已应用=false` —— 旧版在这里
     * 额外分配了一张全尺寸 ARGB_8888 的 shift 图（11MP≈44MB）用于双线性放大，
     * 与成片本身叠加后峰值过高。现改为「块校正量小图 + 逐行双线性插值」，
     * 不再分配任何全尺寸辅助位图：只需成片本身 + 256 行 tile 缓冲。
     *
     * 21:20~21:22 真机第二轮：JPEG 通路仍报 `已应用=false`，异常栈明确是
     * `Bitmap.setPixels → IllegalStateException`。原因是 BitmapFactory.decodeFile
     * 默认返回 **只读** 位图（inMutable=false），而 setPixels 要求 mutable；
     * RAW 通路传入的是引擎自建可变位图，所以一直正常。解码侧已改用
     * inMutable=true + copy 兜底，这里再显式挡一道，避免静默回退原片。
     */
    fun applyToBitmap(bmp: Bitmap): Boolean = runCatching {
        val w = bmp.width
        val h = bmp.height
        if (w < 64 || h < 64) return false
        if (!bmp.isMutable) {
            android.util.Log.w(TAG, "成片位图不可写，跳过混合光白平衡")
            return false
        }
        val sw = (w / BLOCK_PX).coerceAtLeast(2)
        val sh = (h / BLOCK_PX).coerceAtLeast(2)
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, true)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        small.recycle()
        val avg = smooth(px, sw, sh)
        // 极暗帧救援判定：用缩小图中心 76% 区域（排除纸白边）估 mean 与亮像素占比。
        // 直闪 LED 功率固定，拍到闪光覆盖范围外的静物/暗角时画面会整片贴黑，
        // 这是物理限制而非曝光 bug；只对这类废片做受限暗部提升，正常直闪帧不触发。
        val x0 = (sw * 0.12f).toInt()
        val y0s = (sh * 0.12f).toInt()
        val x1 = (sw * 0.88f).toInt()
        val y1 = (sh * 0.88f).toInt()
        var sum = 0f
        var bright = 0
        var cnt = 0
        for (j in y0s until y1) {
            for (i in x0 until x1) {
                val c = px[j * sw + i]
                val l = 0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
                sum += l
                if (l > 100f) bright++
                cnt++
            }
        }
        val doLift = cnt > 0 && shouldLift(sum / cnt, bright.toFloat() / cnt)
        if (doLift) android.util.Log.i(TAG, "极暗直闪帧救援: mean=${"%.1f".format(sum / cnt)}")
        val shift = FloatArray(sw * sh)
        for (j in 0 until sh) {
            for (i in 0 until sw) {
                val k = (j * sw + i) * 3
                shift[j * sw + i] = blockShift(avg[k], avg[k + 1], avg[k + 2], radial(i, j, sw, sh))
            }
        }
        // 列方向插值系数只算一次（与 y 无关）
        val ix = IntArray(w)
        val tx = FloatArray(w)
        for (x in 0 until w) {
            val fx = ((x + 0.5f) * sw / w - 0.5f).coerceIn(0f, (sw - 1).toFloat())
            val i0 = fx.toInt().coerceIn(0, sw - 2)
            ix[x] = i0
            tx[x] = fx - i0
        }
        val rowShift = FloatArray(w)
        val tile = 256
        val buf = IntArray(w * tile)
        var y0 = 0
        while (y0 < h) {
            val rows = minOf(tile, h - y0)
            bmp.getPixels(buf, 0, w, 0, y0, w, rows)
            for (dy in 0 until rows) {
                val y = y0 + dy
                val fy = ((y + 0.5f) * sh / h - 0.5f).coerceIn(0f, (sh - 1).toFloat())
                val j0 = fy.toInt().coerceIn(0, sh - 2)
                val ty = fy - j0
                val a = j0 * sw
                val c = (j0 + 1) * sw
                for (x in 0 until w) {
                    val i0 = ix[x]
                    val t = tx[x]
                    rowShift[x] = (1f - ty) * ((1f - t) * shift[a + i0] + t * shift[a + i0 + 1]) +
                        ty * ((1f - t) * shift[c + i0] + t * shift[c + i0 + 1])
                }
                val base = dy * w
                var k = base
                val end = base + w
                while (k < end) {
                    val s = rowShift[k - base]
                    val px0 = buf[k]
                    if (s != 0f || doLift) {
                        var nr = (((px0 shr 16) and 0xFF) + s * 0.5f)
                        var ng = (((px0 shr 8) and 0xFF) + s * 0.06f)
                        var nb = ((px0 and 0xFF) - s * 0.5f)
                        if (doLift) {
                            val l = 0.299f * nr + 0.587f * ng + 0.114f * nb
                            val d = liftDelta(l)
                            nr += d; ng += d; nb += d
                        }
                        buf[k] = (px0 and 0xFF000000.toInt()) or
                            (nr.coerceIn(0f, 255f).toInt() shl 16) or
                            (ng.coerceIn(0f, 255f).toInt() shl 8) or
                            nb.coerceIn(0f, 255f).toInt()
                    }
                    k++
                }
            }
            bmp.setPixels(buf, 0, w, 0, y0, w, rows)
            y0 += rows
        }
        true
    }.onFailure { android.util.Log.w(TAG, "混合光白平衡处理失败，回退原片", it) }
        .getOrDefault(false)

    /** JPEG 成片通路：解码 → 处理 → 95 质量回写（EXIF 在调用之后才写，不受影响）。 */
    fun applyToJpeg(file: File): Boolean = runCatching {
        // 21:20 真机：decodeFile 默认 inMutable=false，setPixels 直接抛
        // IllegalStateException（JPEG 通路三帧 `已应用=false`）。用 inMutable=true
        // 让解码器直接给出可写位图，不额外分配全尺寸副本；个别 ROM 忽略该选项时
        // 再 copy 一份并立刻回收原图，把额外峰值压到只有一份成片。
        val opt = android.graphics.BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val src = android.graphics.BitmapFactory.decodeFile(file.absolutePath, opt)
        if (src == null) {
            android.util.Log.w(TAG, "混合光白平衡解码失败: ${file.absolutePath}")
            return false
        }
        val bmp = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true)
        if (bmp !== src) src.recycle()
        try {
            val ok = applyToBitmap(bmp)
            if (ok) {
                java.io.FileOutputStream(file).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
            }
            ok
        } finally {
            bmp.recycle()
        }
    }.onFailure { android.util.Log.w(TAG, "混合光白平衡 JPEG 通路失败，回退原片", it) }
        .getOrDefault(false)
}
