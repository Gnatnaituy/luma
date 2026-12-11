package app.luma.android.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.JsonObject

/**
 * 墓碑生命周期测试。
 *
 * 生命周期逻辑在 [MetaTable]（无 Android 依赖，JVM 可直接实例化），
 * 磁盘编解码由 [SyncMetaStore.encodeSnapshot]/[decodeSnapshot] 覆盖；
 * 两者共同构成 SyncMetaStore 的行为。
 */
class SyncMetaStoreTest {

    private val datasetKey = "calendar.events"
    private val retention = SyncProtocol.TOMBSTONE_RETENTION_SECONDS

    // ---- 基础读写 ----

    @Test
    fun emptyByDefault() {
        val table = MetaTable()
        assertNull(table.get(datasetKey, "e1"))
        assertEquals(emptyMap<String, RecordMeta>(), table.dataset(datasetKey))
        assertEquals(emptySet<String>(), table.tombstoneIds(datasetKey))
    }

    @Test
    fun putGetAndRemove() {
        val table = MetaTable()
        val meta = RecordMeta(DEV, updatedAt = 100.0)
        table.put(datasetKey, "e1", meta)
        assertEquals(meta, table.get(datasetKey, "e1"))
        table.put(datasetKey, "e2", RecordMeta(DEV, updatedAt = 200.0, deletedAt = 200.0))
        assertEquals(setOf("e2"), table.tombstoneIds(datasetKey))
        assertEquals(mapOf("e1" to meta, "e2" to RecordMeta(DEV, 200.0, 200.0)), table.dataset(datasetKey))

        table.remove(datasetKey, "e1")
        assertNull(table.get(datasetKey, "e1"))
        assertNotNull(table.get(datasetKey, "e2"))
    }

    // ---- 墓碑生命周期（协议 §6：保留 30 天后清理）----

    @Test
    fun tombstoneSurvivesWithinRetentionAndIsPurgedAfter() {
        val now = 1_000_000.0
        val table = MetaTable()
        table.put(datasetKey, "live", RecordMeta(DEV, updatedAt = now))
        table.put(datasetKey, "tomb", RecordMeta(DEV, updatedAt = now, deletedAt = now))

        // 30 天整：updatedAt == now - retention + retention → 保留（严格小于才清理）。
        assertTrue(!table.purgeExpiredTombstones(now + retention))
        assertNotNull(table.get(datasetKey, "tomb"))

        // 超过 30 天：墓碑被清理，存活 meta 不受影响。
        assertTrue(table.purgeExpiredTombstones(now + retention + 1.0))
        assertNull(table.get(datasetKey, "tomb"))
        assertNotNull(table.get(datasetKey, "live"))
        assertEquals(emptySet<String>(), table.tombstoneIds(datasetKey))
    }

    @Test
    fun purgeCleansUpEmptyDatasetEntries() {
        val table = MetaTable()
        table.put(datasetKey, "tomb", RecordMeta(DEV, updatedAt = 100.0, deletedAt = 100.0))
        table.purgeExpiredTombstones(nowSeconds = 100.0 + retention + 1.0)
        assertEquals(emptyMap<String, RecordMeta>(), table.dataset(datasetKey))
    }

    // ---- applyDataset 对齐（合并结果写回 meta）----

    @Test
    fun applyDatasetReplacesMetaForDatasetAndLeavesOthersUntouched() {
        val table = MetaTable()
        table.put(datasetKey, "gone", RecordMeta(DEV, updatedAt = 100.0))
        table.put("weather.locations", "keep", RecordMeta(DEV, updatedAt = 100.0))

        // 合并结果：new1 存活、new2 墓碑（来自对端）。
        table.applyDataset(
            datasetKey,
            records = listOf(
                SyncRecord(
                    id = "new1",
                    deviceId = DEV_B,
                    updatedAt = 300.0,
                    deletedAt = null,
                    payload = JsonObject(emptyMap()),
                ),
                SyncRecord(
                    id = "new2",
                    deviceId = DEV_B,
                    updatedAt = 400.0,
                    deletedAt = 400.0,
                    payload = JsonObject(emptyMap()),
                ),
            ),
        )

        assertNull("合并后消失的记录 meta 一并移除", table.get(datasetKey, "gone"))
        assertEquals(RecordMeta(DEV_B, 300.0), table.get(datasetKey, "new1"))
        assertEquals(RecordMeta(DEV_B, 400.0, 400.0), table.get(datasetKey, "new2"))
        assertEquals(setOf("new2"), table.tombstoneIds(datasetKey))
        assertEquals(RecordMeta(DEV, 100.0), table.get("weather.locations", "keep"))
    }

    @Test
    fun applyEmptyDatasetClearsMeta() {
        val table = MetaTable()
        table.put(datasetKey, "e1", RecordMeta(DEV, updatedAt = 100.0))
        table.applyDataset(datasetKey, records = emptyList())
        assertEquals(emptyMap<String, RecordMeta>(), table.dataset(datasetKey))
    }

    // ---- 磁盘编解码（SyncMetaStore 持久化语义）----

    @Test
    fun snapshotEncodesAndDecodesAcrossInstances() {
        val table = MetaTable()
        table.put(datasetKey, "live", RecordMeta(DEV, 100.0))
        table.put(datasetKey, "tomb", RecordMeta(DEV, 200.0, 200.0))
        table.put("twofactor.secrets", "a1", RecordMeta(DEV_B, 300.0, 300.0))

        val bytes = SyncMetaStore.encodeSnapshot(table.snapshot())
        val restored = SyncMetaStore.decodeSnapshot(bytes)

        assertNotNull(restored)
        val restoredTable = MetaTable(restored!!)
        assertEquals(RecordMeta(DEV, 100.0), restoredTable.get(datasetKey, "live"))
        assertEquals(RecordMeta(DEV, 200.0, 200.0), restoredTable.get(datasetKey, "tomb"))
        assertEquals(setOf("tomb"), restoredTable.tombstoneIds(datasetKey))
        assertEquals(RecordMeta(DEV_B, 300.0, 300.0), restoredTable.get("twofactor.secrets", "a1"))
    }

    @Test
    fun decodeSnapshotReturnsNullOnCorruptBytes() {
        assertNull(SyncMetaStore.decodeSnapshot("这不是 JSON".toByteArray(Charsets.UTF_8)))
    }

    // ---- 快照隔离 ----

    @Test
    fun snapshotIsDeepCopied() {
        val table = MetaTable()
        table.put(datasetKey, "e1", RecordMeta(DEV, 100.0))
        val snapshot = table.snapshot()
        table.put(datasetKey, "e1", RecordMeta(DEV, 999.0))
        table.put(datasetKey, "e2", RecordMeta(DEV, 999.0))
        assertEquals(RecordMeta(DEV, 100.0), snapshot.getValue(datasetKey).getValue("e1"))
        assertEquals(1, snapshot.getValue(datasetKey).size)
    }

    private companion object {
        const val DEV = "bbbbbbbb-0000-0000-0000-000000000002"
        const val DEV_B = "aaaaaaaa-0000-0000-0000-000000000001"
    }
}
