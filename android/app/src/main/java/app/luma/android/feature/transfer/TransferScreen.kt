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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.unit.sp
import app.luma.android.core.ui.LumaGroupCard
import app.luma.android.core.ui.LumaIconTile
import app.luma.android.core.ui.LumaLetterTile
import app.luma.android.core.ui.LumaPalette
import app.luma.android.core.ui.LumaProgressBar
import app.luma.android.core.ui.LumaSectionHeader
import app.luma.android.core.ui.LumaTextField
import app.luma.android.sync.LanEndpointResolver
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
    endpointResolver: LanEndpointResolver? = null,
    modifier: Modifier = Modifier,
    /** 系统分享进入、等待发送的队列（Activity 持有；未配对时保留，配对后自动入队）。 */
    pendingShares: List<PendingShare> = emptyList(),
    /** 某条分享已入队（或已报告失败）后由 Activity 从待发送队列移除。 */
    onShareConsumed: (String) -> Unit = {},
    /** 未配对时的「去配对」入口（由整合层切到设置页）。 */
    onOpenSettings: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val records by store.records.collectAsState()
    val queue = remember { mutableStateListOf<TransferQueueItem>() }
    var receivingEnabled by remember { mutableStateOf(store.isReceivingEnabled) }
    var textDraft by remember { mutableStateOf("") }
    // settings 不是 Compose state：用 epoch 在端点确认/401 清配对后主动重新读取配对信息，
    // 让传输页能立即回到未配对状态（或刷新显示的最近成功端点）。
    var pairingEpoch by remember { mutableStateOf(0) }
    val pairing = remember(pairingEpoch) { settings.paired }
    // 最近一次发送失败原因：401 清配对后发送区会切回未配对卡，这里保留失败原因反馈（不静默）。
    var lastSendError by remember { mutableStateOf<String?>(null) }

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
    ): Boolean {
        // 发送时重新读取配对信息，避免页面持有的旧快照覆盖已刷新的 last-known-good。
        val current = settings.paired ?: return false
        // 新发送开始时清掉已完成的队列项（同 Mac 端 sendTasks 语义）。
        queue.removeAll { it.isDone }
        val id = newTransferId()
        queue.add(TransferQueueItem(id, kind, name, size, confirmed = 0, error = null, isDone = false))
        scope.launch {
            val client = TransferClient(
                paired = current,
                endpointResolver = endpointResolver,
                // announce 回包 AEAD 验证通过（确认端点可达且鉴权成功）后刷新 last-known-good。
                onEndpointConfirmed = { endpoint ->
                    settings.updatePairedEndpoint(endpoint.host, endpoint.port)
                    pairingEpoch++
                },
                // 401：清配对 → onPairingCleared 停 TransferServer/NSD 广告；epoch 触发 UI 重组回未配对。
                onUnauthorized = {
                    settings.clearPaired()
                    pairingEpoch++
                },
            )
            val result = perform(client) { confirmed, _ -> updateProgress(id, confirmed) }
            val index = queue.indexOfFirst { it.id == id }
            val status: String
            val remotePath: String
            when (result) {
                is TransferSendResult.Success -> {
                    status = TransferRecord.STATUS_DONE
                    remotePath = result.remotePath
                    lastSendError = null
                    if (index >= 0) queue[index] = queue[index].copy(confirmed = size, isDone = true)
                }

                is TransferSendResult.Failure -> {
                    status = TransferRecord.STATUS_FAILED
                    remotePath = ""
                    lastSendError = result.reason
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
        return true
    }

    /** 分享文件准备失败等无法进入发送流程的错误：在队列与传输记录中明确展示，不静默。 */
    fun enqueueFailed(kind: String, name: String, size: Long, reason: String) {
        queue.removeAll { it.isDone }
        val id = newTransferId()
        queue.add(TransferQueueItem(id, kind, name, size, confirmed = 0, error = reason, isDone = true))
        lastSendError = reason
        store.appendRecord(
            TransferRecord(
                id = id,
                direction = TransferRecord.DIRECTION_SENT,
                kind = kind,
                name = name,
                size = size.toDouble(),
                at = System.currentTimeMillis() / 1000.0,
                path = "",
                peer = TransferProtocol.PEER_MAC,
                status = TransferRecord.STATUS_FAILED,
            )
        )
    }

    /**
     * 把一条系统分享内容接入现有发送流程：
     * - 文本（含 `EXTRA_SUBJECT` 主题）走 `sendText`，与手动输入一致；
     * - 文件 URI 先经 [ShareFileStaging] 流式复制到 cache（不依赖分享方授权时效），
     *   发送结束后删除缓存副本；复制失败则记为失败队列项/传输记录；
     * - 未配对时返回 false，分享保留待发送队列，配对后由下面的 LaunchedEffect 重试。
     */
    val enqueueShare: suspend (PendingShare) -> Boolean = share@{ share ->
        val payload = share.payload
        if (settings.paired == null) return@share false
        payload.composedText()?.let { text ->
            val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
            val enqueued = enqueueSend(
                kind = TransferProtocol.KIND_TEXT,
                name = "text-$stamp",
                size = text.toByteArray(Charsets.UTF_8).size.toLong(),
            ) { client, onProgress ->
                client.sendText(text, onProgress)
            }
            if (!enqueued) return@share false
        }
        for (uriString in payload.streamUris) {
            if (settings.paired == null) return@share false
            when (val prepared = ShareFileStaging.prepare(context, uriString, payload.mimeType)) {
                is SharedFilePreparation.Ready -> {
                    val enqueued = enqueueSend(
                        kind = TransferProtocol.KIND_FILE,
                        name = prepared.name,
                        size = prepared.size,
                    ) { client, onProgress ->
                        try {
                            client.sendFile(
                                openStream = { prepared.file.inputStream() },
                                name = prepared.name,
                                size = prepared.size,
                                mime = prepared.mime,
                                onProgress = onProgress,
                            )
                        } finally {
                            prepared.file.delete()
                        }
                    }
                    if (!enqueued) {
                        prepared.file.delete()
                        return@share false
                    }
                }
                is SharedFilePreparation.Failed -> enqueueFailed(
                    kind = TransferProtocol.KIND_FILE,
                    name = prepared.name,
                    size = 0L,
                    reason = prepared.reason,
                )
            }
        }
        true
    }

    // 分享内容只在已配对时消费；未配对时保留在 Activity 的待发送队列，配对后自动发送。
    // 每次只处理队首一条，消费后由 Activity 移除，列表变化触发下一条（避免并发改列表导致重复入队）。
    val nextShare = pendingShares.firstOrNull()
    LaunchedEffect(pairing != null, nextShare?.id) {
        val share = nextShare ?: return@LaunchedEffect
        if (pairing == null) return@LaunchedEffect
        if (enqueueShare(share)) {
            onShareConsumed(share.id)
        } else {
            // 入队瞬间配对已失效（如并发同步 401 清配对）：重读配对状态，保留分享待重新配对后再发。
            pairingEpoch++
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
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (pairing == null) {
            item { UnpairedCard() }
            if (pendingShares.isNotEmpty()) {
                item {
                    PendingShareCard(
                        itemCount = pendingShares.sumOf { it.payload.itemCount },
                        onOpenSettings = onOpenSettings,
                    )
                }
            }
            lastSendError?.let { message ->
                item {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        } else {
            item {
                TransferStatusCard(
                    receivingEnabled = receivingEnabled,
                    onReceiveToggle = { enabled ->
                        receivingEnabled = enabled
                        store.isReceivingEnabled = enabled
                    },
                    host = pairing.host,
                )
            }
            item {
                LumaCard(contentPadding = 14.dp) {
                    Text(
                        text = stringResource(R.string.transfer_send_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { pickFiles.launch(arrayOf("*/*")) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        LumaIconTile(
                            icon = Icons.Filled.Send,
                            container = LumaPalette.Accent,
                            size = 40.dp,
                            iconSize = 20.dp,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.transfer_pick_files),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.transfer_pick_files_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outline.copy(alpha = 0.75f),
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    LumaTextField(
                        value = textDraft,
                        onValueChange = { textDraft = it },
                        placeholder = stringResource(R.string.transfer_text_placeholder),
                        minLines = 2,
                        maxLines = 4,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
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
                    if (queue.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        for (item in queue) {
                            QueueRow(item)
                        }
                    }
                }
            }
        }

        item {
            LumaSectionHeader(
                title = stringResource(R.string.transfer_records_title),
                count = if (records.isNotEmpty()) records.size.toString() else null,
            )
        }

        if (records.isEmpty()) {
            item {
                LumaCard(contentPadding = 12.dp) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(13.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Share,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.transfer_records_empty),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.transfer_records_empty_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        } else {
            item {
                LumaGroupCard {
                    records.forEachIndexed { index, record ->
                        RecordRow(
                            record = record,
                            showDivider = index != records.lastIndex,
                            onOpen = { openRecord(record) },
                            onShare = { shareRecord(record) },
                            onCopy = { copyTextRecord(context, record) },
                        )
                    }
                }
            }
        }
    }
}

// MARK: - 区块

/** 紧凑状态卡：左侧接收开关与状态，右侧已配对设备，中间 1dp 竖线分隔。 */
@Composable
private fun TransferStatusCard(
    receivingEnabled: Boolean,
    onReceiveToggle: (Boolean) -> Unit,
    host: String,
) {
    LumaCard(contentPadding = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1.1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.transfer_receive_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = receivingEnabled,
                        onCheckedChange = onReceiveToggle,
                        modifier = Modifier.scale(0.82f),
                    )
                }
                Text(
                    text = stringResource(
                        if (receivingEnabled) {
                            R.string.transfer_receive_state_on
                        } else {
                            R.string.transfer_receive_state_off
                        },
                    ),
                    fontSize = 28.sp,
                    lineHeight = 32.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = if (receivingEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                    },
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.height(1.dp))
                Text(
                    text = stringResource(R.string.transfer_receive_caption),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .width(1.dp)
                    .height(64.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.transfer_pairing_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LumaLetterTile(
                        letter = "M",
                        container = LumaPalette.Accent,
                        size = 32.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Mac",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                        Text(
                            text = host,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(5.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(LumaPalette.Green),
                    )
                    Text(
                        text = stringResource(R.string.transfer_paired_online),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun UnpairedCard() {
    LumaCard(contentPadding = 14.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LumaIconTile(
                icon = Icons.Filled.Share,
                container = LumaPalette.Accent,
                size = 40.dp,
                iconSize = 19.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.transfer_unpaired_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.transfer_unpaired_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 未配对时保留的分享内容：说明已收到多少项，配对后自动发送。 */
@Composable
private fun PendingShareCard(
    itemCount: Int,
    onOpenSettings: (() -> Unit)?,
) {
    LumaCard(contentPadding = 14.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LumaIconTile(
                icon = Icons.Filled.Share,
                container = LumaPalette.Accent,
                size = 40.dp,
                iconSize = 19.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.transfer_share_pending_title, itemCount),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.transfer_share_pending_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (onOpenSettings != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.transfer_share_pending_action))
            }
        }
    }
}

@Composable
private fun QueueRow(item: TransferQueueItem) {
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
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
        LumaProgressBar(
            fraction = item.fraction,
            color = if (item.error != null) MaterialTheme.colorScheme.error else LumaPalette.Accent,
            height = 4.dp,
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
    showDivider: Boolean,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    val received = record.direction == TransferRecord.DIRECTION_RECEIVED
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 1.dp)
                .clip(RoundedCornerShape(16.dp))
                .clickable(onClick = onOpen)
                .padding(start = 10.dp, end = 2.dp, top = 7.dp, bottom = 7.dp),
        ) {
            LumaIconTile(
                icon = if (received) Icons.Filled.KeyboardArrowDown else Icons.Filled.KeyboardArrowUp,
                container = if (received) LumaPalette.Green else LumaPalette.Accent,
                size = 40.dp,
                iconSize = 20.dp,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(1.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = record.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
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
            if (received && record.path.isNotEmpty()) {
                if (record.kind == TransferProtocol.KIND_TEXT) {
                    TextButton(onClick = onCopy) {
                        Text(
                            text = L10n.t(zh = "复制", en = "Copy"),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                IconButton(
                    onClick = onShare,
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Share,
                        contentDescription = stringResource(R.string.transfer_direction_received),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 66.dp, end = 14.dp)
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

// MARK: - 文案与工具

/** 记录副标题：大小 · 对端 · 时间（动态拼接走 L10n.t）。 */
private fun recordSubtitle(record: TransferRecord): String {
    val size = formatSize(record.size)
    val peer = if (record.direction == TransferRecord.DIRECTION_RECEIVED) {
        L10n.t(zh = "来自 ${record.peer}", en = "from ${record.peer}")
    } else {
        L10n.t(zh = "发送到 ${record.peer}", en = "to ${record.peer}")
    }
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
