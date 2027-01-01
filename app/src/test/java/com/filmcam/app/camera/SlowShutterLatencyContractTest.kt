package com.filmcam.app.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 快门时延 / 慢门亮度守恒契约（2027-01-01 17:44 轮）。
 *
 * 1. 慢门不得在快门前阻塞等测光：实测等待 1.3s / 2.4s，用户直接感知为「快门有延迟」。
 * 2. 慢门计划不得把拨盘 EV 二次乘进曝光（快照已含 AE 补偿）。
 */
class SlowShutterLatencyContractTest {

    private fun read(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val d = dir ?: return ""
            val f = File(d, "app/src/main/java/com/filmcam/app/$rel")
            if (f.isFile) return f.readText()
            dir = d.parentFile
        }
        return ""
    }

    @Test
    fun doCaptureNeverBlocksOnSlowMeterReady() {
        val src = read("MainActivity.kt")
        assertTrue(src.isNotEmpty())
        assertFalse("快门路径不得再轮询等待测光快照", src.contains("awaitSlowMeterReady"))
        assertFalse("不得残留慢门等待状态字段", src.contains("slowWaitPending"))
        val doCapture = src.substringAfter("private fun doCapture()").substringBefore("private fun playShutterCloseFeedback")
        assertFalse("doCapture 开头不得有等待早退", doCapture.contains("postDelayed"))
    }

    @Test
    fun slowPlanDoesNotDoubleCountDialEv() {
        val src = read("MainActivity.kt")
        val block = src.substringAfter("private fun planSlowShutter()").substringBefore("/** 把曝光时间映射")
        assertTrue("evCompEv 只取更暗的偏置差，不再乘拨盘",
            block.contains("minOf(0f, c.meteringBiasDeltaEv())"))
        assertFalse("拨盘 EV 已含在 AE 快照里，不能再加一次",
            block.contains("exposureComp * FilmExposure.EV_STEP_EV"))
    }

    @Test
    fun planAlignsSensorExposureWithAeProduct() {
        val src = read("camera/FilmExposure.kt")
        assertTrue("按 t×ISO 守恒把慢门亮度对齐 AE", src.contains("val aeProduct = tAeSec * isoAe.toFloat()"))
        assertTrue("传感器 ISO 由曝光量反算，而非直接用胶卷标称 ISO", src.contains("var iso = (aeProduct / sec)"))
    }
}
