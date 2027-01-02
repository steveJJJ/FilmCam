package com.filmcam.app.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import app.spektralab.engine.FilmStockMapper
import app.spektralab.engine.SilverGrainInjector
import app.spektralab.engine.ToneCurve
import app.spektralab.engine.SpektraProcessor
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.util.Random
import kotlin.math.sqrt

/**
 * 仅 debug 包存在的「同 DNG 多格 A/B」标定探针（离线标定，不拍照、不碰相册/母片）。
 *
 * 输入：外部私有目录 `ab_in.dng`（从现有 negatives 母片只读复制一份），
 *       可选 `ab_cases.json`：
 *       `[{"name":"0_base","extra":{},"post_grain":0.0,"long_edge":1600}, ...]`
 *       - `extra`：引擎参数覆写（先过 probeRejectedKeys 预检）
 *       - `post_grain`：引擎输出后注入的银盐颗粒目标中灰 RMS（灰阶，0=关）
 *       缺省时跑内置四格。
 * 输出：`ab_out/<name>.jpg` + `ab_done.txt`（含引擎参数预检与每格最终 JSON）。
 *
 * 为什么需要 `post_grain`：引擎 `grain_amount` 在 1.3 以上被拒（强梯度实测），
 * 且只有全局标量、无亮度权重接口。末端颗粒按 Silver Halide 的 Kodak Gold 200
 * 实扫形状 `sqrt(l*(1-l))` 加高光抑制，三通道部分去相关，绕开引擎上限做梯度标定。
 * 本探针只用于定性/半定量选定方向，生产代码不受影响。
 */
class FilmAbProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread { run() }.start()
    }

    private data class Case(
        val name: String,
        val entries: List<Pair<String, String>>,
        val longEdge: Int,
        val postGrain: Float,
        val production: Boolean = false,
        val dngGainEv: Double = 0.0,
        val removeKeys: List<String> = emptyList(),
        val postTone: Boolean = false,
        val filmStock: String = "kodak_gold_200",
        val printStock: String = "kodak_endura_premier",
    )

    private fun run() {
        val log = StringBuilder()
        try {
            val dir = checkNotNull(getExternalFilesDir(null)) { "外部私有目录不可用" }
            val src = File(dir, "ab_in.dng")
            check(src.isFile) { "缺少 ${src.absolutePath}" }
            val outDir = File(dir, "ab_out")
            outDir.deleteRecursively()
            outDir.mkdirs()

            fun baseFor(stock: String, print: String): String {
                val settings = FilmStockMapper.readDevSettings(applicationContext, stock)
                return FilmStockMapper.buildParamsJson(
                    stock, print, settings,
                    includeStyleMark = false,
                    extraEntries = emptyList(),
                    filmFormatMm = 36f,
                )
            }
            val baseJson = baseFor("kodak_gold_200", "kodak_endura_premier")
            val prodSigma = FilmStockMapper.readSilverGrainSigma(applicationContext, "kodak_gold_200")
            log.append("BASE_SETTINGS halation=${FilmStockMapper.defaultHalationAmount("kodak_gold_200")} prodSigma=$prodSigma\n")
            log.append("BASE $baseJson\n")

            val spec = File(dir, "ab_cases.json")
            val cases = ArrayList<Case>()
            if (spec.isFile) {
                val arr = JSONArray(spec.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val ex = o.optJSONObject("extra")
                    val entries = ArrayList<Pair<String, String>>()
                    if (ex != null) {
                        val keys = ex.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            entries.add(k to ex.get(k).toString())
                        }
                    }
                    val rm = ArrayList<String>()
                    val rmArr = o.optJSONArray("remove_keys")
                    if (rmArr != null) {
                        for (j in 0 until rmArr.length()) rm.add(rmArr.getString(j))
                    }
                    cases.add(Case(
                        o.getString("name"),
                        entries,
                        o.optInt("long_edge", 1600).coerceIn(320, 2048),
                        o.optDouble("post_grain", 0.0).toFloat().coerceIn(0f, 12f),
                        o.optBoolean("use_production", false),
                        o.optDouble("dng_gain_ev", 0.0).coerceIn(-3.0, 3.0),
                        rm,
                        o.optBoolean("post_tone", false),
                        o.optString("film_stock", "kodak_gold_200"),
                        o.optString("print_stock", "kodak_endura_premier"),
                    ))
                }
            } else {
                cases.add(Case("0_baseline", emptyList(), 1600, 0f))
                cases.add(Case("1_tone", listOf(
                    "scene_latitude_active" to "true",
                    "scene_latitude_rolloff" to "1.5",
                    "scene_latitude_max_lift" to "0.8",
                    "scanner_white_correction" to "true",
                ), 1600, 0f))
                cases.add(Case("2_texture", listOf(
                    "halation_amount" to "1.5", "grain_amount" to "1.3",
                ), 1600, 0f))
                cases.add(Case("3_combined", listOf(
                    "scene_latitude_active" to "true",
                    "scene_latitude_rolloff" to "1.5",
                    "scene_latitude_max_lift" to "0.8",
                    "scanner_white_correction" to "true",
                    "halation_amount" to "1.5", "grain_amount" to "1.3",
                ), 1600, 0f))
            }

            val candidates = LinkedHashMap<String, String>()
            cases.forEach { c -> c.entries.forEach { (k, v) -> candidates[k] = v } }
            val rejected = SpektraProcessor.probeRejectedKeys(
                applicationContext, baseJson, candidates.map { it.key to it.value }
            )
            log.append("REJECTED ${rejected.toList()}\n")

            for (c in cases) {
                val entries = c.entries.filter { it.first !in rejected }
                val caseBase = baseFor(c.filmStock, c.printStock)
                val stripped = if (c.removeKeys.isEmpty()) caseBase else {
                    val obj = org.json.JSONObject(caseBase)
                    c.removeKeys.forEach { obj.remove(it) }
                    obj.toString()
                }
                val json = entries.fold(stripped) { acc, (k, v) ->
                    SpektraProcessor.mergeParams(acc, mapOf(k to v))
                }
                val out = File(outDir, "${c.name}.jpg")
                var workDng: File? = null
                try {
                    // 模拟不同 ISP 引导目标对应的输入层曝光：只对 DNG 工作副本施加线性增益，
                    // 不碰 ab_in.dng 原件、相册与母片。
                    val dngPath = if (kotlin.math.abs(c.dngGainEv) > 1e-6) {
                        val copy = File(dir, "ab_work_${c.name}.dng")
                        src.copyTo(copy, overwrite = true)
                        workDng = copy
                        val layout = checkNotNull(SpektraProcessor.readDngGainLayout(copy)) { "DNG 增益布局解析失败" }
                        SpektraProcessor.applyDngGain(copy, layout, c.dngGainEv)
                        copy.absolutePath
                    } else src.absolutePath
                    val dims = SpektraProcessor.renderRawProbeFrame(
                        applicationContext, dngPath, json, out.absolutePath, c.longEdge, 0f
                    )
                    if (dims != null) {
                        if (c.postTone) applyTone(out, c.filmStock)
                        if (c.postGrain > 0f) {
                            if (c.production) applyProductionGrain(out, c.postGrain)
                            else applySilverGrain(out, c.postGrain)
                        }
                    }
                    log.append("CASE ${c.name} ok=${dims != null} dims=${dims?.first}x${dims?.second} " +
                        "kb=${if (out.exists()) out.length() / 1024 else 0} " +
                        "stock=${c.filmStock} print=${c.printStock} " +
                        "post_tone=${c.postTone} post_grain=${c.postGrain} production=${c.production} " +
                        "dng_gain_ev=${c.dngGainEv} entries=$entries json=$json\n")
                } catch (e: Throwable) {
                    Log.w("FilmAbProbe", "case ${c.name} failed", e)
                    log.append("CASE ${c.name} ok=false error=${e.message} entries=$entries\n")
                } finally {
                    runCatching { workDng?.delete() }
                }
                System.gc()
            }
        } catch (t: Throwable) {
            Log.w("FilmAbProbe", "probe failed", t)
            log.append("ERROR ${t.message}\n")
        } finally {
            File(checkNotNull(getExternalFilesDir(null)), "ab_done.txt").writeText(log.toString())
        }
    }

    /** 生产口径复验：直接走 [ToneCurve.apply]，与冲洗链路同一实现。 */
    private fun applyTone(jpeg: File, filmStock: String) {
        val strength = ToneCurve.highlightStrengthFor(filmStock)
        if (strength <= 0f) return
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val bmp = BitmapFactory.decodeFile(jpeg.absolutePath, opts) ?: return
        val changed = ToneCurve.apply(bmp, strength, skipFrameBand = false)
        Log.i("FilmAbProbe", "production tone stock=$filmStock strength=$strength changed=$changed")
        FileOutputStream(jpeg).use { bmp.compress(Bitmap.CompressFormat.JPEG, 98, it) }
        bmp.recycle()
    }

    /** 生产口径复验：直接走 [SilverGrainInjector.apply]，与冲洗链路同一实现。 */
    private fun applyProductionGrain(jpeg: File, sigma: Float) {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val bmp = BitmapFactory.decodeFile(jpeg.absolutePath, opts) ?: return
        val changed = SilverGrainInjector.apply(
            bmp, sigma, finalLongEdge = maxOf(bmp.width, bmp.height), skipFrameBand = false
        )
        Log.i("FilmAbProbe", "production grain sigma=$sigma changed=$changed")
        FileOutputStream(jpeg).use { bmp.compress(Bitmap.CompressFormat.JPEG, 98, it) }
        bmp.recycle()
    }

    /**
     * 末端亮度相关银盐颗粒：中灰峰值、暗部略低、高光消失，三通道部分去相关 + 3x3 团簇。
     * 固定种子保证各档颗粒位置一致，目视差异只来自幅度。
     */
    private fun applySilverGrain(jpeg: File, sigma: Float) {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val bmp = BitmapFactory.decodeFile(jpeg.absolutePath, opts) ?: return
        val w = bmp.width
        val h = bmp.height
        val n = w * h
        val pixels = IntArray(n)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        val rng = Random(0x5EEDL)
        val mono = approximateGaussian(rng, n)
        val monoBlur = boxBlur3(mono, w, h)
        val indep = FloatArray(n)
        val indepBlur = FloatArray(n)

        // Silver Halide Kodak Gold 200 实扫形状：sqrt(l*(1-l))，再乘高光抑制。
        // 中灰 l=0.5 时归一化到 1.0，使 sigma 约为中灰目标 RMS。
        val midNorm = 2f * sqrt(0.25f) * (0.5f).pow(0.35f)
        val corr = 0.72f
        val indepAmp = 0.694f

        for (ch in 0..2) {
            approximateGaussianInto(rng, indep, n)
            boxBlur3Into(indep, indepBlur, w, h)
            val shift = ch * 8
            for (i in 0 until n) {
                val p = pixels[i]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val l = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
                val lc = l.coerceIn(0f, 1f)
                val weight = 2f * sqrt(lc * (1f - lc)) * (1f - lc).pow(0.35f) / midNorm
                val noise = (corr * (0.45f * mono[i] + 0.55f * monoBlur[i]) +
                    indepAmp * (0.45f * indep[i] + 0.55f * indepBlur[i])) * sigma * weight
                val orig = (p ushr shift) and 0xFF
                val v = (orig + noise).toInt().coerceIn(0, 255)
                pixels[i] = (p and (0xFF shl shift).inv()) or (v shl shift)
            }
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        FileOutputStream(jpeg).use { bmp.compress(Bitmap.CompressFormat.JPEG, 98, it) }
        bmp.recycle()
    }

    private fun approximateGaussian(rng: Random, n: Int): FloatArray {
        val out = FloatArray(n)
        approximateGaussianInto(rng, out, n)
        return out
    }

    /** 6 个均匀分布之和，标准差 1（比 nextGaussian 快很多，尾部足够）。 */
    private fun approximateGaussianInto(rng: Random, out: FloatArray, n: Int) {
        val scale = 1.41421356f
        for (i in 0 until n) {
            out[i] = (rng.nextDouble() + rng.nextDouble() + rng.nextDouble() +
                rng.nextDouble() + rng.nextDouble() + rng.nextDouble() - 3.0).toFloat() * scale
        }
    }

    private fun boxBlur3(src: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(src.size)
        boxBlur3Into(src, out, w, h)
        return out
    }

    private fun boxBlur3Into(src: FloatArray, dst: FloatArray, w: Int, h: Int) {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val x0 = if (x > 0) x - 1 else 0
                val x1 = if (x < w - 1) x + 1 else w - 1
                tmp[row + x] = (src[row + x0] + src[row + x] + src[row + x1]) / 3f
            }
        }
        for (y in 0 until h) {
            val y0 = (if (y > 0) y - 1 else 0) * w
            val y1 = y * w
            val y2 = (if (y < h - 1) y + 1 else h - 1) * w
            for (x in 0 until w) {
                dst[y1 + x] = (tmp[y0 + x] + tmp[y1 + x] + tmp[y2 + x]) / 3f
            }
        }
    }

    private fun Float.pow(p: Float): Float = Math.pow(this.toDouble(), p.toDouble()).toFloat()
}
