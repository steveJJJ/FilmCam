package com.filmcam.app.camera

/**
 * 中心重点测光区域（12-06「成片过曝」层 2 的拍摄端修复）。
 *
 * 为什么要它：未点屏时 App 完全不下发 `CONTROL_AE_REGIONS`，HAL 走全画面平均
 * 测光。逆光 / 大面积暗部场景下，暗部把平均拉低 → HAL 把曝光推过头 → RAW 高光
 * 直接顶到白位（取证：315 帧里 6 帧 0 档 p50 已 201~216 且增益斜率塌陷，
 * 冲洗端任何负增益都压不动）。这正是用户「点屏测光才准」的原因 —— 点屏才会
 * 下发测光区。
 *
 * 为什么只做中心重点、不做自动负 EV：自动判断逆光要读预览亮度分布，误判会直接
 * 毁掉正常帧；中心重点是相机厂商的标准做法，方向确定、可回退（工程模式可关）。
 *
 * 几何刻意保持**温和**：区域取传感器短边的 [CENTER_FRACTION]（面积约占 1/4），
 * 而不是点屏那种 20% 小方块。区域太小等于点测光，主体偏暗时会把整幅推亮；
 * 太大又退回全画面平均。1/4 面积在「主体优先」与「不被局部带偏」之间取中。
 *
 * 纯 Kotlin、无 Android 依赖，JVM 单测可直接验几何。
 */
object MeteringRegions {

    /** 中心重点测光区域边长占传感器短边的比例。 */
    const val CENTER_FRACTION = 0.5f

    /** MeteringRectangle 权重上限（HAL 规范：0..1000）。 */
    const val WEIGHT_MAX = 1000

    /**
     * 以 active array 中心为心、按 [fraction] 取一个居中矩形。
     *
     * @return `[x, y, w, h]`；尺寸非法时返回 null（调用侧不下发，保持 HAL 默认）。
     */
    fun centerWeighted(
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        fraction: Float = CENTER_FRACTION,
    ): IntArray? {
        if (width <= 0 || height <= 0) return null
        val f = fraction.coerceIn(0.05f, 1f)
        // 按短边取比例、长边同比例，保证横竖屏都是同一个「中心 1/4 面积」
        val w = (width * f).toInt().coerceIn(1, width)
        val h = (height * f).toInt().coerceIn(1, height)
        val x = left + (width - w) / 2
        val y = top + (height - h) / 2
        return intArrayOf(x, y, w, h)
    }
}
