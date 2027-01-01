package com.filmcam.app.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 场景自适应 AE 偏置（12-31 A 方案：暗/中 0 EV、亮场景基础最多 -1.0 EV；2027-01-01
 * 增补高光挤压判据，10-bit RAW 高光接近饱和时最高再压 1.0 EV，总上限 -2.0 EV，平滑过渡）。
 *
 * 为什么不能全局固定 -1.0 EV：
 * - 12-28 夜间同构图 A/B（台灯桌面 / 「福」字木门）：-1.0 EV 把 DNG 饱和 9.91% 压到
 *   0.00%，p50 101.3→91.5 / 156.6→140.8，亮部占比 34.6%→0.4%，救回高光层次；
 * - 12-30 白天 24 张（10:32~18:26，全局 -1.0 EV）：负增益 0、≥220 全 0%，但中灰
 *   p50 中位 71.7 / 65.3，对比 12-29 白天 0 EV 的 110.8 欠曝约 0.4~0.5 EV、暗部发闷。
 *
 * 判据取自拍摄端 ISP 引导报告（`rawTarget p50/p90`）与成片的定量对照：
 * - 0 EV 下需要收紧的亮场景（台灯桌面 p50=175.8/p90=212.8、木门 p50=182.1/p90=255.3）
 *   → p50 ≥ 175 或 p90 ≥ 255；
 * - 0 EV 下正常的白天场景（12-29 p50 中位 110.8）→ 不收紧；
 * - -1.0 EV 下白天欠曝的帧反解回 0 EV 后 p50 约 90~140、p90 约 158~223 → 应收回到 0 EV。
 *
 * 闭环稳定性：预览亮度已经受当前偏置影响，直接拿它当输入会在 0 / -1.0 之间来回跳。
 * 这里先按显示 gamma 把「当前已施加总补偿下」的灰阶反解成 0 EV 等效灰阶，再求目标偏置，
 * 形成不动点控制器（p50 等效 175 的帧在 -1.0 偏置下测 128，反解回 175，稳定停在 -1.0）；
 * 同时叠加 EMA、迟滞与单步限幅，避免 HAL AE 收敛过程中的瞬态抖动。
 */
object SceneAdaptiveBias {

    /** 基础收紧上限：中灰/整体过亮的场景压到 -1.0 EV（12-28/12-30 标定） */
    const val BASE_BIAS_EV = -1.0f

    /**
     * 亮场景最大收紧量：在基础之上再按高光挤压程度压最多 [EXTRA_HIGHLIGHT_BIAS_EV]。
     * 封顶 -2.0 EV 而不是更低：S25U CONTROL_AE_COMPENSATION_RANGE 实测 [-20,20]、
     * 步长 1/10（±2.0 EV 硬件上限），再低会被 aeCompRange 钳住，控制器算出的偏置
     * 与硬件实际执行不一致。
     */
    const val MAX_BRIGHT_BIAS_EV = -2.0f

    /** 高光挤压附加收紧上限（与 BASE_BIAS_EV 相加 = MAX_BRIGHT_BIAS_EV） */
    const val EXTRA_HIGHLIGHT_BIAS_EV = -1.0f

    /** p50 从该灰阶起开始收紧，到 [P50_HIGH] 达到基础最大收紧 */
    const val P50_LOW = 130f
    const val P50_HIGH = 175f

    /** p90 高光保护：p50 不高但高光占比高的场景，最多贡献 70% 基础收紧量 */
    const val P90_LOW = 225f
    const val P90_HIGH = 255f
    const val P90_WEIGHT = 0.7f

    /**
     * 高光挤压判据（展示端 0 EV 等效值与「等效亮部占比」）。
     * 预览 YUV 是显示 gamma（≈2.2）压缩后的，显示 242 对应线性 (242/255)^2.2 ≈ 0.89、
     * 显示 252 ≈ 0.96；实测自拍人像 RAW 中心 6~12.5% 像素贴 1023 满量程饱和时，
     * 预览 p90 只有 215 完全没触发，但 p99 已顶到 255、近白像素占比远超 2%。
     * 因此另起一路 p99 判据：p99 越接近 255 且亮部占比越大，越要继续压曝光，
     * 给 10-bit RAW 留出高光余量，避免硬削顶后被引擎拉平发灰。
     */
    const val P99_LOW = 242f
    const val P99_HIGH = 254f
    /** 0 EV 等效预览灰阶达到该值视为「接近 RAW 饱和」 */
    const val BRIGHT_LUMA = 252f
    const val BRIGHT_FRAC_LOW = 0.003f
    const val BRIGHT_FRAC_HIGH = 0.02f

    /** 显示端近似 gamma，把 EV 补偿换算成预览灰阶比例 */
    const val DISPLAY_GAMMA = 2.2f

    /** 小于该变化量不重发 repeating，避免与 HAL AE 互相追逐 */
    const val HYSTERESIS_EV = 0.15f

    /** 单次更新最大步长（配合外部 1s 限频 + AE 收敛稳定窗，0→-2.5 EV 约 3s 收敛） */
    const val MAX_STEP_EV = 1.0f

    /** 帧间亮度 EMA 系数 */
    private const val EMA_ALPHA = 0.45f

    /** 0.1 EV 量化（对齐 S25U 的 1/10 EV 补偿步长） */
    private fun quantize(ev: Float): Float = (ev * 10f).roundToInt() / 10f

    /**
     * 反解「未施加补偿」时的等效预览灰阶。
     * @param measured 当前帧实测灰阶（0..255）
     * @param compensationEv 当前帧已施加的总 AE 补偿（用户拨盘 + 自适应偏置 + 热调；负值 = 压暗）
     */
    fun unbiasedLuma(measured: Float, compensationEv: Float): Float {
        if (measured <= 0f) return 0f
        return (measured * 2f.pow(-compensationEv / DISPLAY_GAMMA)).coerceAtMost(255f)
    }

    /**
     * 0 EV 等效预览亮度 → 目标场景偏置（0 ~ [MAX_BRIGHT_BIAS_EV]）。
     * @param p99Unbiased 0 EV 等效预览 p99 灰阶（高光挤压判据；不传 = 不启用高光附加）
     * @param brightFracUnbiased 0 EV 等效「接近 RAW 饱和」像素占比（与 p99 共同门控，
     *   避免 1% 面积的点光源把整张照片压到 -2.5 EV）
     */
    fun targetBiasEv(
        p50Unbiased: Float,
        p90Unbiased: Float,
        p99Unbiased: Float = 0f,
        brightFracUnbiased: Float = 0f,
    ): Float {
        val s50 = ((p50Unbiased - P50_LOW) / (P50_HIGH - P50_LOW)).coerceIn(0f, 1f)
        val s90 = ((p90Unbiased - P90_LOW) / (P90_HIGH - P90_LOW)).coerceIn(0f, 1f)
        val base = BASE_BIAS_EV * max(s50, s90 * P90_WEIGHT)
        val s99 = ((p99Unbiased - P99_LOW) / (P99_HIGH - P99_LOW)).coerceIn(0f, 1f)
        val sFrac = ((brightFracUnbiased - BRIGHT_FRAC_LOW) /
            (BRIGHT_FRAC_HIGH - BRIGHT_FRAC_LOW)).coerceIn(0f, 1f)
        val extra = EXTRA_HIGHLIGHT_BIAS_EV * s99 * sFrac
        return (base + extra).coerceIn(MAX_BRIGHT_BIAS_EV, 0f)
    }

    /** 有状态的帧级控制器：由相机预览测光回调驱动 */
    class Controller {
        private var emaP50 = -1f
        private var emaP90 = -1f
        private var emaP99 = -1f
        private var emaBrightFrac = -1f

        /** 最近一次算出的目标偏置（未量化）；拍照守卫用它判断是否还有未落地的档位 */
        @Volatile private var lastTargetEv = 0f

        /** 当前生效的场景偏置（EV，0 ~ -2.0）；供 [userEvCompSteps] 与拍照帧共用 */
        @Volatile
        var biasEv: Float = 0f
            private set

        /**
         * 慢门计划等非 AE 曝光通路使用的保守偏置：取「当前已生效」与「目标」中更暗的一个，
         * 避免偏置仍在下调途中时按旧值曝光冲顶。
         */
        val effectiveBiasEv: Float
            get() = kotlin.math.min(biasEv, lastTargetEv)

        /**
         * 控制器是否已停在不动点（下一次 onFrame 不会再改偏置）。
         * 拍照守卫用它挡住「还在 0 → -1 → -2 阶梯下调中」的中间帧，
         * 避免用户开相机后立刻按快门、拿到只压了一半的曝光。
         */
        val isSettled: Boolean
            get() = abs(lastTargetEv - biasEv) < HYSTERESIS_EV

        fun reset() {
            emaP50 = -1f
            emaP90 = -1f
            emaP99 = -1f
            emaBrightFrac = -1f
            lastTargetEv = 0f
            biasEv = 0f
        }

        /** 偏置刚变化后清掉跨曝光的混合帧，等 HAL AE 收敛后重新起算 EMA */
        fun resetEma() {
            emaP50 = -1f
            emaP90 = -1f
            emaP99 = -1f
            emaBrightFrac = -1f
        }

        /**
         * 输入一帧收敛后的预览中心区域亮度统计，返回偏置是否发生变化。
         * @param nonSceneCompensationEv 非场景补偿（用户 EV 拨盘 + 工程热调），
         *   反解时与 [biasEv] 一起扣除，避免用户主动加减 EV 被误判成场景变亮/变暗。
         * @param brightFracUnbiased 已按 [nonSceneCompensationEv]+biasEv 反解成 0 EV
         *   等效的「接近饱和」像素占比（由调用方按对比度阈值统计，不参与反解）。
         */
        fun onFrame(
            p50: Float,
            p90: Float,
            p99: Float,
            brightFracUnbiased: Float,
            nonSceneCompensationEv: Float,
        ): Boolean {
            if (p50 <= 0f || p90 <= 0f) return false
            emaP50 = if (emaP50 < 0f) p50 else emaP50 + EMA_ALPHA * (p50 - emaP50)
            emaP90 = if (emaP90 < 0f) p90 else emaP90 + EMA_ALPHA * (p90 - emaP90)
            emaP99 = if (emaP99 < 0f) p99 else emaP99 + EMA_ALPHA * (p99 - emaP99)
            emaBrightFrac = if (emaBrightFrac < 0f) brightFracUnbiased
            else emaBrightFrac + EMA_ALPHA * (brightFracUnbiased - emaBrightFrac)

            val totalComp = nonSceneCompensationEv + biasEv
            val u50 = unbiasedLuma(emaP50, totalComp)
            val u90 = unbiasedLuma(emaP90, totalComp)
            val u99 = unbiasedLuma(emaP99, totalComp)
            val target = targetBiasEv(u50, u90, u99, emaBrightFrac)
            lastTargetEv = target
            val delta = target - biasEv
            if (abs(delta) < HYSTERESIS_EV) return false
            val next = (biasEv + delta.coerceIn(-MAX_STEP_EV, MAX_STEP_EV))
                .coerceIn(MAX_BRIGHT_BIAS_EV, 0f)
            val quantized = quantize(next)
            if (abs(quantized - biasEv) < 0.05f) return false
            biasEv = quantized
            return true
        }
    }
}
