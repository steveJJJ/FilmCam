package app.spektralab.engine

import java.io.ByteArrayInputStream

/**
 * JVM 单测用的最小 DNG/TIFF 构造器（从 RawGateCropTest 提取，供多个契约测试共用）。
 * 只造 TIFF 头 + IFD + ActiveArea 外存值池，够几何解析与 ActiveArea 改写用。
 */
internal object TestDngFactory {

    fun dng160x120(activeArea: IntArray): ByteArray {
        val base = tiff(listOf(0x0100 to 160, 0x0101 to 120, 0xc68d to 0) to emptyList())
        val (out, aaOff) = withActiveArea(base, activeArea)
        out.writeTagValue(0xc68d, aaOff)
        return out
    }

    fun geometry(bytes: ByteArray): SpektraProcessor.TiffGeometry? {
        val ins = ByteArrayInputStream(bytes)
        ins.read(ByteArray(8))
        return SpektraProcessor.tiffGeometry(ins, bytes.copyOf(8))
    }

    private fun tiff(
        vararg ifds: Pair<List<Pair<Int, Int>>, List<Int>>,
    ): ByteArray {
        val header = ByteArray(8)
        header[0] = 'I'.code.toByte(); header[1] = 'I'.code.toByte()
        header.writeU16(2, 42)
        val sizes = ifds.map { (entries, _) -> 2 + 12 * entries.size + 4 }
        val offsets = IntArray(ifds.size)
        var cur = 8
        for (i in ifds.indices) { offsets[i] = cur; cur += sizes[i] }
        header.writeU32(4, offsets[0])
        val out = ByteArray(cur)
        System.arraycopy(header, 0, out, 0, 8)
        for ((i, ifd) in ifds.withIndex()) {
            val (entries, subs) = ifd
            var p = offsets[i]
            out.writeU16(p, entries.size + if (subs.isEmpty()) 0 else 1)
            p += 2
            for ((tag, value) in entries) {
                out.writeU16(p, tag)
                out.writeU16(p + 2, 4)
                out.writeU32(p + 4, 1)
                out.writeU32(p + 8, if (value == -1 && i + 1 < ifds.size) offsets[i + 1] else value)
                p += 12
            }
            if (subs.isNotEmpty()) {
                out.writeU16(p, 0x0141)
                out.writeU16(p + 2, 4)
                out.writeU32(p + 4, subs.size)
                if (subs.size == 1) {
                    out.writeU32(p + 8, if (subs[0] == -1 && i + 1 < ifds.size) offsets[i + 1] else subs[0])
                }
                p += 12
            }
            out.writeU32(p, if (i + 1 < ifds.size) offsets[i + 1] else 0)
        }
        return out
    }

    private fun withActiveArea(bytes: ByteArray, tlbr: IntArray): Pair<ByteArray, Int> {
        val out = bytes.copyOf(bytes.size + 16)
        val off = bytes.size
        for (k in 0..3) out.writeU32(off + 4 * k, tlbr[k])
        return out to off
    }

    private fun ByteArray.writeTagValue(tag: Int, value: Int) {
        val n = readU16(8)
        var p = 10
        repeat(n) {
            if (readU16(p) == tag) { writeU32(p + 4, 4); writeU32(p + 8, value) }
            p += 12
        }
    }

    private fun ByteArray.readU16(off: Int): Int =
        (this[off].toInt() and 0xFF) or ((this[off + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.writeU16(off: Int, v: Int) {
        this[off] = (v and 0xFF).toByte(); this[off + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun ByteArray.writeU32(off: Int, v: Int) {
        writeU16(off, v and 0xFFFF); writeU16(off + 2, (v shr 16) and 0xFFFF)
    }
}
