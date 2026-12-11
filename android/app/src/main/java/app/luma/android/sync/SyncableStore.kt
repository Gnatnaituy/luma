package app.luma.android.sync

import kotlinx.serialization.Serializable

/**
 * 功能店同步契约（契约 §3.6）。
 *
 * 四个功能模块（calendar/weather/stocks/twofactor）各自的 Store 实现本接口；
 * 骨架层不得修改此公开 API。
 */
interface SyncableStore {

    /** 本店对应的 datasetKey（协议 §5 数据集表）。 */
    val datasetKey: String

    /** 当前存活记录 id 全集。 */
    fun liveIds(): Set<String>

    /**
     * 由本地数据构造一条记录（meta 由协调器提供；墓碑时 payload 给空对象）。
     */
    fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord

    /**
     * 应用合并结果中的存活记录全集（内部做增删改并持久化；墓碑不传入）。
     */
    fun applyRecords(records: List<SyncRecord>)

    /** 是否随信封发送（两步验证密钥店返回开关状态，其余恒 true）。 */
    fun eligibleForEnvelope(): Boolean

    /**
     * 写戳义务：功能店的每个增/删/改方法在持久化后必须回调。
     * [SyncCoordinator] 启动时给所有店注入该回调。
     */
    var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)?
}

/** 记录同步元数据；墓碑以 deletedAt != null 表示。 */
@Serializable
data class RecordMeta(
    val deviceId: String,
    val updatedAt: Double,
    val deletedAt: Double? = null,
)
