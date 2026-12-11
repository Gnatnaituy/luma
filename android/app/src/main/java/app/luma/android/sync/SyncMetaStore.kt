package app.luma.android.sync

import android.content.Context
import app.luma.android.core.json.JsonCodec
import app.luma.android.core.store.FileStore
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * 纯逻辑 meta 表：datasetKey → id → RecordMeta。
 *
 * 无任何 Android 依赖，墓碑生命周期（保留/清理/对齐）全部在这里实现，
 * JVM 单测直接覆盖本类（[SyncMetaStore] 只做 FileStore 持久化包装）。
 */
class MetaTable(initial: Map<String, Map<String, RecordMeta>> = emptyMap()) {

    private val datasets: MutableMap<String, MutableMap<String, RecordMeta>> = initial.toDeepMutable()

    fun get(datasetKey: String, id: String): RecordMeta? = datasets[datasetKey]?.get(id)

    fun dataset(datasetKey: String): Map<String, RecordMeta> = datasets[datasetKey] ?: emptyMap()

    /** 当前墓碑记录 id 全集。 */
    fun tombstoneIds(datasetKey: String): Set<String> =
        datasets[datasetKey]
            ?.entries
            ?.filter { it.value.deletedAt != null }
            ?.map { it.key }
            ?.toSet()
            ?: emptySet()

    fun put(datasetKey: String, id: String, meta: RecordMeta) {
        datasets.getOrPut(datasetKey) { mutableMapOf() }[id] = meta
    }

    fun remove(datasetKey: String, id: String) {
        datasets[datasetKey]?.remove(id)
        if (datasets[datasetKey]?.isEmpty() == true) datasets.remove(datasetKey)
    }

    /**
     * 用合并结果对齐该 dataset 的全部 meta（合并后消失的墓碑/被清理记录
     * 的 meta 一并移除）。缺席 dataset 不应调用本方法。
     */
    fun applyDataset(datasetKey: String, records: List<SyncRecord>) {
        if (records.isEmpty()) {
            datasets.remove(datasetKey)
            return
        }
        val merged = LinkedHashMap<String, RecordMeta>()
        for (record in records) {
            merged[record.id] = RecordMeta(record.deviceId, record.updatedAt, record.deletedAt)
        }
        datasets[datasetKey] = merged
    }

    /**
     * 墓碑保留 30 天后清理（协议 §6）；存活 meta 不受影响。
     * 返回是否有变更。
     */
    fun purgeExpiredTombstones(
        nowSeconds: Double,
        retentionSeconds: Double = SyncProtocol.TOMBSTONE_RETENTION_SECONDS,
    ): Boolean {
        val cutoff = nowSeconds - retentionSeconds
        var changed = false
        val datasetIterator = datasets.entries.iterator()
        while (datasetIterator.hasNext()) {
            val (key, metas) = datasetIterator.next()
            val metaIterator = metas.entries.iterator()
            while (metaIterator.hasNext()) {
                val meta = metaIterator.next().value
                if (meta.deletedAt != null && meta.updatedAt < cutoff) {
                    metaIterator.remove()
                    changed = true
                }
            }
            if (metas.isEmpty()) {
                datasetIterator.remove()
                changed = true
            }
        }
        return changed
    }

    /** 快照（深拷贝），持久化与测试断言用。 */
    fun snapshot(): Map<String, Map<String, RecordMeta>> = datasets.toDeepMutable()

    private companion object {
        private fun Map<String, Map<String, RecordMeta>>.toDeepMutable(): MutableMap<String, MutableMap<String, RecordMeta>> {
            val out = LinkedHashMap<String, MutableMap<String, RecordMeta>>()
            for ((key, metas) in this) {
                out[key] = LinkedHashMap(metas)
            }
            return out
        }
    }
}

/**
 * datasetKey → id → RecordMeta 的持久化（FileStore）与墓碑管理。
 *
 * 逻辑全部委托给 [MetaTable]；每次变更后原子落盘。
 */
class SyncMetaStore(
    context: Context,
) : FileStore<MutableMap<String, MutableMap<String, RecordMeta>>>(context, FILE_NAME) {

    private val lock = Any()
    private val table: MetaTable by lazy { MetaTable(load(mutableMapOf())) }

    override fun encode(value: MutableMap<String, MutableMap<String, RecordMeta>>): ByteArray = encodeSnapshot(value)

    override fun decode(bytes: ByteArray): MutableMap<String, MutableMap<String, RecordMeta>>? = decodeSnapshot(bytes)

    fun get(datasetKey: String, id: String): RecordMeta? = synchronized(lock) { table.get(datasetKey, id) }

    fun dataset(datasetKey: String): Map<String, RecordMeta> = synchronized(lock) { table.dataset(datasetKey) }

    fun tombstoneIds(datasetKey: String): Set<String> = synchronized(lock) { table.tombstoneIds(datasetKey) }

    fun put(datasetKey: String, id: String, meta: RecordMeta) {
        synchronized(lock) {
            table.put(datasetKey, id, meta)
            persist()
        }
    }

    fun remove(datasetKey: String, id: String) {
        synchronized(lock) {
            table.remove(datasetKey, id)
            persist()
        }
    }

    /** 用合并结果对齐该 dataset 的全部 meta；缺席 dataset 不应调用。 */
    fun applyDataset(datasetKey: String, records: List<SyncRecord>) {
        synchronized(lock) {
            table.applyDataset(datasetKey, records)
            persist()
        }
    }

    /** 墓碑保留 30 天后清理（协议 §6）。 */
    fun purgeExpiredTombstones(
        nowSeconds: Double,
        retentionSeconds: Double = SyncProtocol.TOMBSTONE_RETENTION_SECONDS,
    ) {
        synchronized(lock) {
            if (table.purgeExpiredTombstones(nowSeconds, retentionSeconds)) {
                persist()
            }
        }
    }

    private fun persist() {
        @Suppress("UNCHECKED_CAST")
        save(table.snapshot() as MutableMap<String, MutableMap<String, RecordMeta>>)
    }

    companion object {
        private const val FILE_NAME = "sync-meta.json"
        private val SERIALIZER = MapSerializer(
            String.serializer(),
            MapSerializer(String.serializer(), RecordMeta.serializer()),
        )

        /** meta 快照的磁盘字节编解码；独立暴露供 JVM 单测覆盖持久化语义。 */
        internal fun encodeSnapshot(value: Map<String, Map<String, RecordMeta>>): ByteArray =
            JsonCodec.json.encodeToString(SERIALIZER, value).toByteArray(Charsets.UTF_8)

        @Suppress("UNCHECKED_CAST")
        internal fun decodeSnapshot(bytes: ByteArray): MutableMap<String, MutableMap<String, RecordMeta>>? =
            runCatching { JsonCodec.json.decodeFromString(SERIALIZER, bytes.decodeToString()) }.getOrNull()
                as? MutableMap<String, MutableMap<String, RecordMeta>>
    }
}
