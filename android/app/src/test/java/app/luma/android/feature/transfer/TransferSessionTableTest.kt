package app.luma.android.feature.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * announce/chunk/finish 状态机测试（协议 §3，纯 JVM、不开网络端口）。
 *
 * 覆盖：正常完成、幂等 announce、乱序/越界/超长/空 chunk、写满后忽略多余、
 * finish 校验失败（删 tmp）、接收开关、4GiB 上限、目录不可用降级、abandonAll。
 */
class TransferSessionTableTest {

    private lateinit var directory: File
    private var gateOpen = true
    private var directoryProvider: () -> File? = { directory }

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("luma-transfer-table").toFile()
        gateOpen = true
        directoryProvider = { directory }
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun newTable(freeBytes: (() -> Long?)? = null): TransferSessionTable =
        TransferSessionTable(
            receiveEnabled = { gateOpen },
            destinationDirectory = { directoryProvider() },
            freeBytes = freeBytes ?: { null },
        )

    private fun metadata(
        id: String = UUID.randomUUID().toString(),
        kind: String = "file",
        name: String = "photo.png",
        size: Double,
        sha256: String,
    ) = TransferMetadata(id, kind, name, size, "image/png", sha256)

    private fun temporary(id: String): File =
        File(directory, TransferProtocol.TEMPORARY_PREFIX + id)

    // ---- announce ----

    @Test
    fun announceCreatesTemporarySession() {
        val id = UUID.randomUUID().toString()
        val table = newTable()
        val result = table.announce(metadata(id = id, size = 5.0, sha256 = sha("hello")))

        assertTrue("announce 被接受", result is TransferAnnounceResult.Accepted)
        assertEquals(id, (result as TransferAnnounceResult.Accepted).id)
        assertTrue("建了 .tmp-<id> 会话文件", temporary(id).isFile)
    }

    @Test
    fun announceRejectsMalformedMetadata() {
        val table = newTable()
        assertTrue(
            table.announce(metadata(id = "not-a-uuid", size = 1.0, sha256 = "00")) is
                TransferAnnounceResult.Malformed
        )
        assertTrue(
            table.announce(metadata(kind = "video", size = 1.0, sha256 = "00")) is
                TransferAnnounceResult.Malformed
        )
    }

    @Test
    fun announceRejectsSizeOutOfRange() {
        val table = newTable()
        assertTrue(
            "负 size 拒绝",
            table.announce(metadata(size = -1.0, sha256 = "00")) is TransferAnnounceResult.Rejected
        )
        assertTrue(
            "超 4GiB 拒绝",
            table.announce(
                metadata(size = TransferProtocol.MAXIMUM_BYTES + 1, sha256 = "00")
            ) is TransferAnnounceResult.Rejected
        )
        val boundary = table.announce(
            metadata(size = TransferProtocol.MAXIMUM_BYTES, sha256 = "00")
        )
        assertTrue("恰好 4GiB 是边界内", boundary is TransferAnnounceResult.Accepted)
    }

    @Test
    fun announceRespectsReceivingToggle() {
        gateOpen = false
        val id = UUID.randomUUID().toString()
        val table = newTable()
        val result = table.announce(metadata(id = id, size = 5.0, sha256 = sha("hello")))

        assertTrue(result is TransferAnnounceResult.Rejected)
        assertEquals("receiving disabled", (result as TransferAnnounceResult.Rejected).reason)
        assertFalse("关接收时不建会话", temporary(id).exists())
    }

    @Test
    fun announceIsIdempotentAndPreservesWrittenBytes() {
        val payload = ByteArray(2 * TransferProtocol.CHUNK_BYTES) { (it % 251).toByte() }
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = payload.size.toDouble(), sha256 = sha(payload)))

        assertTrue(table.chunk(id, 0, payload.copyOfRange(0, TransferProtocol.CHUNK_BYTES)) is TransferChunkResult.Ok)

        // 关掉接收开关后重复 announce：同 id 幂等返回原判定，不重置已写字节。
        gateOpen = false
        assertTrue(table.announce(metadata(id = id, size = payload.size.toDouble(), sha256 = sha(payload))) is TransferAnnounceResult.Accepted)
        assertEquals(
            "tmp 未被第二个 announce 截断",
            TransferProtocol.CHUNK_BYTES.toLong(),
            temporary(id).length(),
        )
        // 新 id 在开关关闭时仍被拒绝。
        assertTrue(table.announce(metadata(size = 1.0, sha256 = "00")) is TransferAnnounceResult.Rejected)

        // 已写字节决定了下一个合法 seq 是 1。
        assertTrue(table.chunk(id, 1, payload.copyOfRange(TransferProtocol.CHUNK_BYTES, payload.size)) is TransferChunkResult.Ok)
        val finished = table.finish(id)
        assertTrue(finished is TransferFinishResult.Completed)
        assertEquals(payload.size.toLong(), File((finished as TransferFinishResult.Completed).path).length())
    }

    @Test
    fun announceFailsWhenDirectoryUnavailable() {
        val blocker = File(directory, "blocker")
        blocker.writeBytes(byteArrayOf(1))
        directoryProvider = { File(blocker, "sub") }
        val table = newTable()

        val result = table.announce(metadata(size = 5.0, sha256 = sha("hello")))
        assertTrue(result is TransferAnnounceResult.Rejected)
        assertEquals("cannot create temporary file", (result as TransferAnnounceResult.Rejected).reason)
    }

    // ---- chunk ----

    @Test
    fun chunkRejectsUnknownSession() {
        val table = newTable()
        val result = table.chunk("11111111-2222-3333-4444-555555555555", 0, byteArrayOf(1))
        assertTrue(result is TransferChunkResult.Unknown)
        // 缺 sid/seq 同样按 unknown session 处理（同 Mac 端 guard 语义）。
        assertTrue(table.chunk(null, 0, byteArrayOf(1)) is TransferChunkResult.Unknown)
        assertTrue(table.chunk("11111111-2222-3333-4444-555555555555", null, byteArrayOf(1)) is TransferChunkResult.Unknown)
    }

    @Test
    fun chunkRejectsOutOfOrderSequenceAndAbandonsSession() {
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = 10.0, sha256 = sha("0123456789")))

        // 乱序：第一个 chunk 就给 seq=1。
        assertTrue(table.chunk(id, 1, "0123456789".toByteArray()) is TransferChunkResult.Bad)

        // 会话作废：tmp 已删、后续请求一律 unknown。
        assertFalse(temporary(id).exists())
        assertTrue(table.chunk(id, 0, "0123456789".toByteArray()) is TransferChunkResult.Unknown)
        assertTrue(table.finish(id) is TransferFinishResult.Unknown)
    }

    @Test
    fun chunkRejectsOversizeAndEmptyPayloads() {
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = 10.0, sha256 = sha("0123456789")))

        val oversize = ByteArray(TransferProtocol.CHUNK_BYTES + 1)
        assertTrue(table.chunk(id, 0, oversize) is TransferChunkResult.Bad)
        assertFalse("超长 chunk 作废会话", temporary(id).exists())

        val second = UUID.randomUUID().toString()
        table.announce(metadata(id = second, size = 10.0, sha256 = sha("0123456789")))
        assertTrue(table.chunk(second, 0, ByteArray(0)) is TransferChunkResult.Bad)
        assertFalse("空 chunk 作废会话", temporary(second).exists())
    }

    @Test
    fun chunkAcceptsVariableSizedChunks() {
        val payload = "hello"
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = payload.length.toDouble(), sha256 = sha(payload)))

        // 协议只规定 seq 严格递增与单块 ≤1MiB，不要求固定 1MiB。
        assertTrue(table.chunk(id, 0, "he".toByteArray()) is TransferChunkResult.Ok)
        assertTrue(table.chunk(id, 1, "llo".toByteArray()) is TransferChunkResult.Ok)
        val finished = table.finish(id)
        assertTrue(finished is TransferFinishResult.Completed)
        assertEquals(payload, File((finished as TransferFinishResult.Completed).path).readText())
    }

    @Test
    fun announceRejectsWhenDiskIsFull() {
        val table = newTable(freeBytes = { 2L })
        val result = table.announce(metadata(size = 5.0, sha256 = sha("hello")))
        assertTrue(result is TransferAnnounceResult.Rejected)
        assertEquals("not enough disk space", (result as TransferAnnounceResult.Rejected).reason)
    }

    @Test
    fun chunkRejectsPayloadBeyondDeclaredSize() {
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = 3.0, sha256 = sha("abc")))
        assertTrue(table.chunk(id, 0, "abcdef".toByteArray()) is TransferChunkResult.Bad)
        assertFalse("超出声明长度的 chunk 应作废会话", temporary(id).exists())
    }

    @Test
    fun chunkIgnoresExtraDataAfterSizeReached() {
        val payload = "hello"
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = payload.length.toDouble(), sha256 = sha(payload)))

        assertTrue(table.chunk(id, 0, payload.toByteArray()) is TransferChunkResult.Ok)
        // 写满 size 后忽略多余同号 chunk，等 finish 校验。
        assertTrue(table.chunk(id, 0, "extra!".toByteArray()) is TransferChunkResult.Ok)
        assertEquals(payload.length.toLong(), temporary(id).length())

        val finished = table.finish(id)
        assertTrue(finished is TransferFinishResult.Completed)
        assertEquals(payload, File((finished as TransferFinishResult.Completed).path).readText())
    }

    // ---- finish ----

    @Test
    fun finishCompletesAndMovesToDeduplicatedDestination() {
        val payload = "hello luma".toByteArray()
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, name = "note.txt", size = payload.size.toDouble(), sha256 = sha(payload)))
        table.chunk(id, 0, payload)

        val existing = File(directory, "note.txt")
        existing.writeBytes(byteArrayOf(1))

        val result = table.finish(id)
        assertTrue(result is TransferFinishResult.Completed)
        val completed = result as TransferFinishResult.Completed
        assertEquals("重名落盘追加 (2)", "note (2).txt", completed.fileName)
        assertTrue(completed.path.endsWith("note (2).txt"))
        assertFalse("tmp 改名后消失", temporary(id).exists())
        assertArrayEquals_("落盘内容一致", payload, File(completed.path).readBytes())

        // 幂等性之外的重复 finish：会话已消费。
        assertTrue(table.finish(id) is TransferFinishResult.Unknown)
    }

    @Test
    fun finishRejectsChecksumMismatchAndDeletesTemporary() {
        val payload = "hello luma".toByteArray()
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = payload.size.toDouble(), sha256 = "deadbeef"))
        table.chunk(id, 0, payload)

        assertTrue(table.finish(id) is TransferFinishResult.ChecksumMismatch)
        assertFalse("校验失败删 tmp", temporary(id).exists())
    }

    @Test
    fun finishRejectsSizeMismatchEvenWithCorrectDigest() {
        // 内容摘要正确，但 announce 谎报了更大的 size（协议 §3：size 与实际不符按校验失败处理）。
        val payload = "hello".toByteArray()
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = 10.0, sha256 = sha(payload)))
        table.chunk(id, 0, payload)

        assertTrue(table.finish(id) is TransferFinishResult.ChecksumMismatch)
        assertFalse(temporary(id).exists())
    }

    @Test
    fun finishFailsWhenDirectoryUnavailable() {
        val payload = "hello".toByteArray()
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = payload.size.toDouble(), sha256 = sha(payload)))
        table.chunk(id, 0, payload)

        directoryProvider = { null }
        assertTrue(table.finish(id) is TransferFinishResult.Failed)
        assertFalse("落盘失败也清理 tmp", temporary(id).exists())
    }

    @Test
    fun textKindLandsAsTxtFile() {
        val payload = "剪贴板片段".toByteArray(Charsets.UTF_8)
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(
            metadata(
                id = id,
                kind = "text",
                name = "text-123456",
                size = payload.size.toDouble(),
                sha256 = sha(payload),
            )
        )
        table.chunk(id, 0, payload)

        val result = table.finish(id)
        assertTrue(result is TransferFinishResult.Completed)
        assertEquals("text-123456.txt", (result as TransferFinishResult.Completed).fileName)
    }

    // ---- 会话资源 ----

    @Test
    fun abandonAllDeletesTemporaryFiles() {
        val payload = "hello".toByteArray()
        val id = UUID.randomUUID().toString()
        val table = newTable()
        table.announce(metadata(id = id, size = payload.size.toDouble(), sha256 = sha(payload)))
        table.chunk(id, 0, payload)
        assertTrue(temporary(id).isFile)

        table.abandonAll()
        assertFalse(temporary(id).exists())
        assertTrue(table.chunk(id, 0, payload) is TransferChunkResult.Unknown)
    }

    // ---- helpers ----

    private fun sha(data: ByteArray): String = TransferDigest.sha256Hex(data)

    private fun sha(text: String): String = TransferDigest.sha256Hex(text.toByteArray(Charsets.UTF_8))

    private fun assertArrayEquals_(message: String, expected: ByteArray, actual: ByteArray) {
        org.junit.Assert.assertArrayEquals(message, expected, actual)
    }
}
