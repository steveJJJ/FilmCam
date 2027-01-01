package com.filmcam.app.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 慢门测光快照可信性判据单测（2027-01-01）。
 *
 * 对应真机事故：01-01 17:32 开相机 2.2s 后连拍三张门，慢门按冷启动暗画面快照
 * `ev=5.31` 定出 1/8s / ISO 158，RAW 饱和 15.5~16.3%（正常 AE 帧 ev=7.50）。
 */
class SlowMeterGuardTest {

    @Test
    fun lumaConsistent_rejectsStartupDarkSnapshotAgainstBrightDoor() {
        // 快照落定在启动暗画面（p50≈45），按快门时画面已是亮门（p50≈180）
        assertFalse(SlowMeterGuard.lumaConsistent(45f, 180f))
        assertFalse(SlowMeterGuard.lumaConsistent(45f, 119f))
        assertFalse(SlowMeterGuard.lumaConsistent(180f, 45f))
    }

    @Test
    fun lumaConsistent_acceptsSameSceneDrift() {
        assertTrue(SlowMeterGuard.lumaConsistent(180f, 182f))
        assertTrue(SlowMeterGuard.lumaConsistent(180f, 214f))   // 214-180=34 ≤ max(28, 214*0.3=64.2)
        assertTrue(SlowMeterGuard.lumaConsistent(60f, 88f))     // 差 28，正好等于绝对容差
        assertTrue(SlowMeterGuard.lumaConsistent(105f, 122f))
    }

    @Test
    fun lumaConsistent_missingMeterFrameIsUntrusted() {
        assertFalse(SlowMeterGuard.lumaConsistent(0f, 180f))
        assertFalse(SlowMeterGuard.lumaConsistent(180f, 0f))
        assertFalse(SlowMeterGuard.lumaConsistent(0f, 0f))
    }

    @Test
    fun lumaConsistent_absoluteToleranceFloorOnDarkScenes() {
        // 暗场景 p50≈50：相对 30% 只有 15，绝对下限 28 兜底，避免暗部正常抖动被误拒
        assertTrue(SlowMeterGuard.lumaConsistent(50f, 78f))
        assertFalse(SlowMeterGuard.lumaConsistent(50f, 90f))
    }

    @Test
    fun meterInRange_rejectsClippedPreview() {
        assertFalse(SlowMeterGuard.meterInRange(240f, 255f))   // 整幅过曝
        assertFalse(SlowMeterGuard.meterInRange(150f, 255f))   // 高光整体贴顶
        assertFalse(SlowMeterGuard.meterInRange(232f, 240f))   // p50 到上限
        assertFalse(SlowMeterGuard.meterInRange(100f, 250f))   // p90 到上限
    }

    @Test
    fun meterInRange_acceptsNormalScenes() {
        assertTrue(SlowMeterGuard.meterInRange(180f, 214f))    // 亮门收敛态
        assertTrue(SlowMeterGuard.meterInRange(70f, 137f))     // 暗室内景（01-01 正常帧）
        assertTrue(SlowMeterGuard.meterInRange(231f, 249f))    // 边界内侧
        assertTrue(SlowMeterGuard.meterInRange(45f, 106f))     // 暗但有影调
    }

    @Test
    fun meterInRange_rejectsMissingFrame() {
        assertFalse(SlowMeterGuard.meterInRange(0f, 0f))
        assertFalse(SlowMeterGuard.meterInRange(120f, 0f))
    }
}
