package com.filmcam.app

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pro 模式取景窗绿色 ISO 读数的刷新契约（01-02 真机：「专业模式下设置 ISO，预览窗绿色 ISO 没有变动」）。
 *
 * 根因：`updateViewfinderIndicators()` 用 `lastIndicatorKey` 去重，但那个 key 只拼了
 * 对焦/EV/快门刻度/闪光/WB/shownSec，没有 ISO。只拧 ISO 时这些字段一个都不变，
 * 于是 `if (key == lastIndicatorKey) return` 把刷新整个吞掉，`setIndicators()` 不调用，
 * 取景窗里 `Indicators.isoText` 永远停在进 Pro 那一瞬的值。机顶 LCD 走
 * `updateLcd()` → `T3LcdView.setState()` 是另一条链路，照常更新，所以表现为
 * 「设置明明生效了，只有绿色读数不动」。
 *
 * 这里钉住 key 必须包含 isoText，防止以后接线时又把它漏掉。
 */
class ProIsoReadoutContractTest {

    private fun mainSource(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val d = dir ?: return null
            val main = File(d, "app/src/main")
            if (main.isDirectory) return main
            dir = d.parentFile
        }
        return null
    }

    private fun indicatorBlock(): String {
        assertNotNull("源码扫描必须真的跑到，不能静默跳过", mainSource())
        val s = File(mainSource()!!, "java/com/filmcam/app/MainActivity.kt").readText()
        return s.substringAfter("private fun updateViewfinderIndicators(", "")
            .substringBefore("\n    /** 胶卷档位", "")
    }

    @Test
    fun `去重 key 必须包含 ISO 读数且计算在 key 之前`() {
        val b = indicatorBlock()
        assertTrue("必须先算出 isoText（Pro=ISO xxx / ISO AUTO，非 Pro=null）",
            b.contains("val isoText = if (proMode)"))
        assertTrue("去重 key 末尾必须拼上 isoText，否则只改 ISO 会被去重吞掉",
            b.contains("\$shownSec|\$isoText\""))
        assertTrue("isoText 计算必须早于 key 拼接",
            b.indexOf("val isoText = if (proMode)") < b.indexOf("val key = "))
        assertTrue("key 拼完仍要有去重早退（不去重会让光源每 150ms 刷一次 View）",
            b.contains("if (key == lastIndicatorKey) return"))
        assertTrue("setIndicators 必须直接用同一个 isoText，不能另算一遍",
            b.contains("isoText = isoText"))
    }

    @Test
    fun `取景窗绿色读数仍按 Pro 手动档位生成`() {
        val s = File(mainSource()!!, "java/com/filmcam/app/MainActivity.kt").readText()
        assertTrue("Pro 读数取 isoLabels（A/100/200/400/800/1600/3200）",
            s.contains("val v = isoLabels[isoIdx]"))
        assertTrue("A 档显示 ISO AUTO，其余显示 ISO <值>",
            s.contains("if (v == \"A\") \"ISO AUTO\" else \"ISO \$v\""))
        assertTrue("stepIso 改档后必须经 applyProSettings 触发刷新",
            s.substringAfter("private fun stepIso(", "").substringBefore("\n    }", "")
                .contains("applyProSettings()"))
    }
}
