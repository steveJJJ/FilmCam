package com.filmcam.app.camera

/**
 * 慢门测光快照可信性判据（纯函数，2027-01-01）。
 *
 * 背景：01-01 17:32 用户开相机 2.2s 后连拍三张门（158/160/200 ISO × 1/8s），
 * RAW 饱和 15.5~16.3%。日志 `SlowShutter: capture ev=5.31 film=1/8 iso=158`，
 * 而同一台机器紧接着的普通 AE 帧是 `ev=7.50`（1/10s ISO160）—— 慢门吃到的
 * (tAe, isoAe) 快照来自冷启动时的暗画面（≈1/22s），镜头切到亮门后画面已亮、
 * 快照却没跟上：按暗场景 EV 算出的「正常曝光」在亮场景上就是过曝 2.2 档。
 *
 * 判据把「快照」和「当前预览画面」绑在一起：
 * 1. [lumaConsistent]：快照落定时记录的预览 p50 与当前预览 p50 必须同档；
 * 2. [meterInRange]：当前预览不能贴顶（大面积过曝），AE 还没把画面拉回来时不定慢门。
 *
 * 二者都是纯函数，便于单测固化阈值与边界。
 */
object SlowMeterGuard {

    /** 快照 p50 与当前预览 p50 的允许差（绝对灰阶） */
    const val SNAPSHOT_LUMA_TOL_ABS = 28f

    /** 相对容差（取两者较大值的 30%） */
    const val SNAPSHOT_LUMA_TOL_RATIO = 0.30f

    /** 预览 p50 达到该值视为整体过曝，慢门不就绪 */
    const val METER_SAT_P50_MAX = 232f

    /** 预览 p90 达到该值视为高光贴顶，慢门不就绪 */
    const val METER_SAT_P90_MAX = 250f

    /**
     * 快照时刻的预览中位亮度与当前预览中位亮度是否同档。
     * 任一为 0（无测光帧）一律不可信。
     */
    fun lumaConsistent(snapshotP50: Float, currentP50: Float): Boolean {
        if (snapshotP50 <= 0f || currentP50 <= 0f) return false
        val tol = maxOf(
            SNAPSHOT_LUMA_TOL_ABS,
            maxOf(snapshotP50, currentP50) * SNAPSHOT_LUMA_TOL_RATIO,
        )
        return kotlin.math.abs(currentP50 - snapshotP50) <= tol
    }

    /**
     * 当前预览影调是否落在可定慢门的区间：不能整体过曝，也不能高光贴顶。
     * 死黑由 Camera2Controller 的黑帧冷却窗（AE_BLACK_COOLDOWN_MS）单独拦截。
     */
    fun meterInRange(p50: Float, p90: Float): Boolean {
        if (p50 <= 0f || p90 <= 0f) return false
        if (p50 >= METER_SAT_P50_MAX) return false
        if (p90 >= METER_SAT_P90_MAX) return false
        return true
    }
}
