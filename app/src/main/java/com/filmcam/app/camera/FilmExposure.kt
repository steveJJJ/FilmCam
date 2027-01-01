package com.filmcam.app.camera

import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 胶片曝光模型：把「曝光决策」从手机 AE 手里拿回来，交给胶卷。
 *
 * 真机 CONTAX T3 在暗光下没有「提 ISO」这个选项 —— 感光度由胶卷 DX 决定，
 * 机身只能把快门一路放慢（f/2.8 时 1/500 ~ 16 秒）。慢到 1/30 以下手持必抖，
 * 这一下抖动就是胶片相机独有的瞬间，和偶发失焦一样属于「这条卷的脾性」。
 *
 * 手机相反：AE 会把 ISO 拉到 3200，把快门死死按在 1/30 以上，画面干净，
 * 但永远没有那一下。所以这里按「如果是 T3 拍这一张」重新算快门：
 *
 *   EV100 = log2(N手机² / t_ae) − log2(ISO_ae / 100)     ← 用预览测光反推场景亮度
 *   t胶片 = N_T3² / (2^EV100 × ISO卷/100)                ← 换成 T3 的 f/2.8 + 胶卷感光度
 *
 * 曝光量守恒（t × ISO 不变），所以成片亮度与手机 AE 一致 —— 只是更慢、更抖。
 * 唯一例外：快门撞到「本档最慢值」或设备上限时，成片会欠曝（真机也一样）。
 *
 * 触发方式有三种（工程师模式可切，见 [Trigger]）：
 * - 纯概率派：只有快门慢到「可能糊」的亮度区间才掷骰，命中才真的切手动慢门；
 * - 纯真实派：慢到会抖就一定慢门，完全不掷骰 —— 真机没有随机，糊不糊只看你的手；
 * - 真实派 + 轻随机：必然慢门，再按档位概率多慢一档，让张与张的抖动程度不一样。
 *
 * 白天永远不触发，因为真机在白天也不会糊。
 */
object FilmExposure {

    /** T3 的固定光圈（Sonnar 35/2.8）。手机光圈不可调，模拟时一律按真机的 f/2.8 推算 */
    private const val T3_APERTURE = 2.8f

    /**
     * 抖动候选门槛：快门慢于 1/45 才值得掷骰。
     * 再快（1/60、1/125）手持也不会糊，掷中了也白掷，只会白白牺牲画质。
     */
    private const val CANDIDATE_SEC = 1f / 45f

    /** 本档最慢快门：1/8 秒。再慢废片率太高，也超出多数手机传感器的机械上限 */
    const val MAX_SLOW_SEC = 1f / 8f

    /** 新装 / 清数据后的默认慢门档位（用户 2026-11-13 指定：自然）。 */
    val DEFAULT_MODE: Mode get() = Mode.NATURAL

    /** 新装 / 清数据后的默认触发机制（用户 2026-11-13 指定：真实派 + 轻随机）。 */
    val DEFAULT_TRIGGER: Trigger get() = Trigger.REAL_MIX

    /** 慢门档位（设置面板「慢门」那一行的三个读数） */
    enum class Mode(val prefs: Int, private val baseProb: Float) {
        OFF(0, 0f),
        NATURAL(1, 0.40f),
        SLOW(2, 0.70f);

        /**
         * 本次掷骰的命中概率：越暗越高。
         * 暗处手抖的收益最大（快门 1/8 才是真胶片味），候选区边缘（1/45）意义不大。
         */
        fun probability(sec: Float): Float {
            if (this == OFF) return 0f
            val boost = when {
                sec >= 1f / 15f -> 0.30f
                sec >= 1f / 30f -> 0.15f
                else -> 0f
            }
            return (baseProb + boost).coerceAtMost(1f)
        }

        /**
         * 「真实派 + 轻随机」里额外慢一档的概率。
         * 纯真实派是每张都糊得一样；加这一档之后，同一场景有的 1/20、有的 1/10，
         * 像同一卷里换了个更慢的卷 —— 张与张之间有差异，但没有回到纯掷骰。
         */
        fun extraStopProbability(): Float = when (this) {
            OFF -> 0f
            NATURAL -> 0.30f
            SLOW -> 0.60f
        }

        companion object {
            fun fromPrefs(v: Int): Mode = Mode.values().firstOrNull { it.prefs == v } ?: OFF
        }
    }

    /**
     * 慢门触发机制（工程师模式可切）。
     *
     * 真机其实没有随机：暗了就一定慢门，糊不糊全看你手。所以这里有三种取舍：
     * - [PROBABILITY] 纯概率派：只有掷中才切慢门，同一场景有时糊有时不糊（默认，最"出片可控"）
     * - [REAL] 纯真实派：快门慢到会抖就一定慢门，完全不掷骰（最忠于真机）
     * - [REAL_MIX] 真实派 + 轻随机：必然慢门，再按档位概率额外慢一档（糊的程度有差异）
     */
    enum class Trigger(val prefs: Int) {
        PROBABILITY(0),
        REAL(1),
        REAL_MIX(2);

        companion object {
            fun fromPrefs(v: Int): Trigger =
                values().firstOrNull { it.prefs == v } ?: PROBABILITY
        }
    }

    /**
     * 一次拍摄的曝光方案。
     * [filmSec] 是「真机该用的快门」，即使本次没掷中也有值 —— 取景器要用它决定要不要闪警告灯。
     */
    data class Plan(
        val ev100: Float,
        val filmSec: Float,
        val iso: Int,
        val applied: Boolean,
        val exposureNs: Long,
    )

    /** 场景亮度（EV100）。手机光圈固定，用它的 t/ISO 反推 */
    fun ev100(tAeSec: Float, isoAe: Int, aperture: Float): Float? {
        if (tAeSec <= 0f || isoAe <= 0 || aperture <= 0f) return null
        return log2(aperture * aperture / tAeSec) - log2(isoAe / 100f)
    }

    /**
     * EV 拨盘每档的真实曝光量（0.5 EV/档，±3 档 = ±1.5 EV）。
     *
     * 12-30 根因修复：此前把拨盘整数档位直接当 `CONTROL_AE_EXPOSURE_COMPENSATION`
     * 的 steps 下发，而 S25U 的 AE 补偿步长是 1/10 EV/step，导致 ±3 档只有 ±0.3 EV；
     * 同时 `filmShutterSec` / `plan` 又把同一整数按整 EV 算，取景器快门刻度与真实
     * 曝光差 10 倍。现在统一：拨盘档位 × [EV_STEP_EV] = 真实 EV，再由
     * [aeCompStepsFor] 按设备步长换算成硬件 steps。
     */
    const val EV_STEP_EV = 0.5f

    /**
     * 拍摄端场景自适应 AE 偏置见 [SceneAdaptiveBias]：暗/中场景 0 EV（贴近原生 AE）、
     * 亮场景最多 -1.0 EV（防止前端 DNG 传感器饱和，避免后置负增益染紫 / 高光压平）。
     * 12-30 全局固定 -1.0 EV 在白天复核中灰欠曝 0.4~0.5 EV，故改为按预览亮度平滑过渡。
     */

    /** 真实 EV → 设备 AE 补偿 steps（如 0.5 EV / 0.1 EV = 5 steps）。 */
    fun aeCompStepsFor(ev: Float, stepEv: Float): Int =
        if (stepEv > 0f) Math.round(ev / stepEv) else 0

    /** 按 T3 的 f/2.8 + 胶卷感光度，算出这一张真机会用的快门（秒） */
    fun filmShutterSec(ev: Float, filmIso: Int, evCompEv: Float): Float {
        val base = T3_APERTURE * T3_APERTURE / (2f.pow(ev) * (filmIso / 100f))
        return base * 2f.pow(evCompEv)
    }

    /**
     * 从胶卷名推 DX 感光度：PORTRA 400 → 400、EKTAR 100 → 100、CINESTILL 800T → 800。
     * 解析不出（自定义卷名）时退回 ISO 400 —— 最常见的通用感光度。
     */
    fun isoFromRollName(name: String?): Int {
        val m = Regex("(?:^|[^0-9])([0-9]{2,4})(?:[^0-9]|$)").find(name ?: "")
            ?: return 400
        return m.groupValues[1].toIntOrNull()?.coerceIn(25, 5000) ?: 400
    }

    /** 快门标签："1/8"（日志与调试用） */
    fun shutterLabel(sec: Float): String = when {
        sec <= 0f -> "-"
        sec >= 1f -> String.format("%.1fs", sec)
        else -> "1/" + (1f / sec).roundToInt()
    }

    /**
     * 生成本次拍摄方案。返回 null = 不干预（交给手机 AE）。
     *
     * @param tAeSec 预览 AE 最近一次的曝光时间（秒）
     * @param isoAe  预览 AE 最近一次的感光度
     * @param aperture 设备主摄光圈（f 值）
     * @param filmIso 胶卷 DX 感光度（被用户手动 ISO 覆盖时取用户值）
     * @param deviceMinSec / deviceMaxSec 设备传感器曝光范围（秒）
     * @param maxSlowSec 本档最慢快门
     * @param trigger 触发机制：纯概率 / 纯真实 / 真实+轻随机（工程师模式可切）
     */
    fun plan(
        tAeSec: Float,
        isoAe: Int,
        aperture: Float,
        filmIso: Int,
        mode: Mode,
        evCompEv: Float,
        deviceMinSec: Float,
        deviceMaxSec: Float,
        deviceIsoRange: IntRange,
        maxSlowSec: Float = MAX_SLOW_SEC,
        trigger: Trigger = Trigger.PROBABILITY,
        random: java.util.Random = java.util.Random(),
    ): Plan? {
        if (mode == Mode.OFF) return null
        val ev = ev100(tAeSec, isoAe, aperture) ?: return null
        val slowest = minOf(maxSlowSec, deviceMaxSec)
        // 曝光量守恒的对齐基准：手机 AE 此刻的 t×ISO（乘曝光补偿）。
        // 🔴 01-01 17:44 根因：以前把胶卷标称 ISO 直接当手机传感器 ISO 下发，
        // 而手机光圈 f/1.7 比 T3 的 f/2.8 大 2.71 倍（+1.44 EV），慢门帧恒定比 AE
        // 亮 2.7 倍 → 四张门 RAW 饱和 10.2~16.6%。手机传感器亮度只看 t×ISO，
        // 与「真机光圈」无关：快门保持 T3 语义，传感器 ISO 必须按 t×ISO 守恒反算。
        val aeProduct = tAeSec * isoAe.toFloat() * 2f.pow(evCompEv)
        // 真机快门只由场景 EV 与胶卷感光度决定（f/2.8）
        var sec = filmShutterSec(ev, filmIso, 0f)
        if (sec <= 0f) return null
        // 守住「最慢 1/8」：算出来更长就停在 1/8，曝光量差额由下面反算的 ISO 补上
        if (sec > slowest) sec = slowest
        sec = sec.coerceIn(deviceMinSec, slowest)
        var iso = (aeProduct / sec).roundToInt().coerceIn(deviceIsoRange.first, deviceIsoRange.last)
        // ISO 撞到设备上下限时用快门补回曝光量（仍然守恒）
        val compensated = aeProduct / iso
        if (compensated > sec) {
            sec = minOf(compensated, slowest).coerceAtLeast(deviceMinSec)
        } else if (compensated < sec) {
            sec = maxOf(compensated, deviceMinSec).coerceAtMost(slowest)
        }
        iso = (aeProduct / sec).roundToInt().coerceIn(deviceIsoRange.first, deviceIsoRange.last)

        // 不够慢就不干预：白天/阴天这台「T3」本来也不会糊（三种机制都一样）
        if (sec < CANDIDATE_SEC) return Plan(ev, sec, iso, false, 0L)

        val hit: Boolean
        when (trigger) {
            Trigger.PROBABILITY -> hit = random.nextFloat() < mode.probability(sec)

            Trigger.REAL -> hit = true

            Trigger.REAL_MIX -> {
                hit = true
                // 轻随机：这一张再慢一档（快门 ×2），用「降感光度」换回曝光量。
                // t×ISO 恒定 → 亮度不变，只是更抖；ISO 已到设备下限时快门就停在原处。
                if (sec < slowest && random.nextFloat() < mode.extraStopProbability()) {
                    val target = minOf(sec * 2f, slowest)
                    val slowerIso = (aeProduct / target).roundToInt()
                        .coerceIn(deviceIsoRange.first, deviceIsoRange.last)
                    if (slowerIso < iso) {
                        iso = slowerIso
                        sec = target.coerceIn(deviceMinSec, slowest)
                    }
                }
            }
        }
        val ns = if (hit) (sec.toDouble() * 1_000_000_000.0).toLong() else 0L
        return Plan(ev, sec, iso, hit, ns)
    }
}
