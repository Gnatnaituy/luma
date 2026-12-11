package app.luma.android.feature.stocks

import app.luma.android.sync.RecordMeta
import app.luma.android.sync.SyncRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * stocks.watchlist / stocks.colorTheme / stocks.dataSource 三个数据集的
 * CRUD、onMutation 写戳义务与 SyncableStore round-trip 字段断言。
 * 逻辑落在纯表（无 Android 依赖），磁盘编解码走各 Store 的 snapshot 内部函数。
 */
class StockStoreTest {

    private companion object {
        const val DEVICE = "bbbbbbbb-0000-0000-0000-000000000002"
        const val DEVICE_B = "aaaaaaaa-0000-0000-0000-000000000001"

        fun entry(symbol: String, name: String = "股票$symbol", market: String = "上海"): StockWatchlistEntry =
            StockWatchlistEntry(
                symbol = symbol,
                providerCode = "p_$symbol",
                name = name,
                marketName = market,
                currency = "CNY",
            )
    }

    private fun recordOf(
        symbol: String,
        providerCode: String,
        name: String,
        marketName: String,
        currency: String,
        deviceId: String = DEVICE_B,
        updatedAt: Double = 100.0,
    ): SyncRecord = SyncRecord(
        id = symbol,
        deviceId = deviceId,
        updatedAt = updatedAt,
        deletedAt = null,
        payload = buildJsonObject {
            put("providerCode", providerCode)
            put("name", name)
            put("marketName", marketName)
            put("currency", currency)
        },
    )

    // ---- watchlist CRUD ----

    @Test
    fun upsertInsertsNewEntriesAtFrontAndStampsChanged() {
        val table = StockWatchlistTable()
        val mutations = mutableListOf<Triple<String, Set<String>, Set<String>>>()
        table.onMutation = { key, changed, removed -> mutations += Triple(key, changed, removed) }

        assertTrue(table.upsert(entry("600519.SS")))
        assertTrue(table.upsert(entry("00700.HK", market = "香港")))
        assertEquals(listOf("00700.HK", "600519.SS"), table.entries().map { it.symbol })
        assertEquals(
            listOf(
                Triple("stocks.watchlist", setOf("600519.SS"), emptySet<String>()),
                Triple("stocks.watchlist", setOf("00700.HK"), emptySet<String>()),
            ),
            mutations,
        )
        assertEquals(setOf("600519.SS", "00700.HK"), table.liveIds())
    }

    @Test
    fun upsertSameEntryIsNoOpWithoutMutation() {
        val table = StockWatchlistTable(initial = listOf(entry("600519.SS")))
        var fired = false
        table.onMutation = { _, _, _ -> fired = true }
        assertFalse(table.upsert(entry("600519.SS")))
        assertFalse(fired)
    }

    @Test
    fun upsertExistingEntryReplacesInPlace() {
        val table = StockWatchlistTable(initial = listOf(entry("600519.SS"), entry("00700.HK", market = "香港")))
        assertTrue(table.upsert(entry("600519.SS", name = "贵州茅台")))
        assertEquals(listOf("600519.SS", "00700.HK"), table.entries().map { it.symbol })
        assertEquals("贵州茅台", table.entry("600519.SS")!!.name)
    }

    @Test
    fun removeDeletesAndStampsRemoved() {
        val table = StockWatchlistTable(initial = listOf(entry("600519.SS"), entry("00700.HK", market = "香港")))
        val removedIds = mutableSetOf<String>()
        table.onMutation = { _, _, removed -> removedIds += removed }

        assertFalse(table.remove("000001.SZ"))
        assertTrue(table.remove("600519.SS"))
        assertEquals(listOf("00700.HK"), table.entries().map { it.symbol })
        assertEquals(setOf("600519.SS"), removedIds)
        assertEquals(setOf("00700.HK"), table.liveIds())
    }

    @Test
    fun onPersistRunsBeforeMutationCallback() {
        val order = mutableListOf<String>()
        val table = StockWatchlistTable(onPersist = { order += "persist" })
        table.onMutation = { _, _, _ -> order += "mutation" }
        table.upsert(entry("600519.SS"))
        assertEquals(listOf("persist", "mutation"), order)
    }

    // ---- watchlist buildRecord 字段断言 ----

    @Test
    fun buildRecordCarriesExactlyFourPayloadFields() {
        val table = StockWatchlistTable(initial = listOf(StockWatchlistEntry("00700.HK", "hk00700", "腾讯控股", "香港", "HKD")))
        val meta = RecordMeta(deviceId = DEVICE, updatedAt = 1500.0)
        val record = table.buildRecord("00700.HK", meta, isTombstone = false)

        assertEquals("00700.HK", record.id)
        assertEquals(DEVICE, record.deviceId)
        assertEquals(1500.0, record.updatedAt, 0.0)
        assertNull(record.deletedAt)
        assertEquals(setOf("providerCode", "name", "marketName", "currency"), record.payload.keys)
        assertEquals("hk00700", record.payload.getValue("providerCode").jsonPrimitive.content)
        assertEquals("腾讯控股", record.payload.getValue("name").jsonPrimitive.content)
        assertEquals("香港", record.payload.getValue("marketName").jsonPrimitive.content)
        assertEquals("HKD", record.payload.getValue("currency").jsonPrimitive.content)
    }

    @Test
    fun buildTombstoneRecordHasEmptyPayloadAndDeletedAt() {
        val table = StockWatchlistTable(initial = listOf(entry("600519.SS")))
        val meta = RecordMeta(deviceId = DEVICE, updatedAt = 1600.0, deletedAt = 1600.0)
        val record = table.buildRecord("600519.SS", meta, isTombstone = true)
        assertEquals(1600.0, record.deletedAt!!, 0.0)
        assertEquals(JsonObject(emptyMap()), record.payload)
    }

    // ---- watchlist applyRecords（合并结果应用）----

    @Test
    fun applyRecordsUpdatesReplacesAndDropsInOnePass() {
        val table = StockWatchlistTable(
            initial = listOf(
                entry("600519.SS", name = "旧名"),
                entry("000001.SZ", name = "平安银行"),
                entry("002594.SZ", name = "比亚迪"),
            ),
        )
        val mutations = mutableListOf<Triple<String, Set<String>, Set<String>>>()
        table.onMutation = { key, changed, removed -> mutations += Triple(key, changed, removed) }

        table.applyRecords(
            listOf(
                recordOf("600519.SS", "sh600519", "贵州茅台", "上海", "CNY"),
                recordOf("002594.SZ", "sz002594", "比亚迪", "深圳", "CNY"),
                recordOf("00700.HK", "hk00700", "腾讯控股", "香港", "HKD"),
            ),
        )

        // 本地顺序保留 + 新增追加到尾部。
        assertEquals(listOf("600519.SS", "002594.SZ", "00700.HK"), table.entries().map { it.symbol })
        assertEquals("贵州茅台", table.entry("600519.SS")!!.name)
        // 本地三行中：600519 字段变化、002594 字段变化、000001 被对端删除、00700 为新增。
        assertEquals(
            listOf(Triple("stocks.watchlist", setOf("600519.SS", "002594.SZ", "00700.HK"), setOf("000001.SZ"))),
            mutations,
        )
    }

    @Test
    fun applyRecordsWithIdenticalSetIsNoOp() {
        val initial = listOf(
            StockWatchlistEntry("600519.SS", "sh600519", "贵州茅台", "上海", "CNY"),
        )
        val table = StockWatchlistTable(initial)
        var fired = false
        table.onMutation = { _, _, _ -> fired = true }
        table.applyRecords(listOf(recordOf("600519.SS", "sh600519", "贵州茅台", "上海", "CNY")))
        assertFalse(fired)
        assertEquals(initial, table.entries())
    }

    @Test
    fun applyRecordsDropsEntriesWithMalformedPayload() {
        val table = StockWatchlistTable(initial = listOf(entry("600519.SS")))
        val malformed = SyncRecord(
            id = "600519.SS",
            deviceId = DEVICE_B,
            updatedAt = 200.0,
            deletedAt = null,
            payload = buildJsonObject {
                put("providerCode", "sh600519")
                put("marketName", "上海")
                put("currency", "CNY")
                // 缺 name
            },
        )
        table.applyRecords(listOf(malformed))
        assertTrue(table.entries().isEmpty())
        assertTrue(table.liveIds().isEmpty())
    }

    @Test
    fun applyRecordsIgnoresTombstoneRecords() {
        val table = StockWatchlistTable(initial = listOf(entry("600519.SS")))
        val tombstone = SyncRecord(
            id = "600519.SS",
            deviceId = DEVICE_B,
            updatedAt = 200.0,
            deletedAt = 200.0,
            payload = JsonObject(emptyMap()),
        )
        // 墓碑由协调器过滤；表内兜底同样忽略（不因墓碑误删本地数据）。
        table.applyRecords(listOf(recordOf("600519.SS", "sh600519", "贵州茅台", "上海", "CNY"), tombstone))
        assertEquals(listOf("600519.SS"), table.entries().map { it.symbol })
    }

    @Test
    fun eligibleForEnvelopeIsAlwaysTrue() {
        assertTrue(StockWatchlistTable().eligibleForEnvelope())
    }

    // ---- SyncableStore round-trip：本地表 → 记录 → 新表 ----

    @Test
    fun watchlistRoundTripPreservesFieldsAcrossInstances() {
        val source = StockWatchlistTable(
            initial = listOf(
                StockWatchlistEntry("600519.SS", "sh600519", "贵州茅台", "上海", "CNY"),
                StockWatchlistEntry("00700.HK", "hk00700", "腾讯控股", "香港", "HKD"),
                StockWatchlistEntry("AAPL", "usAAPL", "Apple Inc.", "美国", "USD"),
            ),
        )
        val records = source.liveIds().sorted().map { id ->
            source.buildRecord(id, RecordMeta(deviceId = DEVICE, updatedAt = 900.0), isTombstone = false)
        }

        val target = StockWatchlistTable(initial = listOf(entry("000001.SZ")))
        target.applyRecords(records)

        assertEquals(source.entries().sortedBy { it.symbol }, target.entries().sortedBy { it.symbol })
        assertEquals(3, target.entries().size)
        val aapl = target.entry("AAPL")!!
        assertEquals("usAAPL", aapl.providerCode)
        assertEquals("Apple Inc.", aapl.name)
        assertEquals("美国", aapl.marketName)
        assertEquals("USD", aapl.currency)
    }

    // ---- watchlist 磁盘编解码（stock-watchlist.json 语义）----

    @Test
    fun watchlistSnapshotEncodesAndDecodesRoundTrip() {
        val entries = listOf(
            StockWatchlistEntry("600519.SS", "sh600519", "贵州茅台", "上海", "CNY"),
            StockWatchlistEntry("00700.HK", "hk00700", "腾讯控股", "香港", "HKD"),
        )
        val bytes = StockStore.encodeSnapshot(entries)
        val restored = StockStore.decodeSnapshot(bytes)
        assertEquals(entries, restored)
    }

    @Test
    fun watchlistSnapshotDecodeReturnsNullOnCorruptBytes() {
        assertNull(StockStore.decodeSnapshot("not json".toByteArray(Charsets.UTF_8)))
        assertNull(StockStore.decodeSnapshot("{\"oops\":1".toByteArray(Charsets.UTF_8)))
    }

    // ---- 单例偏好表（colorTheme / dataSource 语义一致）----

    private fun colorThemeTable(initial: StockColorTheme? = null): StockPrefTable<StockColorTheme> =
        StockPrefTable(
            datasetKey = "stocks.colorTheme",
            defaultValue = StockColorTheme.DEFAULT,
            initial = initial,
            encodeValue = { it.raw },
            decodeValue = { StockColorTheme.fromRaw(it) },
        )

    private fun dataSourceTable(initial: StockDataSource? = null): StockPrefTable<StockDataSource> =
        StockPrefTable(
            datasetKey = "stocks.dataSource",
            defaultValue = StockDataSource.DEFAULT,
            initial = initial,
            encodeValue = { it.raw },
            decodeValue = { StockDataSource.fromRaw(it) },
        )

    @Test
    fun prefTableSetValueStampsSingletonMutation() {
        val themeTable = colorThemeTable()
        val themeMutations = mutableListOf<Pair<String, Set<String>>>()
        themeTable.onMutation = { key, changed, _ -> themeMutations += key to changed }
        assertTrue(themeTable.setValue(StockColorTheme.RED_UP_GREEN_DOWN))
        assertEquals(listOf("stocks.colorTheme" to setOf("default")), themeMutations)
        assertEquals(setOf("default"), themeTable.liveIds())
        assertTrue(themeTable.eligibleForEnvelope())

        val sourceTable = dataSourceTable()
        val sourceMutations = mutableListOf<Pair<String, Set<String>>>()
        sourceTable.onMutation = { key, changed, _ -> sourceMutations += key to changed }
        assertTrue(sourceTable.setValue(StockDataSource.TENCENT))
        assertEquals(listOf("stocks.dataSource" to setOf("default")), sourceMutations)
        assertEquals(setOf("default"), sourceTable.liveIds())
    }

    @Test
    fun prefTableSameValueIsNoOp() {
        val table = colorThemeTable(initial = StockColorTheme.GREEN_UP_RED_DOWN)
        var fired = false
        table.onMutation = { _, _, _ -> fired = true }
        assertFalse(table.setValue(StockColorTheme.GREEN_UP_RED_DOWN))
        assertFalse(fired)
    }

    @Test
    fun prefBuildRecordWrapsRawValue() {
        val themeTable = colorThemeTable(initial = StockColorTheme.RED_UP_GREEN_DOWN)
        val themeRecord = themeTable.buildRecord("default", RecordMeta(DEVICE, 100.0), isTombstone = false)
        assertEquals("default", themeRecord.id)
        assertEquals(DEVICE, themeRecord.deviceId)
        assertEquals(100.0, themeRecord.updatedAt, 0.0)
        assertEquals(setOf("value"), themeRecord.payload.keys)
        assertEquals("redUpGreenDown", themeRecord.payload.getValue("value").jsonPrimitive.content)

        val sourceTable = dataSourceTable(initial = StockDataSource.EAST_MONEY)
        val sourceRecord = sourceTable.buildRecord("default", RecordMeta(DEVICE, 100.0), isTombstone = false)
        assertEquals("eastMoney", sourceRecord.payload.getValue("value").jsonPrimitive.content)
    }

    @Test
    fun prefApplyRecordsAdoptsRemoteValue() {
        val table = colorThemeTable(initial = StockColorTheme.GREEN_UP_RED_DOWN)
        val remote = SyncRecord(
            id = "default",
            deviceId = DEVICE_B,
            updatedAt = 200.0,
            deletedAt = null,
            payload = buildJsonObject { put("value", "redUpGreenDown") },
        )
        table.applyRecords(listOf(remote))
        assertEquals(StockColorTheme.RED_UP_GREEN_DOWN, table.value)
    }

    @Test
    fun prefApplyRecordsIgnoresInvalidRemoteValue() {
        val table = dataSourceTable(initial = StockDataSource.AUTOMATIC)
        val invalid = SyncRecord(
            id = "default",
            deviceId = DEVICE_B,
            updatedAt = 200.0,
            deletedAt = null,
            payload = buildJsonObject { put("value", "no-such-provider") },
        )
        table.applyRecords(listOf(invalid))
        assertEquals(StockDataSource.AUTOMATIC, table.value)
    }

    @Test
    fun prefApplyRecordsWithEmptyListKeepsValue() {
        val table = colorThemeTable(initial = StockColorTheme.GREEN_UP_RED_DOWN)
        table.applyRecords(emptyList())
        assertEquals(StockColorTheme.GREEN_UP_RED_DOWN, table.value)
    }

    // ---- 单例偏好磁盘编解码（{"value": "..."} 语义）----

    @Test
    fun colorThemeSnapshotRoundTrip() {
        for (theme in StockColorTheme.entries) {
            assertEquals(theme, StockColorThemeStore.decodeSnapshot(StockColorThemeStore.encodeSnapshot(theme)))
        }
        assertNull(StockColorThemeStore.decodeSnapshot(StockPrefCodec.encode("bogus")))
        assertNull(StockColorThemeStore.decodeSnapshot("garbage".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun dataSourceSnapshotRoundTrip() {
        for (source in StockDataSource.entries) {
            assertEquals(source, StockDataSourceStore.decodeSnapshot(StockDataSourceStore.encodeSnapshot(source)))
        }
        assertNull(StockDataSourceStore.decodeSnapshot(StockPrefCodec.encode("bogus")))
        assertNull(StockDataSourceStore.decodeSnapshot("garbage".toByteArray(Charsets.UTF_8)))
    }
}
