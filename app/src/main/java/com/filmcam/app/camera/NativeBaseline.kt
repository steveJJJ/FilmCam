package com.filmcam.app.camera

import android.content.Context

/**
 * 「引擎原生基线」A/B 开关（工程控制台，默认关 = 当前版）。
 *
 * 开 = 关闭两层 App 侧自造补丁（末端 [app.spektralab.engine.ToneCurve] 与
 * [SceneAdaptiveBias] 逐帧拉平），回到 spektrafilm 引擎原生输出，用来和当前版
 * 在同一台手机、同一场景做肉眼 A/B，再决定按卷物理标定的方向。
 *
 * 只影响成像，不改胶卷/母片/片框/暗房编辑数据；关掉即完全恢复当前行为。
 */
object NativeBaseline {

    const val PREF_KEY = "filmcam_dev_native_baseline"

    fun isOn(context: Context): Boolean = runCatching {
        context.getSharedPreferences("filmcam", Context.MODE_PRIVATE)
            .getBoolean(PREF_KEY, false)
    }.getOrDefault(false)
}
