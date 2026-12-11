package app.luma.android.feature.stocks

import android.content.Context
import app.luma.android.core.json.JsonCodec
import app.luma.android.core.store.FileStore
import app.luma.android.sync.RecordMeta
import app.luma.android.sync.SyncableStore
import app.luma.android.sync.SyncRecord
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * `stocks.watchlist` 的纯逻辑表（契约 §3.6；JVM 单测直接覆盖 SyncableStore 语义）。
 *
 * - 记录 id = canonical 代码，payload 仅 providerCode/name/marketName/currency 四字段；
 * - 增/删/改先经 [onPersist] 落盘、再回调 [onMutation] 写戳；
 * - [applyRecords] 为合并结果的存活记录全集：原位更新、追加新增、丢弃缺席。
 */
class StockWatchlistTable(
    initial: List<StockWatchlistEntry> = emptyList(),
    private val onPersist: ((List<StockWatchlistEntry>) -> Unit)? = null,
) : SyncableStore {

    private val entries = initial.toMutableList()

    override val datasetKey: String = DATASET_KEY

    override var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)? = null

    fun entries(): List<StockWatchlistEntry> = entries.toList()

    fun entry(symbol: String): StockWatchlistEntry? = entries.firstOrNull { it.symbol == symbol }

    override fun liveIds(): Set<String> = entries.map { it.symbol }.toSet()

    override fun eligibleForEnvelope(): Boolean = true

    /** 新增插到最前（对齐 Mac `upsert`），已存在则原位替换；返回是否有变更。 */
    fun upsert(entry: StockWatchlistEntry): Boolean {
        val index = entries.indexOfFirst { it.symbol == entry.symbol }
        if (index >= 0) {
            if (entries[index] == entry) return false
            entries[index] = entry
        } else {
            entries.add(0, entry)
        }
        onPersist?.invoke(entries())
        onMutation?.invoke(datasetKey, setOf(entry.symbol), emptySet())
        return true
    }

    fun remove(symbol: String): Boolean {
        val removed = entries.removeAll { it.symbol == symbol }
        if (!removed) return false
        onPersist?.invoke(entries())
        onMutation?.invoke(datasetKey, emptySet(), setOf(symbol))
        return true
    }

    override fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord {
        val payload = if (isTombstone) {
            JsonObject(emptyMap())
        } else {
            entry(id)?.let(::payloadOf) ?: JsonObject(emptyMap())
        }
        return SyncRecord(
            id = id,
            deviceId = meta.deviceId,
            updatedAt = meta.updatedAt,
            deletedAt = meta.deletedAt,
            payload = payload,
        )
    }

    override fun applyRecords(records: List<SyncRecord>) {
        val incoming = LinkedHashMap<String, StockWatchlistEntry>()
        for (record in records) {
            if (record.deletedAt != null) continue
            entryFromRecord(record)?.let { incoming[record.id] = it }
        }
        val oldById = entries.associateBy { it.symbol }
        val changed = incoming.filterValues { oldById[it.symbol] != it }.keys.toSet()
        val removed = oldById.keys - incoming.keys
        if (changed.isEmpty() && removed.isEmpty()) return

        // 保留本地顺序（原位更新），同步新增的按记录顺序追加（对齐 Mac `ensureWatchlist`）。
        val merged = entries.filter { it.symbol in incoming }.map { incoming.getValue(it.symbol) }.toMutableList()
        for ((id, entry) in incoming) {
            if (oldById[id] == null) merged.add(entry)
        }
        entries.clear()
        entries.addAll(merged)
        onPersist?.invoke(entries())
        onMutation?.invoke(datasetKey, changed, removed)
    }

    private fun payloadOf(entry: StockWatchlistEntry): JsonObject = buildJsonObject {
        put("providerCode", entry.providerCode)
        put("name", entry.name)
        put("marketName", entry.marketName)
        put("currency", entry.currency)
    }

    /** payload 缺字段的记录按 Mac `entry(from:)` 语义丢弃（返回 null）。 */
    private fun entryFromRecord(record: SyncRecord): StockWatchlistEntry? {
        val payload = record.payload
        val providerCode = payload["providerCode"]?.jsonPrimitive?.contentOrNull ?: return null
        val name = payload["name"]?.jsonPrimitive?.contentOrNull ?: return null
        val marketName = payload["marketName"]?.jsonPrimitive?.contentOrNull ?: return null
        val currency = payload["currency"]?.jsonPrimitive?.contentOrNull ?: return null
        return StockWatchlistEntry(
            symbol = record.id,
            providerCode = providerCode,
            name = name,
            marketName = marketName,
            currency = currency,
        )
    }

    companion object {
        const val DATASET_KEY = "stocks.watchlist"
    }
}

/**
 * 单例偏好数据集（`stocks.colorTheme` / `stocks.dataSource`，协议 §5）的纯逻辑表。
 * id 固定 "default"，payload 形如 {"value": "..."}；编解码由调用方注入。
 */
class StockPrefTable<T : Any>(
    override val datasetKey: String,
    private val defaultValue: T,
    initial: T? = null,
    private val encodeValue: (T) -> String,
    private val decodeValue: (String) -> T?,
    private val onPersist: ((T) -> Unit)? = null,
) : SyncableStore {

    var value: T = initial ?: defaultValue
        private set

    override var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)? = null

    override fun liveIds(): Set<String> = setOf(SINGLETON_ID)

    override fun eligibleForEnvelope(): Boolean = true

    fun setValue(newValue: T): Boolean {
        if (value == newValue) return false
        value = newValue
        onPersist?.invoke(value)
        onMutation?.invoke(datasetKey, setOf(SINGLETON_ID), emptySet())
        return true
    }

    override fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord {
        val payload = if (isTombstone) {
            JsonObject(emptyMap())
        } else {
            buildJsonObject { put("value", encodeValue(value)) }
        }
        return SyncRecord(
            id = id,
            deviceId = meta.deviceId,
            updatedAt = meta.updatedAt,
            deletedAt = meta.deletedAt,
            payload = payload,
        )
    }

    /** 对齐 Mac 单例应用路径：取首条记录的 value；解不出值则保持不变。 */
    override fun applyRecords(records: List<SyncRecord>) {
        val record = records.firstOrNull() ?: return
        val raw = record.payload["value"]?.jsonPrimitive?.contentOrNull ?: return
        val decoded = decodeValue(raw) ?: return
        setValue(decoded)
    }

    companion object {
        const val SINGLETON_ID = "default"
    }
}

/** 单例偏好文件的 {"value": "..."} 编解码（内部工具，供两个偏好店共享）。 */
internal object StockPrefCodec {

    fun encode(value: String): ByteArray =
        buildJsonObject { put("value", value) }.toString().toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): String? = try {
        (JsonCodec.json.parseToJsonElement(bytes.decodeToString()) as? JsonObject)
            ?.get("value")?.jsonPrimitive?.contentOrNull
    } catch (e: Exception) {
        null
    }
}

/**
 * 自选列表店（`stocks.watchlist`；FileStore 持久化 + SyncableStore 契约实现）。
 *
 * - 落盘 `stock-watchlist.json`：仅 symbol/providerCode/name/marketName/currency 元数据，
 *   行情快照/缓存一律不进本文件、不进同步（协议 §5）；
 * - 公开构造 `(context)` 供整合代理接线进 AppGraph/SyncCoordinator。
 */
class StockStore(context: Context) :
    FileStore<List<StockWatchlistEntry>>(context, FILE_NAME),
    SyncableStore {

    private val table = StockWatchlistTable(
        initial = load(emptyList()),
        onPersist = { entries -> save(entries) },
    )

    /** UI 观察钩子：watchlist 任一变更（本地增删改或同步应用）后回调最新列表。 */
    var onWatchlistChange: ((List<StockWatchlistEntry>) -> Unit)? = null

    fun entries(): List<StockWatchlistEntry> = table.entries()

    fun entry(symbol: String): StockWatchlistEntry? = table.entry(symbol)

    fun upsert(entry: StockWatchlistEntry): Boolean {
        val changed = table.upsert(entry)
        if (changed) onWatchlistChange?.invoke(entries())
        return changed
    }

    fun remove(symbol: String): Boolean {
        val removed = table.remove(symbol)
        if (removed) onWatchlistChange?.invoke(entries())
        return removed
    }

    override val datasetKey: String get() = StockWatchlistTable.DATASET_KEY

    override var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)?
        get() = table.onMutation
        set(value) { table.onMutation = value }

    override fun liveIds(): Set<String> = table.liveIds()

    override fun eligibleForEnvelope(): Boolean = true

    override fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord =
        table.buildRecord(id, meta, isTombstone)

    override fun applyRecords(records: List<SyncRecord>) {
        table.applyRecords(records)
        onWatchlistChange?.invoke(entries())
    }

    override fun encode(value: List<StockWatchlistEntry>): ByteArray = encodeSnapshot(value)

    override fun decode(bytes: ByteArray): List<StockWatchlistEntry>? = decodeSnapshot(bytes)

    companion object {
        const val FILE_NAME = "stock-watchlist.json"
        private val entryListSerializer = ListSerializer(StockWatchlistEntry.serializer())

        /** 磁盘字节编解码（独立暴露供 JVM 单测覆盖持久化语义）。 */
        internal fun encodeSnapshot(value: List<StockWatchlistEntry>): ByteArray =
            JsonCodec.json.encodeToString(entryListSerializer, value).toByteArray(Charsets.UTF_8)

        internal fun decodeSnapshot(bytes: ByteArray): List<StockWatchlistEntry>? = try {
            JsonCodec.json.decodeFromString(entryListSerializer, bytes.decodeToString())
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * 涨跌配色偏好店（`stocks.colorTheme`，单例 id="default"）。
 * 公开构造 `(context)` 供整合代理接线。
 */
class StockColorThemeStore(context: Context) :
    FileStore<StockColorTheme>(context, FILE_NAME),
    SyncableStore {

    private val table = StockPrefTable(
        datasetKey = DATASET_KEY,
        defaultValue = StockColorTheme.DEFAULT,
        initial = load(StockColorTheme.DEFAULT),
        encodeValue = { it.raw },
        decodeValue = { StockColorTheme.fromRaw(it) },
        onPersist = { theme -> save(theme) },
    )

    /** UI 观察钩子：配色被本地设置或同步应用改变后回调。 */
    var onValueChange: ((StockColorTheme) -> Unit)? = null

    val value: StockColorTheme get() = table.value

    fun setValue(theme: StockColorTheme): Boolean {
        val changed = table.setValue(theme)
        if (changed) onValueChange?.invoke(value)
        return changed
    }

    override val datasetKey: String get() = DATASET_KEY

    override var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)?
        get() = table.onMutation
        set(value) { table.onMutation = value }

    override fun liveIds(): Set<String> = table.liveIds()

    override fun eligibleForEnvelope(): Boolean = true

    override fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord =
        table.buildRecord(id, meta, isTombstone)

    override fun applyRecords(records: List<SyncRecord>) {
        val before = value
        table.applyRecords(records)
        if (value != before) onValueChange?.invoke(value)
    }

    override fun encode(value: StockColorTheme): ByteArray = StockPrefCodec.encode(value.raw)

    override fun decode(bytes: ByteArray): StockColorTheme? =
        StockPrefCodec.decode(bytes)?.let { StockColorTheme.fromRaw(it) }

    companion object {
        const val FILE_NAME = "stock-color-theme.json"
        const val DATASET_KEY = "stocks.colorTheme"

        /** 磁盘字节编解码（独立暴露供 JVM 单测覆盖持久化语义）。 */
        internal fun encodeSnapshot(value: StockColorTheme): ByteArray = StockPrefCodec.encode(value.raw)

        internal fun decodeSnapshot(bytes: ByteArray): StockColorTheme? =
            StockPrefCodec.decode(bytes)?.let { StockColorTheme.fromRaw(it) }
    }
}

/**
 * 行情数据源偏好店（`stocks.dataSource`，单例 id="default"）。
 * 公开构造 `(context)` 供整合代理接线。
 */
class StockDataSourceStore(context: Context) :
    FileStore<StockDataSource>(context, FILE_NAME),
    SyncableStore {

    private val table = StockPrefTable(
        datasetKey = DATASET_KEY,
        defaultValue = StockDataSource.DEFAULT,
        initial = load(StockDataSource.DEFAULT),
        encodeValue = { it.raw },
        decodeValue = { StockDataSource.fromRaw(it) },
        onPersist = { source -> save(source) },
    )

    /** UI 观察钩子：数据源被本地设置或同步应用改变后回调。 */
    var onValueChange: ((StockDataSource) -> Unit)? = null

    val value: StockDataSource get() = table.value

    fun setValue(source: StockDataSource): Boolean {
        val changed = table.setValue(source)
        if (changed) onValueChange?.invoke(value)
        return changed
    }

    override val datasetKey: String get() = DATASET_KEY

    override var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)?
        get() = table.onMutation
        set(value) { table.onMutation = value }

    override fun liveIds(): Set<String> = table.liveIds()

    override fun eligibleForEnvelope(): Boolean = true

    override fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord =
        table.buildRecord(id, meta, isTombstone)

    override fun applyRecords(records: List<SyncRecord>) {
        val before = value
        table.applyRecords(records)
        if (value != before) onValueChange?.invoke(value)
    }

    override fun encode(value: StockDataSource): ByteArray = StockPrefCodec.encode(value.raw)

    override fun decode(bytes: ByteArray): StockDataSource? =
        StockPrefCodec.decode(bytes)?.let { StockDataSource.fromRaw(it) }

    companion object {
        const val FILE_NAME = "stock-data-source.json"
        const val DATASET_KEY = "stocks.dataSource"

        /** 磁盘字节编解码（独立暴露供 JVM 单测覆盖持久化语义）。 */
        internal fun encodeSnapshot(value: StockDataSource): ByteArray = StockPrefCodec.encode(value.raw)

        internal fun decodeSnapshot(bytes: ByteArray): StockDataSource? =
            StockPrefCodec.decode(bytes)?.let { StockDataSource.fromRaw(it) }
    }
}
