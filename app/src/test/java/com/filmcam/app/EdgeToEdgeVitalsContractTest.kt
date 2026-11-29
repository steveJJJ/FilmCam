package com.filmcam.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Play Android Vitals（无边框 / 弃用 API）回归契约。
 *
 * vc114 在 Play 收到三条提醒，其中前两条的根因是：
 *  - 有 Activity 没接 EdgeToEdge.setup，targetSdk 35+ 强制边到边后控件被系统栏遮挡；
 *  - 源码里还残留 setStatusBarColor / setNavigationBarColor /
 *    LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES 这类已弃用调用。
 * 这里用源码扫描守住修复，避免日后新增页面再次漏接。
 */
class EdgeToEdgeVitalsContractTest {

    private val mainSrc = File("src/main/java")

    /** 去掉整行注释，避免文档/说明里的 API 名造成误报。 */
    private fun codeLines(f: File): List<String> = f.readLines(Charsets.UTF_8)
        .map { it.trim() }
        .filterNot { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") || it.startsWith("*/") }

    @Test
    fun `所有生产 Activity 都接入 EdgeToEdge`() {
        val files = mainSrc.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val activities = files.filter { f ->
            codeLines(f).any { line ->
                line.contains(": AppCompatActivity()") || line.contains(": AppCompatActivity(")
            }
        }
        assertTrue("未找到任何 AppCompatActivity，测试路径不对", activities.isNotEmpty())
        activities.forEach { f ->
            val body = codeLines(f).joinToString("\n")
            assertTrue(
                "${f.name} 未调用 EdgeToEdge.setup（targetSdk 36 会被系统栏遮挡）",
                body.contains("EdgeToEdge.setup("),
            )
        }
    }

    @Test
    fun `主源码不再使用弃用的系统栏与挖孔 API`() {
        val banned = listOf(
            "setStatusBarColor(",
            "setNavigationBarColor(",
            "LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES",
            "WindowCompat.setDecorFitsSystemWindows(",
        )
        mainSrc.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            codeLines(f).forEachIndexed { index, line ->
                banned.forEach { api ->
                    assertTrue(
                        "${f.name}:${index + 1} 仍在用已弃用 API: $api",
                        !line.contains(api),
                    )
                }
            }
        }
    }

    @Test
    fun `含输入框的配对页声明 adjustResize`() {
        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        val pairBlock = manifest.substringAfter("android:name=\".flash.FlashPairActivity\"", "")
            .substringBefore("/>", "")
        assertTrue(
            "FlashPairActivity 含 EditText，边到边下必须 adjustResize",
            pairBlock.contains("android:windowSoftInputMode=\"adjustResize\""),
        )
    }
}
