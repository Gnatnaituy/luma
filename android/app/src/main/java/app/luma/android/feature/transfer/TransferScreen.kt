package app.luma.android.feature.transfer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.luma.android.R
import app.luma.android.core.l10n.L10n
import app.luma.android.core.ui.LumaCard
import app.luma.android.sync.SyncSettingsStore
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 发送队列的 UI 形态（名字 + 进度 + 错误文案）。 */
private data class TransferQueueItem(
    val id: String,
    val kind: String,
    val name: String,
    val size: Long,
    val confirmed: Long,
    val error: String?,
    val isDone: Boolean,
) {
    val fraction: Float
        get() = if (size <= 0) 1f else (confirmed.toDouble() / size.toDouble()).toFloat().coerceIn(0f, 1f)
}

/** SAF 文档的展示元数据。 */
private data class TransferDocument(val name: String, val size: Long, val mime: String)

/**
 * 文件传输功能页（feature/transfer）：
 *
 * - 发送区：「选择文件」（OpenDocument 多选，SAF 流式读取、无需持久化 URI 权限）、
 *   发送队列（名字+进度+错误文案）、「发送文本」输入框；
 * - 接收区：接收开关（默认开）与说明文案（收到的文件在应用内，可打开/分享）；
 * - 记录区：收/发列表（方向图标、名字、大小、对端、时间），点击用 FileProvider 打开；
 * - 未配对时显示「先在设置里配对 Mac」引导；配对即自动开启接收服务（幂等）。
 *
 * 只提供 @Composable，路由由整合代理挂载。
 */
@Composable
fun TransferScreen(
    settings: SyncSettingsStore,
    server: TransferServer,
    store: TransferStore,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val records by store.records.collectAsState()
    val queue = remember { mutableStateListOf<TransferQueueItem>() }
    var receivingEnabled by remember { mutableStateOf(store.isReceivingEnabled) }
    var textDraft by remember { mutableStateOf("") }
    val pairing = settings.paired

    // 配对即监听（幂等；整合层也可在 AppGraph 装配时提前 start）。
    LaunchedEffect(pairing != null) {
        if (pairing != null && !server.isRunning) server.start()
    }

    fun updateProgress(id: String, confirmed: Long) {
        val index = queue.indexOfFirst { it.id == id }
        if (index >= 0) queue[index] = queue[index].copy(confirmed = confirmed)
    }

    fun enqueueSend(
        kind: String,
        name: String,
        size: Long,
        perform: suspend (TransferClient, onProgress: (confirmed: Long, total: Long) -> Unit) -> TransferSendResult,
    ) {
        val current = pairing ?: return
        // 新发送开始时清掉已完成的队列项（同 Mac 端 sendTasks 语义）。
        queue.removeAll { it.isDone }
        val id = newTransferId()
        queue.add(TransferQueueItem(id, kind, name, size, confirmed = 0, error = null, isDone = false))
        scope.launch {
            val client = TransferClient(current)
            val result = perform(client) { confirmed, _ -> updateProgress(id, confirmed) }
            val index = queue.indexOfFirst { it.id == id }
            val status: String
            val remotePath: String
            when (result) {
                is TransferSendResult.Success -> {
                    status = TransferRecord.STATUS_DONE
                    remotePath = result.remotePath
                    if (index >= 0) queue[index] = queue[index].copy(confirmed = size, isDone = true)
                }

                is TransferSendResult.Failure -> {
                    status = TransferRecord.STATUS_FAILED
                    remotePath = ""
                    if (index >= 0) queue[index] = queue[index].copy(error = result.reason, isDone = true)
                }
            }
            store.appendRecord(
                TransferRecord(
                    id = id,
                    direction = TransferRecord.DIRECTION_SENT,
                    kind = kind,
                    name = name,
                    size = size.toDouble(),
                    at = System.currentTimeMillis() / 1000.0,
                    path = remotePath,
                    peer = TransferProtocol.PEER_MAC,
                    status = status,
                )
            )
        }
    }

    fun toast(resId: Int) {
        Toast.makeText(context, context.getString(resId), Toast.LENGTH_SHORT).show()
    }

    fun openRecord(record: TransferRecord) {
        val file = store.fileFor(record)
        if (file == null) {
            toast(R.string.transfer_file_missing)
            return
        }
        val uri = runCatching {
            FileProvider.getUriForFile(context, TransferProtocol.FILE_PROVIDER_AUTHORITY, file)
        }.getOrNull() ?: run {
            toast(R.string.transfer_file_missing)
            return
        }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            toast(R.string.transfer_open_failed)
        }
    }

    fun shareRecord(record: TransferRecord) {
        val file = store.fileFor(record) ?: run {
            toast(R.string.transfer_file_missing)
            return
        }
        val uri = runCatching {
            FileProvider.getUriForFile(context, TransferProtocol.FILE_PROVIDER_AUTHORITY, file)
        }.getOrNull() ?: run {
            toast(R.string.transfer_file_missing)
            return
        }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension) ?: "*/*"
        val intent = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            context.startActivity(Intent.createChooser(intent, record.name))
        } catch (e: Exception) {
            toast(R.string.transfer_open_failed)
        }
    }

    val pickFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        if (pairing == null) return@rememberLauncherForActivityResult
        for (uri in uris) {
            val document = resolveDocument(context, uri) ?: continue
            enqueueSend(
                kind = TransferProtocol.KIND_FILE,
                name = document.name,
                size = document.size,
            ) { client, onProgress ->
                client.sendFile(
                    openStream = {
                        context.contentResolver.openInputStream(uri)
                            ?: error("openInputStream failed")
                    },
                    name = document.name,
                    size = document.size,
                    mime = document.mime,
                    onProgress = onProgress,
                )
            }
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (pairing == null) {
            item { UnpairedHint() }
        } else {
            item {
                LumaCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionTitle(text = stringResource(R.string.transfer_send_title))
                        Button(
                            onClick = { pickFiles.launch(arrayOf("*/*")) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.transfer_pick_files))
                        }
                        OutlinedTextField(
                            value = textDraft,
                            onValueChange = { textDraft = it },
                            placeholder = { Text(stringResource(R.string.transfer_text_placeholder)) },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 2,
                            maxLines = 4,
                            shape = MaterialTheme.shapes.medium,
                        )
                        Button(
                            onClick = {
                                val text = textDraft.trim()
                                if (text.isEmpty()) {
                                    toast(R.string.transfer_send_empty_text)
                                    return@Button
                                }
                                textDraft = ""
                                val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
                                enqueueSend(
                                    kind = TransferProtocol.KIND_TEXT,
                                    name = "text-$stamp",
                                    size = text.toByteArray(Charsets.UTF_8).size.toLong(),
                                ) { client, onProgress ->
                                    client.sendText(text, onProgress)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.transfer_send_text_button))
                        }
                        for (item in queue) {
                            QueueRow(item)
                        }
                    }
                }
            }
        }

        item {
            LumaCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle(text = stringResource(R.string.transfer_receive_title))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.transfer_receive_toggle),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = receivingEnabled,
                            onCheckedChange = { enabled ->
                                receivingEnabled = enabled
                                store.isReceivingEnabled = enabled
                            },
                        )
                    }
                    Text(
                        text = stringResource(R.string.transfer_receive_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item { HorizontalDivider() }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle(text = stringResource(R.string.transfer_records_title))
                if (records.isEmpty()) {
                    Text(
                        text = stringResource(R.string.transfer_records_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        items(records, key = { it.id }) { record ->
            Box(modifier = Modifier.animateItem()) {
                RecordRow(
                    record = record,
                    onOpen = { openRecord(record) },
                    onShare = { shareRecord(record) },
                    onCopy = { copyTextRecord(context, record) },
                )
            }
        }
    }
}

// MARK: - 区块

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun UnpairedHint() {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(R.string.transfer_unpaired_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@Composable
private fun QueueRow(item: TransferQueueItem) {
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = when {
                    item.error != null -> stringResource(R.string.transfer_status_failed)
                    item.isDone -> stringResource(R.string.transfer_queue_done)
                    else -> formatProgress(item.confirmed, item.size)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (item.error != null) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        LinearProgressIndicator(
            progress = { item.fraction },
            modifier = Modifier.fillMaxWidth(),
        )
        if (item.error != null) {
            Text(
                text = item.error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun RecordRow(
    record: TransferRecord,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 8.dp),
    ) {
        Icon(
            imageVector = if (record.direction == TransferRecord.DIRECTION_RECEIVED) {
                Icons.Filled.Share
            } else {
                Icons.Filled.Send
            },
            contentDescription = if (record.direction == TransferRecord.DIRECTION_RECEIVED) {
                stringResource(R.string.transfer_direction_received)
            } else {
                stringResource(R.string.transfer_direction_sent)
            },
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 12.dp),
        ) {
            Text(
                text = record.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = recordSubtitle(record),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (record.direction == TransferRecord.DIRECTION_RECEIVED && record.path.isNotEmpty()) {
            if (record.kind == TransferProtocol.KIND_TEXT) {
                TextButton(onClick = onCopy) {
                    Text(text = L10n.t(zh = "复制", en = "Copy"))
                }
            }
            IconButton(onClick = onShare) {
                Icon(
                    imageVector = Icons.Filled.Share,
                    contentDescription = stringResource(R.string.transfer_direction_received),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// MARK: - 文案与工具

/** 记录副标题：大小 · 对端 · 时间（动态拼接走 L10n.t）。 */
private fun recordSubtitle(record: TransferRecord): String {
    val size = formatSize(record.size)
    val peer = L10n.t(zh = "来自 ${record.peer}", en = "from ${record.peer}")
    val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        .format(Date((record.at * 1000).toLong()))
    return if (record.status == TransferRecord.STATUS_FAILED) {
        L10n.t(zh = "$size · 失败 · $time", en = "$size · failed · $time")
    } else {
        L10n.t(zh = "$size · $peer · $time", en = "$size · $peer · $time")
    }
}

private fun formatProgress(confirmed: Long, total: Long): String =
    L10n.t(zh = "已发送 ${formatSize(confirmed.toDouble())} / ${formatSize(total.toDouble())}", en = "Sent ${formatSize(confirmed.toDouble())} / ${formatSize(total.toDouble())}")

private fun formatSize(bytes: Double): String {
    if (bytes < 1024) return "${bytes.toLong()} B"
    val kilobytes = bytes / 1024
    if (kilobytes < 1024) return String.format(Locale.US, "%.1f KB", kilobytes)
    val megabytes = kilobytes / 1024
    if (megabytes < 1024) return String.format(Locale.US, "%.1f MB", megabytes)
    return String.format(Locale.US, "%.1f GB", megabytes / 1024)
}

/** 收到的文本片段：重新读回落盘文件并写入系统剪贴板（协议 §4 的一键复制）。 */
private fun copyTextRecord(context: Context, record: TransferRecord) {
    if (record.kind != TransferProtocol.KIND_TEXT || record.path.isEmpty()) return
    val text = runCatching { File(record.path).readText(Charsets.UTF_8) }.getOrNull() ?: return
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("Luma", text))
}

private fun resolveDocument(context: Context, uri: Uri): TransferDocument? {
    var name: String? = null
    var size = 0L
    context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
        null,
        null,
        null,
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex >= 0) name = cursor.getString(nameIndex)
            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
        }
    }
    val resolvedName = name ?: uri.lastPathSegment ?: "unnamed"
    val mime = context.contentResolver.getType(uri) ?: TransferMIME.guess(resolvedName)
    return TransferDocument(resolvedName, size, mime)
}
