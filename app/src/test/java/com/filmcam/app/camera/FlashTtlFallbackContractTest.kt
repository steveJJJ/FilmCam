package com.filmcam.app.camera

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 直闪 TTL 求解失败回退的契约（2027-01-01 18:20 真机）。
 *
 * 回退若沿用 applyFlashCaptureTuning 的 -0.7EV 缩放 + 3600 曝光量帽（前提是闪光会补亮主体），
 * 无闪光测光时整帧欠曝 0.88EV，成片发灰。回退必须按环境锁定值重新曝光。
 */
class FlashTtlFallbackContractTest {

    private fun cam(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val d = dir ?: return ""
            val f = File(d, "app/src/main/java/com/filmcam/app/camera/Camera2Controller.kt")
            if (f.isFile) return f.readText()
            dir = d.parentFile
        }
        return ""
    }

    @Test
    fun ttlFallbackRelocksToAmbientExposure() {
        val src = cam()
        assertTrue(src.isNotEmpty())
        val fn = src.substringAfter("private fun applyFlashTtlRetune").substringBefore("private fun applyFlashCaptureTuning")
        val fb = fn.substringAfter("if (sol == null)").substringBefore("val isoScale")
        assertTrue("回退必须重写 ISO", fb.contains("SENSOR_SENSITIVITY"))
        assertTrue("回退必须重写快门", fb.contains("SENSOR_EXPOSURE_TIME"))
        assertTrue("回退按环境曝光量 t×ISO 守恒", fb.contains("ambProd"))
        assertTrue("回退日志要能核对新曝光", fb.contains("relock="))
    }
}
