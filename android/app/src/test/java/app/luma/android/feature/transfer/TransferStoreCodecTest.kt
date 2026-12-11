package app.luma.android.feature.transfer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 传输记录/偏好的磁盘编解码与清理逻辑测试（纯 JVM）：
 * 字段名契约、上限 200 新的在前、损坏容错、24h `.tmp-*` 启动清理。
 */
class TransferStoreCodecTest {

    // ---- 记录编解码 ----

    private val sample = TransferRecord(
        id = "11111111-2222-3333-4444-555555555555",
        direction = TransferRecord.DIRECTION_RECEIVED,
        kind = "file",
        name = "photo.png",
        size = 1024.5,
        at = 1765432100.5,
        path = "/data/received/photo.png",
        peer = "Mac",
        status = "done",
    )

    @Test
    fun recordArchiveFieldNamesMatchTheProtocol() {
        val bytes = TransferRecordsArchive.encode(listOf(sample))
        val element = Json.parseToJsonElement(bytes.decodeToString())
            .jsonArray.single().jsonObject

        assertEquals(
            "磁盘字段名与协议 §4 一致",
            setOf("id", "direction", "kind", "name", "size", "at", "path", "peer", "status"),
            element.keys,
        )
    }

    @Test
    fun recordArchiveRoundTripAndCorruptionFallback() {
        val bytes = TransferRecordsArchive.encode(listOf(sample))
        assertEquals(listOf(sample), TransferRecordsArchive.decode(bytes))

        assertEquals(emptyList<TransferRecord>(), TransferRecordsArchive.decode("[]".toByteArray()))
        assertNull("损坏 JSON 返回 null（调用方回退默认）", TransferRecordsArchive.decode("not json".toByteArray()))
        assertNull(TransferRecordsArchive.decode(ByteArray(0)))
    }

    @Test
    fun recordAppendIsNewestFirstCappedAt200() {
        var records = emptyList<TransferRecord>()
        val added = (1..205).map { index ->
            val record = sample.copy(id = "id-$index", name = "file-$index")
            records = TransferRecordsArchive.append(records, record)
            record
        }

        assertEquals("上限 200 条", 200, records.size)
        assertEquals("新的在前", added.last(), records.first())
        assertEquals("最旧的被丢弃", added[5], records.last())
        assertEquals("次序保持 newest → oldest", added[204 - 1], records[1])
    }

    // ---- 偏好编解码 ----

    @Test
    fun prefsRoundTripAndDefaults() {
        val data = TransferPrefsData(receivingEnabled = false)
        val decoded = TransferPrefsArchive.decode(TransferPrefsArchive.encode(data))
        assertEquals(data, decoded)
        assertFalse(decoded!!.receivingEnabled)

        // 默认开（协议 §3）：损坏/空对象都回退默认。
        assertTrue(TransferPrefsData().receivingEnabled)
        assertTrue(TransferPrefsArchive.decode("{}".toByteArray())!!.receivingEnabled)
        assertNull(TransferPrefsArchive.decode("not json".toByteArray()))
    }

    // ---- 启动清理（协议 §5） ----

    @Test
    fun cleanStaleTemporaryFilesRemovesOnlyOldTemporaries() {
        val directory = Files.createTempDirectory("luma-transfer-store").toFile()
        try {
            val now = System.currentTimeMillis()
            val hour = 3600 * 1000L

            val stale = File(directory, ".tmp-stale").apply { writeBytes(byteArrayOf(1)) }
            stale.setLastModified(now - 25 * hour)
            val fresh = File(directory, ".tmp-fresh").apply { writeBytes(byteArrayOf(1)) }
            fresh.setLastModified(now - 1 * hour)
            val regular = File(directory, "received.txt").apply { writeBytes(byteArrayOf(1)) }
            regular.setLastModified(now - 25 * hour)

            TransferStore.cleanStaleTemporaryFiles(directory, now)

            assertFalse("超 24h 的 .tmp-* 被清理", stale.exists())
            assertTrue("24h 内的 .tmp-* 保留", fresh.exists())
            assertTrue("非 .tmp-* 不动", regular.exists())

            // 目录不存在时静默。
            TransferStore.cleanStaleTemporaryFiles(File(directory, "missing"), now)
        } finally {
            directory.deleteRecursively()
        }
    }
}
