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
 * 仅 debug 包存在的漏光取色探针：读外部私有目录 probe_in.jpg，
 * 用引擎按 overscan_leaks = 0/1/2/3/4 各渲一张，写到同目录，供 A/B 对比。
 *
 * 不进 release：不影响正式包清单，也不触碰母片/编辑数据。
 */
class LeakProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            val log = StringBuilder()
            try {
                val dir = checkNotNull(getExternalFilesDir(null)) { "外部私有目录不可用" }
                val src = File(dir, "probe_in.jpg")
                check(src.isFile) { "缺少 ${src.absolutePath}" }
                val decoded = checkNotNull(BitmapFactory.decodeFile(src.absolutePath)) { "解码失败" }

                val stock = "kodak_gold_200"
                val print = "kodak_endura_premier"
                val crop = FilmStockMapper.gateCrop(
                    FilmStockMapper.FrameFormat.FULL, decoded.width, decoded.height
                )
                val input = Bitmap.createBitmap(
                    decoded, crop.x, crop.y, crop.w, crop.h
                )
                decoded.recycle()

                for (level in listOf(0f, 1f, 2f, 3f, 4f)) {
                    val out = File(dir, "engine_leak_${level.toInt()}.jpg")
                    val entries = FilmStockMapper.frameBorderEntries(
                        stock, 1, FilmStockMapper.OVERSCAN_FORMAT_FULL,
                        leak = level to 7,
                    )
                    val json = FilmStockMapper.buildParamsJson(
                        stock, print, FilmStockMapper.DevSettings(),
                        includeStyleMark = false,
                        extraEntries = entries,
                        filmFormatMm = 36f,
                    )
                    val r = SpektraProcessor.processFrame(
                        applicationContext,
                        input.copy(Bitmap.Config.ARGB_8888, true)!!,
                        json, out.absolutePath,
                    )
                    log.append("leaks=$level ok=${r.ok} msg=${r.message} size=${out.length()}\n")
                }
                input.recycle()

                // 本地对齐算法：同一张无漏光片，按固定 seed 叠一层，供与引擎档位并排看。
                val base = File(dir, "engine_leak_0.jpg")
                for (seed in listOf(7L, 42L, 20261128L, 123456789L)) {
                    val out = File(dir, "local_leak_$seed.jpg")
                    base.copyTo(out, overwrite = true)
                    val p = com.filmcam.app.develop.LeakRecipe.fromSeed(seed)
                    com.filmcam.app.develop.LeakRenderer.applyToJpeg(out, p)
                    log.append("local seed=$seed leaks=${p.engineLeaks} amount=${p.localAmount} size=${out.length()}\n")
                }
            } catch (t: Throwable) {
                Log.w("LeakProbe", "probe failed", t)
                log.append("ERROR ${t.message}\n")
            } finally {
                File(getExternalFilesDir(null), "probe_done.txt").writeText(log.toString())
            }
        }.start()
    }
}
