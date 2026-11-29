package com.filmcam.app.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import app.spektralab.engine.FilmStockMapper
import app.spektralab.engine.SpektraProcessor
import java.io.File

/**
 * 仅 debug 包存在的 halation 标定探针：读外部私有目录 probe_in.jpg，
 * 用 CineStill 800T 按多组引擎参数各渲一张，写到同目录 halation_<name>.jpg，
 * 供量测红晕半径/强度。不进 release，不改母片或编辑数据。
 */
class HalationProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            val log = StringBuilder()
            try {
                val dir = checkNotNull(getExternalFilesDir(null)) { "外部私有目录不可用" }
                val src = File(dir, "probe_in.jpg")
                check(src.isFile) { "缺少 ${src.absolutePath}" }
                val decoded = checkNotNull(BitmapFactory.decodeFile(src.absolutePath)) { "解码失败" }
                val crop = FilmStockMapper.gateCrop(
                    FilmStockMapper.FrameFormat.FULL, decoded.width, decoded.height
                )
                val input = Bitmap.createBitmap(decoded, crop.x, crop.y, crop.w, crop.h)
                decoded.recycle()

                val stock = "cinestill_800t"
                val print = "kodak_endura_premier"
                val settings = FilmStockMapper.DevSettings()
                // 生产路径 readDevSettings() 会按胶卷取默认值；探针里显式复刻，验证落点一致。
                val stockSettings = settings.copy(
                    halationAmount = FilmStockMapper.defaultHalationAmount(stock)
                )

                val variants = linkedMapOf<String, List<Pair<String, String>>>(
                    "baseline" to emptyList(),
                    "amt050" to listOf("halation_amount" to "0.5"),
                    "amt025" to listOf("halation_amount" to "0.25"),
                    "sc025" to listOf("halation_scatter_amount" to "0.25"),
                    "sc050" to listOf("halation_scatter_amount" to "0.5"),
                    "sc075" to listOf("halation_scatter_amount" to "0.75"),
                    "hr050" to listOf("halation_headroom_ev" to "5.0"),
                    "hr060" to listOf("halation_headroom_ev" to "6.0"),
                    "boostm10" to listOf("halation_boost_ev" to "-1.0"),
                    "combo_a" to listOf(
                        "halation_amount" to "0.7",
                        "halation_scatter_amount" to "0.4",
                        "halation_headroom_ev" to "5.0",
                    ),
                    "combo_b" to listOf(
                        "halation_amount" to "0.8",
                        "halation_scatter_amount" to "0.25",
                        "halation_headroom_ev" to "5.5",
                    ),
                )

                for ((name, entries) in variants) {
                    val out = File(dir, "halation_$name.jpg")
                    val json = FilmStockMapper.buildParamsJson(
                        stock, print, settings,
                        includeStyleMark = false,
                        extraEntries = entries,
                        filmFormatMm = 36f,
                    )
                    val r = SpektraProcessor.processFrame(
                        applicationContext,
                        input.copy(Bitmap.Config.ARGB_8888, true)!!,
                        json, out.absolutePath,
                    )
                    log.append("$name ok=${r.ok} msg=${r.message} size=${out.length()}\n")
                }

                // 生产默认落点：readDevSettings() 对 cinestill_800t 取 0.30
                run {
                    val out = File(dir, "halation_stockdefault.jpg")
                    val json = FilmStockMapper.buildParamsJson(
                        stock, print, stockSettings,
                        includeStyleMark = false,
                        extraEntries = emptyList(),
                        filmFormatMm = 36f,
                    )
                    val r = SpektraProcessor.processFrame(
                        applicationContext,
                        input.copy(Bitmap.Config.ARGB_8888, true)!!,
                        json, out.absolutePath,
                    )
                    log.append(
                        "stockdefault halation=${stockSettings.halationAmount} " +
                            "ok=${r.ok} msg=${r.message} size=${out.length()}\n"
                    )
                }
                input.recycle()
            } catch (t: Throwable) {
                Log.w("HalationProbe", "probe failed", t)
                log.append("ERROR ${t.message}\n")
            } finally {
                File(getExternalFilesDir(null), "halation_done.txt").writeText(log.toString())
            }
        }.start()
    }
}
