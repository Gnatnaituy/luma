package app.luma.android.feature.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import app.luma.android.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

// MARK: - 模型（纯数据，JVM 可测；可序列化以便 Activity 重建时恢复待发送队列）

/**
 * 一次系统分享（ACTION_SEND / ACTION_SEND_MULTIPLE）解析后的发送内容。
 *
 * - [text]：`EXTRA_TEXT`（或 `ClipData` 文本兜底）；保留原始换行与空白；
 * - [subject]：`EXTRA_SUBJECT`（例如浏览器分享的页面标题）；
 * - [streamUris]：`EXTRA_STREAM` / `ClipData` 里的文件 URI 字符串（保序去重）；
 * - [mimeType]：Intent 携带的 MIME（通配类型视为未指定）。
 */
@Serializable
data class SharePayload(
    val text: String? = null,
    val subject: String? = null,
    val streamUris: List<String> = emptyList(),
    val mimeType: String? = null,
) {
    /**
     * 实际发送的文本：同时带 `EXTRA_SUBJECT` 与 `EXTRA_TEXT` 时把主题作为首行保留；
     * 只有主题（部分 App 把内容放 `EXTRA_SUBJECT`）时发送主题。
     */
    fun composedText(): String? {
        val body = text?.takeIf { it.isNotBlank() }
        val title = subject?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            title != null && body != null -> "$title\n\n$body"
            title != null -> title
            body != null -> body
            else -> null
        }
    }

    /** 待发送条目数：文本（含主题）算 1 项，每个文件 URI 算 1 项。 */
    val itemCount: Int
        get() = (if (composedText() != null) 1 else 0) + streamUris.size

    val isEmpty: Boolean
        get() = composedText() == null && streamUris.isEmpty()
}

/** Activity 持有的一条待发送分享（进入传输页并入队后消费）。 */
@Serializable
data class PendingShare(
    val id: String,
    val payload: SharePayload,
)

// MARK: - 纯解析（JVM 单测：SharePayloadTest）

/**
 * 分享 Intent 的纯解析规则（不触碰 Android 类型，JVM 可测）：
 *
 * - 只接受 `ACTION_SEND` / `ACTION_SEND_MULTIPLE`；
 * - 文本 = `EXTRA_TEXT`，缺省/空白时回退 `ClipData` 文本；
 * - 主题 = `EXTRA_SUBJECT`（去首尾空白）；
 * - 文件 URI = `EXTRA_STREAM`（单 Uri 或多 Uri 列表）→ `ClipData` URI，按出现顺序去重；
 * - 无文本且无文件 → null（没有可发送内容，不进入传输页）。
 */
object ShareIntentParser {

    const val ACTION_SEND = "android.intent.action.SEND"
    const val ACTION_SEND_MULTIPLE = "android.intent.action.SEND_MULTIPLE"

    fun isShareAction(action: String?): Boolean =
        action == ACTION_SEND || action == ACTION_SEND_MULTIPLE

    fun parse(
        action: String?,
        mimeType: String?,
        text: String?,
        subject: String?,
        streamUris: List<String>,
        clipUris: List<String> = emptyList(),
        clipText: String? = null,
    ): SharePayload? {
        if (!isShareAction(action)) return null
        val normalizedText = text?.takeIf { it.isNotBlank() }
            ?: clipText?.takeIf { it.isNotBlank() }
        val normalizedSubject = subject?.trim()?.takeIf { it.isNotEmpty() }
        val uris = ArrayList<String>()
        val seen = HashSet<String>()
        for (raw in streamUris + clipUris) {
            val uri = raw.trim()
            if (uri.isEmpty()) continue
            if (seen.add(uri)) uris.add(uri)
        }
        val payload = SharePayload(
            text = normalizedText,
            subject = normalizedSubject,
            streamUris = uris,
            mimeType = mimeType?.trim()?.takeIf { it.isNotEmpty() && it != "*/*" },
        )
        return payload.takeUnless { it.isEmpty }
    }

    /**
     * 文件 MIME 选择顺序：ContentResolver 给出的具体类型 → 分享 Intent 的具体类型 → 扩展名猜测；
     * 通配类型（星号 MIME）与空白一律视为未指定。
     */
    fun resolveMime(shareMimeType: String?, resolverMime: String?, name: String): String {
        val resolved = resolverMime?.trim()?.takeIf { it.isNotEmpty() && it != "*/*" }
            ?: shareMimeType?.trim()?.takeIf { it.isNotEmpty() && it != "*/*" }
        return resolved ?: TransferMIME.guess(name)
    }

    /** URI 无法查询到显示名时的兜底文件名（取路径末段并净化）。 */
    fun fallbackName(rawUri: String): String {
        val withoutQuery = rawUri.substringBefore('?').substringBefore('#')
        // content://authority/path：跳过 authority；没有路径段时回退 shared-file。
        val path = if (withoutQuery.contains("://")) {
            withoutQuery.substringAfter("://").substringAfter('/', "")
        } else {
            withoutQuery
        }
        val segment = path.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() } ?: "shared-file"
        return TransferNaming.sanitize(segment)
    }
}

// MARK: - Android Intent 读取（薄适配层）

/** 把系统分享 Intent 读成 [PendingShare]；非分享 Intent 或没有内容时返回 null。 */
object ShareIntentReader {

    fun read(intent: Intent?): PendingShare? {
        val payload = readPayload(intent) ?: return null
        return PendingShare(id = UUID.randomUUID().toString(), payload = payload)
    }

    @Suppress("DEPRECATION") // Bundle.get 在 API 33 标记废弃但仍兼容全版本；需按类型宽松读取 EXTRA_STREAM。
    fun readPayload(intent: Intent?): SharePayload? {
        if (intent == null) return null
        if (!ShareIntentParser.isShareAction(intent.action)) return null
        val extras = intent.extras
        val text = extras?.get(Intent.EXTRA_TEXT).asText()
        val subject = extras?.get(Intent.EXTRA_SUBJECT).asText()

        // EXTRA_STREAM：SEND 常为单个 Uri，SEND_MULTIPLE 为 ArrayList<Uri>（个别 App 用数组）。
        val streamUris = ArrayList<String>()
        when (val raw = extras?.get(Intent.EXTRA_STREAM)) {
            is Uri -> streamUris.add(raw.toString())
            is Iterable<*> -> raw.forEach { item -> if (item is Uri) streamUris.add(item.toString()) }
            is Array<*> -> raw.forEach { item -> if (item is Uri) streamUris.add(item.toString()) }
        }

        // ClipData：部分 App 只把内容放在 ClipData（URI 项或纯文本项）。
        val clipUris = ArrayList<String>()
        var clipText: String? = null
        val clip = intent.clipData
        if (clip != null) {
            for (index in 0 until clip.itemCount) {
                val item = clip.getItemAt(index)
                item.uri?.let { clipUris.add(it.toString()) }
                if (clipText == null) {
                    item.text?.toString()?.takeIf { it.isNotBlank() }?.let { clipText = it }
                }
            }
        }

        return ShareIntentParser.parse(
            action = intent.action,
            mimeType = intent.type,
            text = text,
            subject = subject,
            streamUris = streamUris,
            clipUris = clipUris,
            clipText = clipText,
        )
    }

    private fun Any?.asText(): String? = when (this) {
        is CharSequence -> toString()
        else -> null
    }
}

// MARK: - 分享文件落地（content:// 权限短暂 → 先安全流式复制到 cache 再走现有传输流程）

/** 分享文件准备结果（已复制到 cache 的本地文件，可重复流式读取，发送完删除）。 */
sealed interface SharedFilePreparation {
    data class Ready(
        val file: File,
        val name: String,
        val size: Long,
        val mime: String,
    ) : SharedFilePreparation

    data class Failed(val name: String, val reason: String) : SharedFilePreparation
}

/**
 * 把分享进来的 `content://`（或 `file://`）URI 流式复制到 `cacheDir/share-incoming/`：
 *
 * - 不整读入内存，按 64 KiB 缓冲边读边写，同时累计大小并执行 4 GiB 上限；
 * - 复制后发送阶段直接读本地文件，不依赖分享方的临时 URI 授权与可重复打开能力；
 * - 复制失败/超限清理半成品并返回可展示文案；
 * - 文件在发送结束（成功或失败）后由调用方删除。
 */
object ShareFileStaging {

    const val CACHE_DIR_NAME = "share-incoming"
    private const val BUFFER_BYTES = 64 * 1024

    suspend fun prepare(
        context: Context,
        uriString: String,
        shareMimeType: String?,
    ): SharedFilePreparation {
        val fallbackName = ShareIntentParser.fallbackName(uriString)
        val uri = runCatching { Uri.parse(uriString) }.getOrNull()
            ?: return SharedFilePreparation.Failed(
                fallbackName,
                context.getString(R.string.transfer_share_unreadable),
            )
        return withContext(Dispatchers.IO) {
            // 查询显示名/类型与流复制都在 IO 线程，避免大文件或慢 Provider 卡主线程。
            val resolvedName = resolveDisplayName(context, uri, fallbackName)
            val safeName = TransferNaming.sanitize(resolvedName)
            val resolverMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            val mime = ShareIntentParser.resolveMime(shareMimeType, resolverMime, safeName)
            val directory = File(context.cacheDir, CACHE_DIR_NAME).also { it.mkdirs() }
            // 缓存文件用纯 UUID 名（避免超长/Unicode 文件名超过文件系统字节上限）；
            // 展示/传输用的净化文件名保存在 Ready.name，由 TransferClient 原样上报。
            val target = File(directory, "${UUID.randomUUID()}.part")
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: return@withContext SharedFilePreparation.Failed(
                        safeName,
                        context.getString(R.string.transfer_share_unreadable),
                    )
                input.use { source ->
                    target.outputStream().use { sink ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        var total = 0L
                        while (true) {
                            val read = source.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > TransferProtocol.MAXIMUM_BYTES.toLong()) {
                                target.delete()
                                return@withContext SharedFilePreparation.Failed(
                                    safeName,
                                    context.getString(R.string.transfer_share_too_large),
                                )
                            }
                            sink.write(buffer, 0, read)
                        }
                    }
                }
                SharedFilePreparation.Ready(
                    file = target,
                    name = safeName,
                    size = target.length(),
                    mime = mime,
                )
            } catch (e: CancellationException) {
                target.delete()
                throw e
            } catch (e: Exception) {
                target.delete()
                SharedFilePreparation.Failed(
                    safeName,
                    context.getString(R.string.transfer_share_unreadable),
                )
            }
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri, fallback: String): String {
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
                } else {
                    null
                }
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() } ?: fallback
    }
}
