package app.luma.android.sync

import app.luma.android.core.json.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 共享 fixtures 一致性测试（协议 §9 / 契约 §3.5）。
 *
 * 读 classpath 下 fixtures/sync 目录的全部 11 个 JSON 用例（由 gradle Sync
 * 任务从 docs/fixtures/sync 单向拷贝进 test resources），
 * 断言 MergeEngine.merge(local, remote, now) 与 merged 语义相等：
 * 逐 dataset、逐 id 对齐；now = remote.syncedAt + 86400，
 * 保证墓碑不被清理影响断言。
 */
class MergeEngineFixturesTest {

    private val fixtureNames = listOf(
        "01-empty-both",
        "02-mac-to-phone-full",
        "03-phone-to-mac-partial",
        "04-conflict-lww",
        "05-tombstone-wins",
        "06-resurrection",
        "07-tie-deviceid",
        "08-absent-secrets-passthrough",
        "09-singleton-preferences",
        "10-clock-skew",
        "11-mixed-delete-unknown-dataset",
    )

    @Test
    fun mergeMatchesAllSharedFixtures() {
        assertEquals("共享 fixtures 必须恰好 11 个", 11, fixtureNames.size)
        val loader = requireNotNull(javaClass.classLoader)
        for (name in fixtureNames) {
            val url = loader.getResource("fixtures/sync/$name.json")
                ?: error("缺少 fixture 资源 fixtures/sync/$name.json（gradle task :app:syncFixtures 是否执行？）")
            val root = JsonCodec.json.parseToJsonElement(url.readBytes().decodeToString()).jsonObject
            val local = envelope(root, "local")
            val remote = envelope(root, "remote")
            val expected = envelope(root, "merged")

            // 与 Swift 端一致：取两端 syncedAt 较新者 + 86400，保证墓碑不被清理影响断言。
            val now = maxOf(local.syncedAt, remote.syncedAt) + 86_400.0
            val merged = MergeEngine.merge(local, remote, now)

            assertEnvelopeEquals(name, merged, expected, local)
        }
    }

    // ---- 协议 §6 的局部语义测试 ----

    @Test
    fun mergeDropsOnlyExpiredTombstones() {
        val now = 100_000_000.0
        val retention = SyncProtocol.TOMBSTONE_RETENTION_SECONDS
        val live = record("a", DEV_A, now - 10.0, deletedAt = null)
        val freshTombstone = record("b", DEV_A, now - retention + 1.0, deletedAt = now - retention + 1.0)
        val expiredTombstone = record("c", DEV_A, now - retention - 1.0, deletedAt = now - retention - 1.0)
        val local = envelope(datasetOf(live, freshTombstone, expiredTombstone))
        val remote = envelope(datasetOf(live, freshTombstone, expiredTombstone))

        val merged = MergeEngine.merge(local, remote, now)

        val records = merged.datasets.getValue("calendar.events").records
        assertEquals(listOf("a", "b"), records.map { it.id })
    }

    @Test
    fun winnerTieBreaksByDeviceIdThenCanonicalJson() {
        val updatedAt = 5000.0
        // deviceId 字典序大者胜。
        val winnerByDevice = MergeEngine.winner(
            l = record("x", DEV_A, updatedAt, deletedAt = null, payload = buildJsonObject { put("k", 1) }),
            r = record("x", DEV_B, updatedAt, deletedAt = null, payload = buildJsonObject { put("k", 9) }),
        )
        assertEquals(DEV_B, winnerByDevice.deviceId)

        // 同设备同刻：规范形 JSON 字典序大者胜（payload {"k":2} > {"k":1}）。
        val winnerByCanonical = MergeEngine.winner(
            l = record("x", DEV_A, updatedAt, deletedAt = null, payload = buildJsonObject { put("k", 1) }),
            r = record("x", DEV_A, updatedAt, deletedAt = null, payload = buildJsonObject { put("k", 2) }),
        )
        assertEquals(2, winnerByCanonical.payload["k"]!!.jsonPrimitiveSafeInt())
    }

    @Test
    fun winnerTieBreakTreatsTombstonePayloadAsEmpty() {
        val updatedAt = 5000.0
        val tombstone = record("x", DEV_A, updatedAt, deletedAt = updatedAt, payload = buildJsonObject { put("ignored", 1) })
        val live = record("x", DEV_A, updatedAt, deletedAt = null, payload = buildJsonObject { put("k", 1) })
        // 规范 payload：墓碑 = "{}"，存活 = {"k":1}；"{}" 字典序更大，墓碑胜。
        assertEquals(tombstone, MergeEngine.winner(live, tombstone))
        assertEquals(tombstone, MergeEngine.winner(tombstone, live))
    }

    @Test
    fun canonicalJsonSortsKeysAndTreatsTombstonePayloadAsEmpty() {
        val live = record("x", DEV_A, 5000.0, deletedAt = null, payload = buildJsonObject { put("b", 1); put("a", 2) })
        val tombstone = record("x", DEV_A, 5000.0, deletedAt = 5000.0, payload = buildJsonObject { put("ignored", 1) })
        assertEquals(
            """{"deletedAt":null,"deviceId":"$DEV_A","id":"x","payload":{"a":2,"b":1},"updatedAt":5000.0}""",
            MergeEngine.canonicalJson(live),
        )
        assertEquals(
            """{"deletedAt":5000.0,"deviceId":"$DEV_A","id":"x","payload":{},"updatedAt":5000.0}""",
            MergeEngine.canonicalJson(tombstone),
        )
    }

    // ---- helpers ----

    private fun envelope(root: JsonObject, key: String): SyncEnvelope =
        JsonCodec.json.decodeFromJsonElement(SyncEnvelope.serializer(), root.getValue(key))

    private fun assertEnvelopeEquals(
        name: String,
        actual: SyncEnvelope,
        expected: SyncEnvelope,
        local: SyncEnvelope,
    ) {
        // 协议 §6：merged 头部保留 local 原样，仅替换 datasets。
        assertEquals("[$name] protocol 保留 local", local.protocol, actual.protocol)
        assertEquals("[$name] deviceId 保留 local", local.deviceId, actual.deviceId)
        assertEquals("[$name] deviceName 保留 local", local.deviceName, actual.deviceName)
        assertEquals("[$name] platform 保留 local", local.platform, actual.platform)
        assertEquals("[$name] appVersion 保留 local", local.appVersion, actual.appVersion)
        assertEquals("[$name] syncedAt 保留 local", local.syncedAt, actual.syncedAt, 0.0)

        // 与 fixtures 的 merged 语义相等：逐 dataset、逐 id 对齐（忽略键序与空白）。
        assertEquals("[$name] dataset keys", expected.datasets.keys, actual.datasets.keys)
        for ((key, expectedDataset) in expected.datasets) {
            val actualDataset = actual.datasets.getValue(key)
            assertEquals("[$name][$key] 记录按 id 字典序排序", expectedDataset.records.map { it.id }, actualDataset.records.map { it.id })
            val expectedById = expectedDataset.records.associateBy { it.id }
            val actualById = actualDataset.records.associateBy { it.id }
            for ((id, expectedRecord) in expectedById) {
                val actualRecord = actualById.getValue(id)
                assertEquals("[$name][$key#$id] deviceId", expectedRecord.deviceId, actualRecord.deviceId)
                assertEquals("[$name][$key#$id] updatedAt", expectedRecord.updatedAt, actualRecord.updatedAt, 0.0)
                assertEquals("[$name][$key#$id] deletedAt", expectedRecord.deletedAt, actualRecord.deletedAt)
                assertEquals("[$name][$key#$id] payload", expectedRecord.payload, actualRecord.payload)
            }
        }
    }

    private fun envelope(dataset: SyncDataset, deviceId: String = DEV_A): SyncEnvelope =
        SyncEnvelope(
            deviceId = deviceId,
            deviceName = "Pixel",
            appVersion = "1.0",
            syncedAt = 100_000_000.0,
            datasets = mapOf("calendar.events" to dataset),
        )

    private fun datasetOf(vararg records: SyncRecord): SyncDataset = SyncDataset(records.toList())

    private fun record(id: String, deviceId: String, updatedAt: Double, deletedAt: Double?): SyncRecord =
        SyncRecord(id, deviceId, updatedAt, deletedAt, JsonObject(emptyMap()))

    private fun record(id: String, deviceId: String, updatedAt: Double, deletedAt: Double?, payload: JsonObject): SyncRecord =
        SyncRecord(id, deviceId, updatedAt, deletedAt, payload)

    private fun kotlinx.serialization.json.JsonElement.jsonPrimitiveSafeInt(): Int =
        (this as kotlinx.serialization.json.JsonPrimitive).content.toInt()

    private companion object {
        const val DEV_A = "aaaaaaaa-0000-0000-0000-000000000001"
        const val DEV_B = "bbbbbbbb-0000-0000-0000-000000000002"
    }
}
