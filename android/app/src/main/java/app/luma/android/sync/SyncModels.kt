package app.luma.android.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** 同步协议 v1 常量（docs/sync-protocol.md）。 */
object SyncProtocol {
    const val VERSION = 1

    /** 加密信封 AAD = 请求路径字节串（协议 §3）。 */
    const val AAD_SYNC = "/v1/sync"
    const val PATH_PAIR = "/v1/pair"
    const val PATH_SYNC = "/v1/sync"

    /** Authorization: Luma <base64url token>。 */
    const val AUTH_SCHEME = "Luma"

    /** 墓碑保留 30 天（协议 §6）。 */
    const val TOMBSTONE_RETENTION_SECONDS: Double = 30.0 * 24.0 * 60.0 * 60.0

    /** 两步验证密钥数据集：受本地「同步两步验证密钥」开关控制（协议 §5）。 */
    const val TWOFACTOR_SECRETS_DATASET = "twofactor.secrets"
}

/**
 * 同步记录（契约 §3.5 / 协议 §4）。
 *
 * - 时间戳均为 epoch 秒、Double、毫秒精度；
 * - payload 用 [JsonObject] 保留未知字段（协议 §4 前向兼容）；
 * - 墓碑记录 deletedAt != null 且 payload 为空对象。
 */
@Serializable
data class SyncRecord(
    val id: String,
    val deviceId: String,
    val updatedAt: Double,
    val deletedAt: Double? = null,
    val payload: JsonObject,
)

/** 数据集：同一 datasetKey 下的记录集合。 */
@Serializable
data class SyncDataset(val records: List<SyncRecord>)

/**
 * 同步信封（协议 §4）。datasets 中缺失的 datasetKey 表示
 * 「本端对该数据集无话可说」，不做任何删除推断。
 */
@Serializable
data class SyncEnvelope(
    val protocol: Int = SyncProtocol.VERSION,
    val deviceId: String,
    val deviceName: String,
    val platform: String = "android",
    val appVersion: String,
    val syncedAt: Double,
    /** 本端传输服务端口（docs/transfer-protocol.md §1）；未监听时为 null。
     *  Mac 端按「未知字段忽略」解码，不参与合并（仅头部字段）。 */
    val transferPort: Int? = null,
    val datasets: Map<String, SyncDataset> = emptyMap(),
)
