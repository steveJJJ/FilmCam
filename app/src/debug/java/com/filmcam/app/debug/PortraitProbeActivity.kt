package com.filmcam.app.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import app.spektralab.engine.FilmStockMapper
import app.spektralab.engine.InputExposure
import app.spektralab.engine.SpektraProcessor
import java.io.File

/**
 * 仅 debug 包存在的「胶片人像」标定探针：读外部私有目录 portrait_in.jpg，
 * 用 PORTRA 400 按多组参数各渲一张，写到同目录 portrait_<name>.jpg，
 * 供真机 A/B 对比肤色/高光滚降/眼神锐度。不进 release，不改母片或编辑数据。
 *
 * L1 零代码验证：只调现有白名单参数，不改引擎、不升版本、不动线上。
 */
class PortraitProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            val log = StringBuilder()
            try {
                val dir = checkNotNull(getExternalFilesDir(null)) { "外部私有目录不可用" }
                val src = File(dir, "portrait_in.jpg")
                check(src.isFile) { "缺少 ${src.absolutePath}" }
                val decoded = checkNotNull(BitmapFactory.decodeFile(src.absolutePath)) { "解码失败" }
                val crop = FilmStockMapper.gateCrop(
                    FilmStockMapper.FrameFormat.FULL, decoded.width, decoded.height
                )
                val cropped = Bitmap.createBitmap(decoded, crop.x, crop.y, crop.w, crop.h)
                // createBitmap(decoded, ...) 的像素缓冲与 decoded 共享；无论是否
                // 返回同一对象，recycle(decoded) 都会把 cropped 一起废掉。
                // 必须显式 copy 成独立位图，再回收原始解码图。
                val base = cropped.copy(Bitmap.Config.ARGB_8888, true)!!
                if (cropped !== decoded) cropped.recycle()
                decoded.recycle()

                val stock = "kodak_portra_400"
                val print = "kodak_portra_endura"

                // 引擎侧滚降参数（印相档下经 extraEntries 下发，不走店扫档，
                // 因为店扫档会 glare_active=false 关掉黑柔辉光——与人像目标冲突）。
                val rollFull = listOf(
                    "scene_latitude_active" to "true",
                    "scene_latitude_rolloff" to "2.6",
                    "scene_latitude_max_lift" to "3.0",
                    "scene_latitude_norm" to "\"power\"",
                )

                data class Variant(
                    val name: String,
                    val ev: Double = 0.0,
                    val glare: Float = 3.0f,
                    val blur: Float = FilmStockMapper.LENS_BLUR_UM,
                    val halo: Float = 1.0f,
                    val grain: Float = 1.0f,
                    val ccY: Float = 0f,
                    val ccM: Float = 0f,
                    val extra: List<Pair<String, String>> = emptyList(),
                )

                val variants = listOf(
                    Variant("baseline"),
                    // 单旋钮：各看一个成因的贡献
                    Variant("ev050", ev = 0.5),
                    Variant("glare050", glare = 5.0f),
                    Variant("blur012", blur = 12f),
                    Variant("halo050", halo = 0.5f),
                    Variant("ccwarm", ccY = -0.5f, ccM = -0.3f), // 负 Y = 暖，负 M = 洋红
                    Variant("roll", extra = rollFull),
                    // 组合：起始配方（保守 / 中 / 强）
                    Variant("combo_a", ev = 0.5, glare = 4.5f, blur = 8f, halo = 0.5f,
                        ccY = -0.3f, ccM = -0.2f, extra = rollFull),
                    Variant("combo_b", ev = 0.5, glare = 5.0f, blur = 12f, halo = 0.5f,
                        ccY = -0.5f, ccM = -0.3f, extra = rollFull),
                    Variant("combo_c", ev = 0.7, glare = 5.0f, blur = 12f, halo = 0.4f,
                        grain = 1.1f, ccY = -0.5f, ccM = -0.3f, extra = rollFull),
                )

                for (v in variants) {
                    val out = File(dir, "portrait_${v.name}.jpg")
                    val input = base.copy(Bitmap.Config.ARGB_8888, true)!!
                    InputExposure.apply(input, v.ev)
                    val settings = FilmStockMapper.DevSettings(
                        grainAmount = v.grain,
                        halationAmount = v.halo,
                        glareAmount = v.glare,
                        lensBlurUm = v.blur,
                        ccY = v.ccY,
                        ccM = v.ccM,
                    )
                    val json = FilmStockMapper.buildParamsJson(
                        stock, print, settings,
                        includeStyleMark = false,
                        extraEntries = v.extra,
                        filmFormatMm = 36f,
                    )
                    val r = SpektraProcessor.processFrame(
                        applicationContext, input, json, out.absolutePath,
                        recycleInput = true,
                    )
                    log.append(
                        "${v.name} ok=${r.ok} msg=${r.message} size=${out.length()} " +
                            "ev=${v.ev} glare=${v.glare} blur=${v.blur} halo=${v.halo} " +
                            "ccY=${v.ccY} ccM=${v.ccM} extra=${v.extra.size}\n"
                    )
                }
                base.recycle()
            } catch (t: Throwable) {
                Log.w("PortraitProbe", "probe failed", t)
                log.append("ERROR ${t.message}\n")
            } finally {
                File(getExternalFilesDir(null), "portrait_done.txt").writeText(log.toString())
            }
        }.start()
    }
}
