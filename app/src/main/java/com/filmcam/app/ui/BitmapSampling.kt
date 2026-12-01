package com.filmcam.app.ui

/**
 * 显示用位图的「按目标尺寸降采样」计算，纯 JVM 逻辑、不依赖 Android 类。
 *
 * 背景：Google Play Android Vitals 会检测「用 BitmapFactory 解码大图但没设
 * inSampleSize」。本项目真正命中的是两处**显示用**小 View：
 *  - FilmReelView 的胶卷图标（512² 资源在 xxhdpi 放大到 1536²≈9.4MB，却只画 72dp）
 *  - CalibListActivity 的列表缩略图（固定 1/16，超大图仍 4.7MB/张）
 * 冲洗/导出/验真链路里的全分辨率解码是像素级后处理，降采样会毁掉成片，
 * 不能用本工具，已在这些文件的注释里逐条说明。
 *
 * 算法采用 Android 官方推荐：**保证采样后仍 ≥ 目标显示尺寸**的最大 2 的幂。
 * 这样既把内存降到接近显示所需，又不会因为过度采样让小图发糊。
 * `decodeResource` 的 outWidth 已含 density 缩放，final 尺寸 = outWidth / sample，
 * 直接用它算即可自洽。
 */
object BitmapSampling {

    /**
     * 按目标长边（像素）算 inSampleSize（2 的幂）。
     *
     * 例（xxhdpi，density=3）：
     *  - 图标 1536² → 目标 96dp*3=288 → sample 4（1536/4=384 ≥ 288）
     *  - 普通缩略图 4000×3000 → 目标 64dp*3=192 → sample 16（250 ≥ 192）
     *  - 超大缩略图 30000×20000 → 目标 192 → sample 128（234 ≥ 192）
     *
     * @param maxSample 采样上限，防止极端尺寸下无限翻倍；默认 64 足够覆盖相机图。
     */
    fun sampleForLongEdge(
        srcWidth: Int,
        srcHeight: Int,
        targetLongEdgePx: Int,
        maxSample: Int = 64,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || targetLongEdgePx <= 0) return 1
        val longest = maxOf(srcWidth, srcHeight)
        var sample = 1
        while (sample < maxSample && longest / (sample * 2) >= targetLongEdgePx) {
            sample *= 2
        }
        return sample
    }
}
