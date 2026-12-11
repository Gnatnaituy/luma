package app.luma.android.feature.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 净化与去重命名测试（协议 §4，语义对齐 Mac 端 `TransferNaming`）：
 * 路径分隔符 / 控制字符 / Unicode 保留 / 超长截断 / 空名回退 / 去重序列。
 */
class TransferNamingTest {

    // ---- sanitize ----

    @Test
    fun sanitizeReplacesPathSeparators() {
        assertEquals("a-b-c.txt", TransferNaming.sanitize("a/b:c.txt"))
        // 反斜杠不是路径分隔符（与 Mac 端一致：只替换 "/" 与 ":"）。
        assertEquals("a\\b", TransferNaming.sanitize("a\\b"))
    }

    @Test
    fun sanitizeRemovesControlCharacters() {
        assertEquals("badname.txt", TransferNaming.sanitize("bad\u0000name\u0007.txt"))
        assertEquals("line1line2more", TransferNaming.sanitize("line1\nline2\rmore"))
        assertEquals("ab", TransferNaming.sanitize("a\u2028b"))
        assertEquals("ab", TransferNaming.sanitize("a\u0085b"))
        // DEL(0x7F) 非控制位（< 0x20），保留。
        assertEquals("a\u007Fb", TransferNaming.sanitize("a\u007Fb"))
    }

    @Test
    fun sanitizePreservesUnicode() {
        assertEquals("照片 🌊.txt", TransferNaming.sanitize("照片 🌊.txt"))
        assertEquals("การ์ด.png", TransferNaming.sanitize("การ์ด.png"))
    }

    @Test
    fun sanitizeTrimsWhitespaceAndFallsBackToUnnamed() {
        assertEquals("名字", TransferNaming.sanitize("  名字  "))
        assertEquals("unnamed", TransferNaming.sanitize("   "))
        assertEquals("unnamed", TransferNaming.sanitize(""))
        // 全是分隔符也先替换再判空。
        assertEquals("-", TransferNaming.sanitize("/"))
    }

    @Test
    fun sanitizeTruncatesTo180CodePoints() {
        assertEquals(180, TransferNaming.sanitize("a".repeat(300)).length)
        assertEquals(180, TransferNaming.sanitize("字".repeat(300)).length)
        // 补充平面字符按码点计数：100 个 emoji 不截断。
        val emoji = "🌊".repeat(100)
        assertEquals(emoji, TransferNaming.sanitize(emoji))
        // 200 个 emoji 截到 180 个码点（360 个 UTF-16 单元）。
        val long = TransferNaming.sanitize("🌊".repeat(200))
        assertEquals(360, long.length)
        assertEquals(180, long.codePointCount(0, long.length))
        // 截断只发生在超长时。
        assertEquals("photo.png", TransferNaming.sanitize("photo.png"))
    }

    // ---- deduplicated ----

    @Test
    fun deduplicatedReturnsFreeNameDirectly() {
        assertEquals("a.txt", TransferNaming.deduplicated(emptySet(), "a.txt"))
        assertEquals("a.txt", TransferNaming.deduplicated(setOf("other.txt"), "a.txt"))
    }

    @Test
    fun deduplicatedAppendsSequenceWithExtension() {
        assertEquals("a (2).txt", TransferNaming.deduplicated(setOf("a.txt"), "a.txt"))
        assertEquals(
            "a (3).txt",
            TransferNaming.deduplicated(setOf("a.txt", "a (2).txt"), "a.txt"),
        )
        assertEquals("file (2)", TransferNaming.deduplicated(setOf("file"), "file"))
        // 双扩展名按最后一个扩展去重（同 NSString.pathExtension）。
        assertEquals("a.tar (2).gz", TransferNaming.deduplicated(setOf("a.tar.gz"), "a.tar.gz"))
    }

    @Test
    fun deduplicatedMatchesNSStringEdgeCases() {
        // 隐藏文件：扩展名取到、stem 为空（Mac 端同输出）。
        assertEquals(" (2).hidden", TransferNaming.deduplicated(setOf(".hidden"), ".hidden"))
        // 末尾孤点：无扩展名，stem 剥去末尾「.」。
        assertEquals("a (2)", TransferNaming.deduplicated(setOf("a."), "a."))
    }

    @Test
    fun uniqueDestinationUsesTheFileSystem() {
        val directory = Files.createTempDirectory("luma-naming").toFile()
        try {
            val free = TransferNaming.uniqueDestination(directory, "free.txt")
            assertEquals("free.txt", free.name)
            free.writeBytes(byteArrayOf(1))

            val deduped = TransferNaming.uniqueDestination(directory, "free.txt")
            assertEquals("free (2).txt", deduped.name)
            assertFalse(deduped.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    // ---- destinationFileName ----

    @Test
    fun textKindGetsTxtExtension() {
        assertEquals("text-123456.txt", nameFor(kind = "text", raw = "text-123456"))
        assertEquals("note.txt", nameFor(kind = "text", raw = "note"))
        assertEquals("note.md", nameFor(kind = "text", raw = "note.md"))
        assertEquals("unnamed.txt", nameFor(kind = "text", raw = ""))
        assertEquals("text.txt", nameFor(kind = "text", raw = ".txt"))
        assertEquals("a.txt", nameFor(kind = "text", raw = "a."))
    }

    @Test
    fun fileKindKeepsSanitizedName() {
        assertEquals("a-b.png", nameFor(kind = "file", raw = "a/b.png"))
        assertEquals("unnamed", nameFor(kind = "file", raw = ""))
    }

    private fun nameFor(kind: String, raw: String): String =
        TransferNaming.destinationFileName(
            TransferMetadata(
                id = "11111111-2222-3333-4444-555555555555",
                kind = kind,
                name = raw,
                size = 1.0,
                mime = "application/octet-stream",
                sha256 = "00",
            )
        )
}
