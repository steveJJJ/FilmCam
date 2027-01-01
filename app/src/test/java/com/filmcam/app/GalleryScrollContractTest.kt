package com.filmcam.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 暗房成片网格滚动位置保持契约（vc126）。 */
class GalleryScrollContractTest {

    private fun read(rel: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val d = dir ?: return null
            val root = File(d, rel)
            if (root.exists()) return root.readText()
            dir = d.parentFile
        }
        return null
    }

    @Test
    fun `网格列表未变时不重建adapter`() {
        val g = read("app/src/main/java/com/filmcam/app/GalleryActivity.kt") ?: return
        assertTrue("必须比较新旧列表", g.contains("photos == currentPhotoUris"))
        assertTrue("列表未变必须直接返回", g.contains("if (photos == currentPhotoUris && rvGallery.adapter != null)"))
        assertTrue("必须保存实例状态", g.contains("override fun onSaveInstanceState"))
        assertTrue("必须恢复实例状态", g.contains("lm?.onRestoreInstanceState(savedState)"))
    }

    @Test
    fun `看片页返回时定位到当前查看的那张`() {
        val g = read("app/src/main/java/com/filmcam/app/GalleryActivity.kt") ?: return
        val v = read("app/src/main/java/com/filmcam/app/PhotoViewerActivity.kt") ?: return
        assertTrue("网格必须接收返回结果", g.contains("ActivityResultContracts.StartActivityForResult()"))
        assertTrue("网格必须应用返回滚动", g.contains("applyPendingReturnScroll()"))
        assertTrue("网格点击必须走带结果的启动器", g.contains("openPhotoViewer.launch(intent, opts)"))
        assertTrue("看片页必须暴露结果键", v.contains("const val EXTRA_RESULT_URI"))
        assertTrue("看片页必须在finish时回传", v.contains("override fun finish()") &&
            v.contains("setResult("))
    }

    @Test
    fun `锚点按URI恢复不被顶部插入的新片带偏`() {
        val old = listOf("c://1", "c://2", "c://3", "c://4")
        val anchor = GalleryScrollAnchor("c://3", position = 2, top = -40)
        val inserted = listOf("c://99", "c://1", "c://2", "c://3", "c://4")
        val target = anchor.resolve(inserted)!!
        assertEquals(3, target.position)
        assertEquals(-40, target.offset)
    }

    @Test
    fun `锚点项仍在原位时位置不变`() {
        val anchor = GalleryScrollAnchor("c://20", position = 19, top = 0)
        val target = anchor.resolve((1..40).map { "c://$it" })!!
        assertEquals(19, target.position)
        assertEquals(0, target.offset)
    }

    @Test
    fun `锚点项被删时回落到同位置最近一项`() {
        val anchor = GalleryScrollAnchor("c://15", position = 14, top = -12)
        val shrunk = (1..10).map { "c://$it" }
        val target = anchor.resolve(shrunk)!!
        assertEquals(9, target.position)
        assertEquals(-12, target.offset)
    }

    @Test
    fun `空列表或无锚点时返回null`() {
        assertNull(GalleryScrollAnchor("c://1", 0, 0).resolve(emptyList()))
        assertNull(GalleryScrollAnchor(null, -1, 0).resolve(listOf("c://1")))
    }
}
