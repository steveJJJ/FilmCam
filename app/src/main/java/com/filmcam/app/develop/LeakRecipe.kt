package com.filmcam.app.develop

import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * 随机漏光配方（vc115）：把一次保存的随机 seed 确定性地展开成一组漏光参数。
 *
 * 设计目标（用户 11-27 拍板）：
 *  - 用户只拨一个开关（像日期那样），不调强度/位置/颜色；
 *  - **每次点保存都换一个 seed → 一个全新漏光形态**，模拟胶片机身
 *    「不知道这次会从哪里漏进来、漏成什么颜色」的未知感；
 *  - 同一个 seed 必须复现同一组参数 → 编辑预览、导出、验真重导三处一致，
 *    重导（导出验真失败）不会把漏光换掉。
 *
 * 两条渲染通路共用这一个配方：
 *  - 片边档：把 seed 传进引擎 `overscan_frame_seed` + `overscan_leaks` 强度，
 *    由引擎的 `spk_overscan_light` 按齿孔几何/色偏/seed 合成（物理最真）；
 *  - 无框 / 白边档：本地 [LeakRenderer] 按同一组 angle/tint/amount 作线性光加色。
 *    两条通路**共用 seed 与色板**，风格才不会各说各话。
 *
 * 纯 Kotlin、无 Android 依赖，可在 JVM 单测里断言确定性与取值范围。
 */
object LeakRecipe {

    /** 引擎 `overscan_leaks` 的取值范围（参考 App 滑杆 0..4；只取中上段，避免爆白）。 */
    private const val ENGINE_MIN = 0.6f
    private const val ENGINE_MAX = 2.8f

    /** 本地线性光加色的强度范围（真机 11-27 反馈：0.44 上限像斜切色块，降到 0.26 更接近胶片）。 */
    private const val LOCAL_MIN = 0.10f
    private const val LOCAL_MAX = 0.26f

    /**
     * 四档暖色索引（11-28 对齐引擎后只用来选暖色偏移）。
     * 引擎的 fog_rgb = 2800K 经胶片灵敏度，不含冷青蓝/品红；
     * 实际加色在 [LeakRenderer.warmRgb] 里按暖琥珀近似，下面的 ARGB 只留作历史兼容。
     */
    data class Palette(val hot: Int, val mid: Int, val fringe: Int)

    val PALETTES: List<Palette> = listOf(
        Palette(0xFFFFF3C4.toInt(), 0xFFFF8A3D.toInt(), 0xFFC1357A.toInt()),  // 暖琥珀
        Palette(0xFFDFF4FF.toInt(), 0xFF5AA8E8.toInt(), 0xFF8E5AC9.toInt()),  // 冷青蓝
        Palette(0xFFFFE0F2.toInt(), 0xFFF05FA8.toInt(), 0xFF7B4BC4.toInt()),  // 品红
        Palette(0xFFFFF7DE.toInt(), 0xFFF6B93B.toInt(), 0xFFE06A4F.toInt()),  // 钨丝暖
    )

    /** 一次漏光的完整展开结果。 */
    data class Params(
        val seed: Long,
        val angleDeg: Float,     // 光从哪边射入（0=右，90=下，180=左，270=上）
        val paletteIndex: Int,
        val localAmount: Float,  // 本地线性加色强度
        val engineLeaks: Float,  // 引擎 overscan_leaks 值
        val engineSeed: Int,     // 引擎 overscan_frame_seed
        val streak: Float,       // 平行条纹强度（0.3~0.8）
    )

    /** 从 seed 确定性展开——同一 seed 任何地方算出同一配方。 */
    fun fromSeed(seed: Long): Params {
        val rnd = Random(seed)
        val paletteIndex = rnd.nextInt(PALETTES.size)
        return Params(
            seed = seed,
            angleDeg = rnd.nextFloat() * 360f,
            paletteIndex = paletteIndex,
            localAmount = LOCAL_MIN + rnd.nextFloat() * (LOCAL_MAX - LOCAL_MIN),
            engineLeaks = ENGINE_MIN + rnd.nextFloat() * (ENGINE_MAX - ENGINE_MIN),
            engineSeed = (seed and 0x7FFFFFFF).toInt().coerceAtLeast(1),
            streak = 0.3f + rnd.nextFloat() * 0.5f,
        )
    }

    /**
     * 每次保存生成一个**新** seed。
     * 用 nanoTime 与 SecureRandom 混合：既避免同毫秒连点撞车，也避免
     * 用户能从时间戳猜出形态（"未知感"的一部分）。
     */
    fun freshSeed(): Long {
        val secure = java.security.SecureRandom()
        return (System.nanoTime() xor secure.nextLong())
            .let { if (it == 0L) 1L else it }
    }
}
