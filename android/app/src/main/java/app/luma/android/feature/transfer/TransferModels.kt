package app.luma.android.feature.transfer

import app.luma.android.sync.AeadEnvelope
import app.luma.android.sync.Pairing
import app.luma.android.sync.SyncSettingsStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

// MARK: - 协议常量（docs/transfer-protocol.md）

/**
 * 传输协议 v1 常量与语义（与 Mac 端 `TransferLimits`/`TransferJSON` 一一对应）。
 *
 * - 单文件上限 4 GiB、分块 1 MiB、文件名净化上限 180、残留会话 24h 清理；
 * - `sha256` 为内容十六进制小写；`text` 的 size 为 UTF-8 字节数。
 */
object TransferProtocol {
    const val VERSION = 1

    /** 路由（挂在与同步同构的 `/v1/transfer` 前缀下，协议 §3）。 */
    const val ROUTE_ANNOUNCE = "/v1/transfer/announce"
    const val ROUTE_CHUNK = "/v1/transfer/chunk"
    const val ROUTE_FINISH = "/v1/transfer/finish"

    /** 单文件上限（协议 §3）。 */
    const val MAXIMUM_BYTES: Double = 4.0 * 1024 * 1024 * 1024

    /** 分块上限（协议 §3）。 */
    const val CHUNK_BYTES: Int = 1024 * 1024

    /** 净化后文件名长度上限（协议 §4）。 */
    const val MAXIMUM_NAME_LENGTH = 180

    /** 会话临时文件前缀（`.tmp-<id>`，协议 §3/§5）。 */
    const val TEMPORARY_PREFIX = ".tmp-"

    /** 残留 `.tmp-*` 保留时长：24 小时（协议 §5）。 */
    const val TEMPORARY_RETENTION_MILLIS: Long = 24L * 3600 * 1000

    /** kind 取值（协议 §3）。 */
    const val KIND_FILE = "file"
    const val KIND_TEXT = "text"

    /** FileProvider authority（对应 feature/transfer/MANIFEST_ADDITIONS.md）。 */
    const val FILE_PROVIDER_AUTHORITY = "app.luma.android.transfer.files"

    /** 记录中的对端标识：Android 端的对端恒为已配对的 Mac（记录仅本地展示用）。 */
    const val PEER_MAC = "Mac"

    /** 请求行里的 UUID 规范形（与 Mac 端 `UUID(uuidString:)` 的接受范围对齐）。 */
    val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
}

// MARK: - 模型

/**
 * announce 的明文体（协议 §3），字段名与 Mac 端 `TransferMetadata` 完全一致。
 *
 * `size` 为 Double（与 Mac 端一致，协议允许小数）；4 GiB 上限由 [TransferProtocol.MAXIMUM_BYTES] 约束。
 */
@Serializable
data class TransferMetadata(
    val id: String,
    val kind: String,
    val name: String,
    val size: Double,
    val mime: String,
    val sha256: String,
) {
    /** UUID 小写、kind 合法（announce 校验，协议 §3）。 */
    val isWellFormed: Boolean
        get() = TransferProtocol.UUID_PATTERN.matches(id) &&
            (kind == TransferProtocol.KIND_FILE || kind == TransferProtocol.KIND_TEXT)

    /** 字节数（取整）。 */
    val byteSize: Long get() = size.toLong()
}

/** 双端各自的传输记录（协议 §4，仅 UI 展示用、不同步）。 */
@Serializable
data class TransferRecord(
    val id: String,
    /** sent / received。 */
    val direction: String,
    /** file / text。 */
    val kind: String,
    val name: String,
    val size: Double,
    /** epoch 秒。 */
    val at: Double,
    /** 本端文件路径（发送方向可为空串）。 */
    val path: String,
    val peer: String,
    /** done / failed。 */
    val status: String,
) {
    companion object {
        const val DIRECTION_SENT = "sent"
        const val DIRECTION_RECEIVED = "received"
        const val STATUS_DONE = "done"
        const val STATUS_FAILED = "failed"
    }
}

// MARK: - AEAD 信封（协议 §2/§3 同款，AAD = 请求目标含查询串）

/**
 * 加密封包/解包（协议 §2）：`{nonce, ciphertext}` base64 信封，AES-256-GCM。
 *
 * - 密钥复用同步协议的 HKDF 派生值（[Pairing.deriveAeadKey]，salt/info 不变）；
 * - 与同步的唯一差异：AAD 是**请求目标含查询串**的 UTF-8 字节（chunk 含 `seq`，
 *   天然防乱序重放）；响应回包 AAD 与请求目标相同（与 Mac 端 `SyncCrypto` 一致）；
 * - 明文：announce/finish 为 JSON；chunk 为原始字节（非 base64）。
 */
object TransferCrypto {

    /** 由配对信息派生会话密钥（两端设备 id 已知，可各自独立派生）。 */
    fun deriveKey(paired: SyncSettingsStore.PairedInfo): ByteArray =
        Pairing.deriveAeadKey(paired.key, paired.macDeviceId, paired.myDeviceId)

    /** 加密封包为 wire JSON；实现与 /v1/sync 共用 [AeadEnvelope]。 */
    fun seal(plaintext: ByteArray, key: ByteArray, aad: String): String =
        AeadEnvelope.seal(plaintext, key, aad)

    /** 解包 wire JSON；任何字段/解密失败均返回 null（调用方回 400，不改变本地状态）。 */
    fun open(wire: String, key: ByteArray, aad: String): ByteArray? =
        AeadEnvelope.open(wire, key, aad)
}

// MARK: - 响应明文体（与 Mac 端 TransferJSON 逐字段一致）

/** 路由响应的明文体构造（协议 §3 表；reason 缺省时键不存在，同 Swift `encodeIfPresent`）。 */
object TransferJSON {

    /** chunk 的确认体。 */
    fun status(): String = buildJsonObject { put("ok", true) }.toString()

    /** 错误体（明文供展示）。 */
    fun error(message: String): String = buildJsonObject { put("error", message) }.toString()

    /** announce 的判定体。 */
    fun announce(accepted: Boolean, reason: String?): String = buildJsonObject {
        put("accepted", accepted)
        if (reason != null) put("reason", reason)
    }.toString()

    /** finish 的完成体（path 为接收端本地路径，仅展示用）。 */
    fun finish(path: String): String = buildJsonObject {
        put("ok", true)
        put("path", path)
    }.toString()
}

// MARK: - 工具

/** 流式 SHA-256（4 GiB 上限不能整读入内存；摘要为十六进制小写）。 */
object TransferDigest {

    fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).toHexString()

    fun sha256Hex(stream: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().toHexString()
    }

    /** 文件不可读时返回空串（与 Mac 端 `sha256Hex(of:)` 一致，由调用方按校验失败处理）。 */
    fun sha256Hex(file: java.io.File): String =
        if (file.isFile) file.inputStream().use { sha256Hex(it) } else ""

    private fun ByteArray.toHexString(): String =
        joinToString(separator = "") { "%02x".format(it.toInt() and 0xff) }

    private const val BUFFER_BYTES = 64 * 1024
}

/** 扩展名 → MIME 猜测（与 Mac 端 `TransferMIME.guess` 同表）。 */
object TransferMIME {

    private val table = mapOf(
        "txt" to "text/plain",
        "md" to "text/markdown",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "heic" to "image/heic",
        "webp" to "image/webp",
        "pdf" to "application/pdf",
        "zip" to "application/zip",
        "mp4" to "video/mp4",
        "mov" to "video/quicktime",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "json" to "application/json",
        "csv" to "text/csv",
    )

    fun guess(name: String): String =
        table[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"
}

/** 小写 UUID（协议 §3）。 */
fun newTransferId(): String = UUID.randomUUID().toString().lowercase()
