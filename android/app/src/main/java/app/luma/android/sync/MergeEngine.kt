package app.luma.android.sync

import app.luma.android.core.json.JsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 纯函数合并（协议 §6 规范性算法）。
 *
 * - merged 头部保留 local 原样，仅替换 datasets；
 * - dataset 只在一端存在 → 原样透传；
 * - 两端都存在 → 逐 id 取并集，按 winner 决胜：
 *   1. updatedAt 大者胜；2. 相等 → deviceId 字典序大者胜；
 *   3. 再相等 → 规范形 JSON（紧凑、对象键按码点排序、无空白；墓碑视为 payload={}）
 *      字典序大者胜；
 * - 合并后丢弃 updatedAt < nowSeconds - 30 天 的墓碑；
 * - 每个合并数据集的记录按 id 字典序排序。
 *
 * 该实现由 docs/fixtures/sync 的 11 个共享 fixtures 验证，
 * 与 Swift 端实现语义一致。
 */
object MergeEngine {

    fun merge(local: SyncEnvelope, remote: SyncEnvelope, nowSeconds: Double): SyncEnvelope {
        val mergedDatasets = LinkedHashMap<String, SyncDataset>()
        val keys = LinkedHashSet<String>()
        keys.addAll(local.datasets.keys)
        keys.addAll(remote.datasets.keys)
        for (key in keys) {
            val l = local.datasets[key]
            val r = remote.datasets[key]
            val merged = when {
                l == null -> requireNotNull(r) { "union key $key missing on both sides" }
                r == null -> l
                else -> mergeDataset(l, r)
            }
            mergedDatasets[key] = dropExpiredTombstones(merged, nowSeconds)
        }
        // 协议 §6：仅 datasets 参与合并，头部字段保留 local 原样。
        return local.copy(datasets = mergedDatasets)
    }

    /** 两端同在的 dataset：逐 id 并集 + winner 决胜 + 按 id 字典序排序。 */
    internal fun mergeDataset(local: SyncDataset, remote: SyncDataset): SyncDataset {
        val localById = HashMap<String, SyncRecord>()
        local.records.forEach { localById[it.id] = it }
        val remoteById = HashMap<String, SyncRecord>()
        remote.records.forEach { remoteById[it.id] = it }
        val ids = (localById.keys + remoteById.keys).toSortedSet()
        return SyncDataset(ids.map { id -> winner(localById[id], remoteById[id], id) })
    }

    private fun winner(l: SyncRecord?, r: SyncRecord?, id: String): SyncRecord = when {
        l == null -> requireNotNull(r) { "record $id missing on both sides" }
        r == null -> l
        else -> winner(l, r)
    }

    /** 完全确定的决胜规则，与输入顺序无关（协议 §6）。 */
    internal fun winner(l: SyncRecord, r: SyncRecord): SyncRecord {
        if (l.updatedAt != r.updatedAt) return if (l.updatedAt > r.updatedAt) l else r
        if (l.deviceId != r.deviceId) return if (l.deviceId > r.deviceId) l else r
        return if (canonicalPayload(l) >= canonicalPayload(r)) l else r
    }

    /** 平局裁决只比较 payload；墓碑视为 payload={}（协议 §6）。 */
    private fun canonicalPayload(record: SyncRecord): String =
        if (record.deletedAt == null) {
            JsonCodec.json.encodeToString(JsonElement.serializer(), canonicalize(record.payload))
        } else {
            "{}"
        }

    /** 合并后丢弃超过保留期的墓碑；存活记录与其余墓碑不受影响。 */
    internal fun dropExpiredTombstones(dataset: SyncDataset, nowSeconds: Double): SyncDataset {
        val cutoff = nowSeconds - SyncProtocol.TOMBSTONE_RETENTION_SECONDS
        val kept = dataset.records.filter { it.deletedAt == null || it.updatedAt >= cutoff }
        return if (kept.size == dataset.records.size) dataset else SyncDataset(kept)
    }

    /**
     * 规范形 JSON：紧凑、无空白、对象键按码点排序；墓碑视为 payload={}。
     */
    internal fun canonicalJson(record: SyncRecord): String {
        val payload = if (record.deletedAt == null) record.payload else JsonObject(emptyMap())
        val entries = LinkedHashMap<String, JsonElement>()
        entries["deletedAt"] = record.deletedAt?.let { JsonPrimitive(it) } ?: JsonNull
        entries["deviceId"] = JsonPrimitive(record.deviceId)
        entries["id"] = JsonPrimitive(record.id)
        entries["payload"] = canonicalize(payload)
        entries["updatedAt"] = JsonPrimitive(record.updatedAt)
        return JsonCodec.json.encodeToString(JsonElement.serializer(), JsonObject(entries))
    }

    /** 递归地给所有对象键按码点排序（JsonPrimitive 原样保留字面量）。 */
    private fun canonicalize(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> {
            val sorted = LinkedHashMap<String, JsonElement>()
            value.keys.sorted().forEach { key -> sorted[key] = canonicalize(value.getValue(key)) }
            JsonObject(sorted)
        }
        is JsonArray -> JsonArray(value.map { canonicalize(it) })
        else -> value
    }
}
