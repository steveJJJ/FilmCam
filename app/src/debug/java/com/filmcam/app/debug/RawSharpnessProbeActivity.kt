package com.filmcam.app.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import app.spektralab.engine.FilmStockMapper
import app.spektralab.engine.SpektraLabEngine
import app.spektralab.engine.SpektraProcessor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 仅 debug 包存在的 RAW 锐度诊断探针（S25U RAW 全场景发糊定位）。
 *
 * 读外部私有目录 raw_in.dng（从真机 negatives 里拉出来的现成底片），
 * 用同一个 DNG 跑多档冲洗，把「分辨率上限 / unsharp 参数」两个嫌疑变量
 * 分开测，每档落一张 JPEG + Laplacian 方差（锐度定量），写 raw_sharp_report.txt。
 *
 * 只读输入，不改母片、不碰正式包数据、不进 release。
 */
class RawSharpnessProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread { run() }.start()
    }

    private fun run() {
        val log = StringBuilder()
        fun say(s: String) {
            Log.i("RawSharpProbe", s)
            log.append(s).append('\n')
        }
        try {
            val dir = checkNotNull(getExternalFilesDir(null)) { "外部私有目录不可用" }
            val dng = File(dir, "raw_in.dng")
            check(dng.isFile) { "缺少 ${dng.absolutePath}（把 frame_01.dng 放进来）" }

            val eng = SpektraProcessor.ensureEngine(applicationContext)

            // ---------- 1. 引擎与分辨率上限实证 ----------
            say("buildInfo=${runCatching { SpektraLabEngine.buildInfo() }.getOrDefault("?")}")
            val maxPx = runCatching { eng.maxFramePixels() }.getOrDefault(-1)
            say("maxFramePixels=$maxPx")
            say("rawSourceSize=${runCatching { SpektraLabEngine.rawSourceSize()?.joinToString("x") }.getOrDefault("?")}")
            runCatching { eng.capabilities() }.getOrNull()?.let { say("capabilities=$it") }

            // 优先读实拍落盘的 spektra_params.json（真实配方/柔化参数），
            // 没有才回落到默认 portra 线性档——这样才能复现"用户看不出变化"的现场。
            val liveParams = File(dir, "spektra_params.json")
            val baseJson = if (liveParams.isFile) {
                val txt = liveParams.readText()
                say("params源=实拍 spektra_params.json (${txt.length}B) " +
                    "stock=${runCatching { org.json.JSONObject(txt).optString("film_stock") }.getOrDefault("?")} " +
                    "lens_blur=${runCatching { org.json.JSONObject(txt).optDouble("lens_blur_um") }.getOrDefault(-1)} " +
                    "scan_blur=${runCatching { org.json.JSONObject(txt).optDouble("scanner_lens_blur") }.getOrDefault(-1)}")
                txt
            } else {
                say("params源=默认 kodak_portra_400 线性档")
                FilmStockMapper.buildParamsJson(
                    "kodak_portra_400", "kodak_portra_endura", FilmStockMapper.DevSettings()
                )
            }
            val linearJson = SpektraProcessor.asLinearInput(baseJson)

            // ---------- 2. 逐值探测引擎是否接受 scanning.unsharp ----------
            // 值语义 so 里没写明（内部符号 unsharp_sigma），用真机 setParams 逐个试。
            val unsharpCandidates = listOf("0.5", "1.0", "2.0", "true")
            val accepted = ArrayList<String>()
            for (v in unsharpCandidates) {
                val probeJson = SpektraProcessor.mergeParams(linearJson, mapOf("scanning.unsharp" to v))
                val ok = setParamsProbe(eng, probeJson)
                say("unsharp=$v setParams ${if (ok) "接受" else "拒绝"}")
                if (ok) accepted.add(v)
            }
            say("unsharp 被接受=$accepted")

            // ---------- 3. 多档冲洗 ----------
            //  legacy  = 方案 A 之前的旧链路：Bayer 域 zoom 预裁（1.52× → 5.4MP）再冲洗
            //  base    = 方案 A 生产链路：全分辨率冲洗 + 输出位图裁切（同尺寸）
            //  fullres = 全分辨率冲洗不裁（视角偏广，锐度天花板对照）
            //  u<值>   = fullres + 下发被接受的 unsharp 值
            // 梯度标定：分离 lens_blur / scanner_lens_blur 各自影响 + 关键区间细分
            // 全部保留颗粒/光晕/其它参数，只动这两个 blur，找"胶片感 vs 清晰度"平衡点
            fun blurJson(lens: String, scan: String): String =
                SpektraProcessor.mergeParams(linearJson, mapOf(
                    "lens_blur_um" to lens, "scanner_lens_blur" to scan))

            data class Variant(val name: String, val json: String, val mode: String = "base")
            val variants = ArrayList<Variant>()
            variants.add(Variant("base", linearJson))                       // 现状 lens4 scan2.2
            variants.add(Variant("sep_l0s22", blurJson("0", "2.2")))         // 只关 lens
            variants.add(Variant("sep_l4s0", blurJson("4", "0")))            // 只关 scan
            variants.add(Variant("g_l0s0", blurJson("0", "0")))              // 全关上限
            variants.add(Variant("g_l1s03", blurJson("1", "0.3")))           // PRINT 档 scan
            variants.add(Variant("g_l1s05", blurJson("1", "0.5")))
            variants.add(Variant("g_l2s05", blurJson("2", "0.5")))
            variants.add(Variant("g_l2s10", blurJson("2", "1.0")))
            variants.add(Variant("g_l1s10", blurJson("1", "1.0")))

            for (v in variants) {
                val out = File(dir, "rawsharp_${v.name}.jpg")
                val json = v.json

                when (v.mode) {
                    "legacy" -> {
                        // 旧链路复刻：prepareGateDng 做 Bayer 域 zoom 预裁，手动开 RAW 会话冲
                        val work = SpektraProcessor.prepareGateDng(
                            dng.absolutePath, dir, json, 0f, 0.0, skipZoomCrop = false,
                        )
                        val session = try { eng.openRawSession(work, json, 0, 0) } catch (t: Throwable) {
                            say("${v.name} open失败: ${t.message}"); null
                        }
                        if (session != null) {
                            try {
                                session.solve("both")
                                val info = session.exportJpeg(out.absolutePath, 95, 512, "full")
                                say("${v.name} out=${info.joinToString(",")} size=${out.length()}")
                            } catch (t: Throwable) {
                                say("${v.name} 渲染失败: ${t.message}")
                            } finally { runCatching { session.close() } }
                        }
                        if (work != dng.absolutePath) runCatching { java.io.File(work).delete() }
                    }
                    "base" -> {
                        // 方案 A 正式链路：processRawFrame 内全分辨率冲洗 + 输出裁切
                        val r = SpektraProcessor.processRawFrame(
                            this, dng.absolutePath, json, out.absolutePath
                        )
                        say("${v.name} ok=${r.ok} msg=${r.message} dims=${r.width}x${r.height}")
                    }
                    else -> {
                        // fullres / unsharp 档：open 时 maxPx=0 / maxLongEdge=0 放开上限
                        val session = try {
                            eng.openRawSession(dng.absolutePath, json, 0, 0)
                        } catch (t: Throwable) {
                            say("${v.name} open失败: ${t.message}")
                            null
                        }
                        if (session != null) {
                            try {
                                session.solve("both")
                                val info = session.exportJpeg(out.absolutePath, 95, 512, "full")
                                say("${v.name} out=${info.joinToString(",")} size=${out.length()}")
                            } catch (t: Throwable) {
                                say("${v.name} 渲染失败: ${t.message}")
                            } finally {
                                runCatching { session.close() }
                            }
                        }
                    }
                }

                // 锐度定量：Laplacian 方差
                if (out.isFile && out.length() > 0) {
                    val bmp = BitmapFactory.decodeFile(out.absolutePath)
                    if (bmp != null) {
                        val lapVar = laplacianVariance(bmp)
                        say("${v.name} LAPVAR=$lapVar dims=${bmp.width}x${bmp.height} bytes=${out.length()}")
                        bmp.recycle()
                    }
                }
            }

            // ---------- 4. 公平对比：legacy vs base（方案 A 改动前后，同尺寸）----------
            // legacy 与 base 出图尺寸相同（都是 35mm 视角 2684x2013），LAPVAR 可直接比。
            // 这是方案 A 的 A/B 判决：base 应显著高于 legacy（真机预期 ~2.5 倍）。
            val legacyFile = File(dir, "rawsharp_legacy.jpg")
            val baseFile = File(dir, "rawsharp_base.jpg")
            val fullFile = File(dir, "rawsharp_fullres.jpg")
            if (legacyFile.isFile && baseFile.isFile) {
                val bLegacy = BitmapFactory.decodeFile(legacyFile.absolutePath)
                val bBase = BitmapFactory.decodeFile(baseFile.absolutePath)
                if (bLegacy != null && bBase != null) {
                    val sLegacy = if (bLegacy.width != bBase.width || bLegacy.height != bBase.height) {
                        Bitmap.createScaledBitmap(bLegacy, bBase.width, bBase.height, true)
                    } else bLegacy
                    say("FAIR @${bBase.width}x${bBase.height}: legacy=${laplacianVariance(sLegacy)} " +
                        "base=${laplacianVariance(bBase)}")
                    // 中心裁一块同尺寸比（避开边缘几何差异）
                    val cw = minOf(1200, bBase.width)
                    val ch = minOf(900, bBase.height)
                    val bx = (bBase.width - cw) / 2
                    val by = (bBase.height - ch) / 2
                    val cl = Bitmap.createBitmap(sLegacy, bx, by, cw, ch)
                    val cb = Bitmap.createBitmap(bBase, bx, by, cw, ch)
                    say("FAIR center ${cw}x${ch}: legacy=${laplacianVariance(cl)} base=${laplacianVariance(cb)}")
                    if (sLegacy !== bLegacy) sLegacy.recycle()
                    cl.recycle(); cb.recycle()
                }
                bLegacy?.recycle(); bBase?.recycle()
            }
            // fullres 作为锐度天花板参考：缩到 base 同尺寸比
            if (baseFile.isFile && fullFile.isFile) {
                val bBase = BitmapFactory.decodeFile(baseFile.absolutePath)
                val bFull = BitmapFactory.decodeFile(fullFile.absolutePath)
                if (bBase != null && bFull != null) {
                    val scaled = Bitmap.createScaledBitmap(bFull, bBase.width, bBase.height, true)
                    say("CEILING @${bBase.width}x${bBase.height}: base=${laplacianVariance(bBase)} " +
                        "fullres_down=${laplacianVariance(scaled)}")
                    scaled.recycle()
                }
                bBase?.recycle(); bFull?.recycle()
            }
            runCatching { eng.close() }
        } catch (t: Throwable) {
            Log.w("RawSharpProbe", "probe failed", t)
            say("ERROR ${t.message}")
        } finally {
            val dir = getExternalFilesDir(null)
            if (dir != null) File(dir, "raw_sharp_report.txt").writeText(log.toString())
        }
    }

    /** 单开一个 96² 位图 session 试 setParams，看引擎收不收这套参数。 */
    private fun setParamsProbe(eng: SpektraLabEngine, json: String): Boolean {
        val n = 96
        val buf = ByteBuffer.allocateDirect(n * n * 3 * 4).order(ByteOrder.nativeOrder())
        val s = try {
            eng.openSession(buf, n, n, 3)
        } catch (t: Throwable) {
            return false
        }
        return try {
            s.setParams(json)
            true
        } catch (t: Throwable) {
            Log.w("RawSharpProbe", "setParams 拒绝: ${t.message}")
            false
        } finally {
            runCatching { s.close() }
        }
    }

    /** 灰度 Laplacian 方差 —— 图像锐度的常用定量指标，越大越锐。 */
    private fun laplacianVariance(bmp: Bitmap): Double {
        val w = bmp.width
        val h = bmp.height
        val n = w * h
        val gray = IntArray(n)
        val px = IntArray(n)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (i in 0 until n) {
            val c = px[i]
            gray[i] = ((c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 150 + (c and 0xFF) * 29) / 256
        }
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                val lap = 4 * gray[i] - gray[i - 1] - gray[i + 1] - gray[i - w] - gray[i + w]
                sum += lap
                sumSq += lap.toDouble() * lap
                count++
            }
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return sumSq / count - mean * mean
    }
}
