package app.luma.android.feature.transfer

import android.content.Context
import app.luma.android.core.json.JsonCodec
import app.luma.android.core.store.FileStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

// MARK: - 磁盘编解码（纯函数，JVM 可测）

/**
 * 传输记录的磁盘字节编解码（`transfer-records.json`，协议 §4 双端各自持久化）。
 * 上限 200 条、新的在前（[append]）。
 */
object TransferRecordsArchive {

    const val LIMIT = 200

    fun encode(records: List<TransferRecord>): ByteArray =
        JsonCodec.json.encodeToString(ListSerializer(TransferRecord.serializer()), records)
            .toByteArray(Charsets.UTF_8)

    /** 解码失败返回 null（损坏文件由调用方回退默认）。 */
    fun decode(bytes: ByteArray): List<TransferRecord>? = try {
        JsonCodec.json.decodeFromString(ListSerializer(TransferRecord.serializer()), bytes.decodeToString())
    } catch (e: Exception) {
        null
    }

    /** 追加一条记录：新的在前，超出上限丢弃最旧的。 */
    fun append(existing: List<TransferRecord>, record: TransferRecord): List<TransferRecord> =
        (listOf(record) + existing).take(LIMIT)
}

/** 模块偏好（`transfer-prefs.json`）：接收开关默认开（协议 §3）。 */
@Serializable
data class TransferPrefsData(
    val receivingEnabled: Boolean = true,
)

object TransferPrefsArchive {

    fun encode(prefs: TransferPrefsData): ByteArray =
        JsonCodec.json.encodeToString(TransferPrefsData.serializer(), prefs).toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): TransferPrefsData? = try {
        JsonCodec.json.decodeFromString(TransferPrefsData.serializer(), bytes.decodeToString())
    } catch (e: Exception) {
        null
    }
}

// MARK: - FileStore 通道

internal class TransferRecordsFileStore(context: Context) :
    FileStore<List<TransferRecord>>(context, FILE_NAME) {

    override fun encode(value: List<TransferRecord>): ByteArray = TransferRecordsArchive.encode(value)

    override fun decode(bytes: ByteArray): List<TransferRecord>? = TransferRecordsArchive.decode(bytes)

    fun loadRecords(): List<TransferRecord> = load(emptyList())

    fun saveRecords(records: List<TransferRecord>) {
        save(records)
    }

    companion object {
        internal const val FILE_NAME = "transfer-records.json"
    }
}

internal class TransferPrefsFileStore(context: Context) :
    FileStore<TransferPrefsData>(context, FILE_NAME) {

    private var cached: TransferPrefsData = load(TransferPrefsData())

    override fun encode(value: TransferPrefsData): ByteArray = TransferPrefsArchive.encode(value)

    override fun decode(bytes: ByteArray): TransferPrefsData? = TransferPrefsArchive.decode(bytes)

    val value: TransferPrefsData get() = cached

    fun update(transform: (TransferPrefsData) -> TransferPrefsData) {
        cached = transform(cached)
        save(cached)
    }

    companion object {
        internal const val FILE_NAME = "transfer-prefs.json"
    }
}

// MARK: - 传输记录 + 目的地

/**
 * 传输记录与接收目的地（协议 §4/§5）：
 *
 * - 记录经 FileStore 持久化 `transfer-records.json`（上限 200，新的在前），
 *   以 [records] StateFlow 供 UI 刷新；
 * - 接收开关默认开、持久化 `transfer-prefs.json`；
 * - 接收目录 `filesDir/received/`（净化与去重见 [TransferNaming]）；
 * - 启动时清理 24 小时以上的 `.tmp-*` 会话残留（协议 §5）。
 */
class TransferStore(context: Context) {

    private val lock = Any()
    private val recordsStore = TransferRecordsFileStore(context)
    private val prefsStore = TransferPrefsFileStore(context)

    private val _records = MutableStateFlow(recordsStore.loadRecords())

    /** 传输记录（新的在前），UI 观察用。 */
    val records: StateFlow<List<TransferRecord>> = _records.asStateFlow()

    /** 接收开关（默认开）：关掉后 announce 直接拒绝（协议 §3）。 */
    var isReceivingEnabled: Boolean
        get() = prefsStore.value.receivingEnabled
        set(value) {
            prefsStore.update { it.copy(receivingEnabled = value) }
        }

    /** 接收目的地（协议 §4：应用私有 `filesDir/received/`，不申请存储权限）。 */
    val receivedDirectory: File = File(context.filesDir, RECEIVED_DIR_NAME)

    init {
        cleanStaleTemporaryFiles(receivedDirectory, System.currentTimeMillis())
    }

    /** 追加记录（线程安全）：持久化 + StateFlow 刷新。 */
    fun appendRecord(record: TransferRecord) {
        synchronized(lock) {
            val updated = TransferRecordsArchive.append(_records.value, record)
            recordsStore.saveRecords(updated)
            _records.value = updated
        }
    }

    /** 记录对应的本端文件；仅 received 方向且文件仍在时非空。 */
    fun fileFor(record: TransferRecord): File? =
        record.path.takeIf { it.isNotEmpty() }?.let { path -> File(path) }?.takeIf { it.isFile }

    companion object {
        internal const val RECEIVED_DIR_NAME = "received"

        /**
         * 启动清理：删除 24 小时以上的 `.tmp-*` 会话残留（协议 §5）。
         * 目录不存在时静默返回。
         */
        fun cleanStaleTemporaryFiles(directory: File, nowMillis: Long) {
            val files = directory.listFiles() ?: return
            val cutoff = nowMillis - TransferProtocol.TEMPORARY_RETENTION_MILLIS
            for (file in files) {
                if (!file.name.startsWith(TransferProtocol.TEMPORARY_PREFIX)) continue
                if (file.lastModified() < cutoff) runCatching { file.delete() }
            }
        }
    }
}
