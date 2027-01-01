package com.filmcam.app.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 慢门测光快照的源码契约（2027-01-01）：
 * 01-01 17:32 连拍门 RAW 饱和 15.5~16.3% 的根因是慢门吃了冷启动暗画面快照，
 * 修复 = 快照与预览亮度同源校验 + 贴顶门禁 + 偏置稳定窗放宽（避免自拍每张等 2.6s 超时）。
 */
class SlowShutterSnapshotContractTest {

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

    private fun cam(): String = read("camera/Camera2Controller.kt")
        .takeIf { it.isNotEmpty() } ?: throw AssertionError("Camera2Controller.kt 未找到")

    @Test
    fun snapshotRecordsMeterP50AtWriteTime() {
        val src = cam()
        assertTrue("必须有 lastAeP50AtSnapshot 字段", src.contains("lastAeP50AtSnapshot"))
        val block = src.substringAfter("if (converged || !hasConvergedAe) {").substringBefore("}")
        assertTrue("快照写入块必须同时记下当时的预览 p50", block.contains("lastAeP50AtSnapshot = lastMeterP50"))
    }

    @Test
    fun meteringSnapshotRequiresLumaConsistencyAndFreshMeterFrame() {
        val src = cam()
        val fn = src.substringAfter("fun meteringSnapshot()").substringBefore("private fun snapshotMatchesCurrentLuma")
        assertTrue("快照必须校验与当前预览亮度同源", fn.contains("snapshotMatchesCurrentLuma()"))
        assertTrue("测光帧必须新鲜", fn.contains("lastMeterFrameAtMs"))
        val match = src.substringAfter("private fun snapshotMatchesCurrentLuma").substringBefore("fun isMeteringReadyForSlow")
        assertTrue("同源判据走纯函数 SlowMeterGuard.lumaConsistent",
            match.contains("SlowMeterGuard.lumaConsistent(lastAeP50AtSnapshot, lastMeterP50)"))
    }

    @Test
    fun slowReadyRejectsClippedPreview() {
        val src = cam()
        val fn = src.substringAfter("fun isMeteringReadyForSlow()").substringBefore("fun meteringBiasDeltaEv")
        assertTrue("慢门就绪必须检查预览贴顶", fn.contains("SlowMeterGuard.meterInRange(lastMeterP50, lastMeterP90)"))
    }

    @Test
    fun slowReadyAcceptsBiasThatStoppedMoving() {
        val src = cam()
        val fn = src.substringAfter("fun isMeteringReadyForSlow()").substringBefore("fun meteringBiasDeltaEv")
        assertTrue("偏置稳定窗：停手 600ms 也视为落定",
            fn.contains("sceneBiasController.isSettled ||") && fn.contains("lastBiasUpdateAtMs >= AE_STABLE_FOR_SLOW_MS"))
        // 不能在 AE_STABLE 判定里再退回「必须 isSettled」单条件（17:32 自拍两张等满 2.6s 超时）
        assertFalse("慢门就绪不得只要求 isSettled",
            fn.contains("return sceneBiasController.isSettled\n"))
    }

    @Test
    fun gateAeConvergedAlsoRelaxesBiasTarget() {
        val src = cam()
        val fn = src.substringAfter("private fun gateAeConverged").substringBefore("private fun gateOnFlashReady")
        assertTrue("普通拍照守卫同样要容忍偏置微调，避免每张等满 2.6s",
            fn.contains("sceneBiasController.isSettled ||") && fn.contains("AE_BIAS_SETTLE_MS * 2"))
    }

    @Test
    fun reopenCameraResetsSnapshotLumaAndAeState() {
        val src = cam()
        val block = src.substringAfter("重开相机时清空测光快照与收敛计时").substringBefore("sensorOrientation")
        assertTrue("重开相机必须清快照亮度", block.contains("lastAeP50AtSnapshot = 0f"))
        assertTrue("重开相机必须清测光帧时刻", block.contains("lastMeterFrameAtMs = 0L"))
        assertTrue("重开相机必须清旧 AE 状态，否则 isMeteringReadyForSlow 会拿旧 CONVERGED 放行",
            block.contains("lastAeState = null"))
        assertTrue("重开相机必须清 hasConvergedAe", block.contains("hasConvergedAe = false"))
    }
}
