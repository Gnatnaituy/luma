package app.luma.android.settings

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import app.luma.android.core.l10n.L10n
import app.luma.android.core.ui.LumaCard
import app.luma.android.core.ui.LumaPill
import app.luma.android.core.ui.LumaSectionTitle
import app.luma.android.sync.Pairing
import app.luma.android.sync.PairResult
import app.luma.android.sync.SyncClient
import app.luma.android.sync.SyncCoordinator
import app.luma.android.sync.SyncSettingsStore
import app.luma.android.sync.SyncState
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.launch
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 设置页：局域网同步（协议 §7 的客户端入口）。
 *
 * - 未配对：扫 Mac 设置页的二维码（或手动粘贴配对文本）→ POST /v1/pair；
 * - 已配对：显示连接状态与手动同步按钮、自动同步开关、
 *   「同步两步验证密钥」开关（默认关闭，协议 §5）、解除配对。
 */
@Composable
fun SettingsScreen(
    coordinator: SyncCoordinator,
    settings: SyncSettingsStore,
    twofactorSettings: app.luma.android.TwoFactorSettings,
    onScanPairing: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    onPaired: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val syncState by coordinator.state.collectAsState()
    var autoSync by remember { mutableStateOf(settings.autoSyncEnabled) }
    var syncSecrets by remember { mutableStateOf(twofactorSettings.syncSecretsEnabled) }
    var manualInput by remember { mutableStateOf("") }
    var pairMessage by remember { mutableStateOf("") }
    var isPairing by remember { mutableStateOf(false) }
    val paired = settings.paired != null

    LaunchedEffect(autoSync) { coordinator.enableAutoForeground(autoSync) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = L10n.t(zh = "设置", en = "Settings"),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Text(
                        text = L10n.t(zh = "局域网同步与安全", en = "LAN sync and security"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (onBack != null) {
                    TextButton(onClick = onBack) {
                        Text(text = L10n.t(zh = "返回", en = "Back"))
                    }
                }
            }
        }

        item {
            LumaCard {
                LumaSectionTitle(
                    title = L10n.t(zh = "连接状态", en = "Connection"),
                    subtitle = if (paired) {
                        settings.paired?.host.orEmpty()
                    } else {
                        L10n.t(zh = "尚未与 Mac 配对", en = "Not paired with a Mac yet")
                    },
                )
                Spacer(modifier = Modifier.height(14.dp))
                if (!paired) {
                    Text(
                        text = L10n.t(
                            zh = "在 Mac 端打开「设置 → 局域网同步」，扫描屏幕上的二维码配对。手机需与 Mac 连接同一 Wi-Fi。",
                            en = "Open Settings → LAN Sync on your Mac and scan the QR code. Join the same Wi-Fi as your Mac first.",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onScanPairing, enabled = !isPairing) {
                            Text(text = L10n.t(zh = "扫码配对", en = "Scan to Pair"))
                        }
                        if (isPairing) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = manualInput,
                        onValueChange = { manualInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(
                                text = L10n.t(
                                    zh = "或粘贴 Mac 设置页的配对文本",
                                    en = "Or paste the pairing text from your Mac",
                                ),
                            )
                        },
                        minLines = 3,
                        enabled = !isPairing,
                        shape = MaterialTheme.shapes.medium,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = {
                            val invite = parseManualPairingText(manualInput)
                            if (invite == null) {
                                pairMessage = L10n.t(
                                    zh = "配对文本无法识别：需要 luma:// 链接，或「地址:端口 + 密钥」两行文本。",
                                    en = "Unrecognized: expected a luma:// link or two lines of \"address:port\" and key.",
                                )
                            } else {
                                isPairing = true
                                pairMessage = ""
                                scope.launch {
                                    when (val result = pairWithMac(settings, invite)) {
                                        is PairResult.Success -> {
                                            pairMessage = L10n.t(zh = "配对成功，正在同步…", en = "Paired. Syncing…")
                                            onPaired()
                                        }
                                        is PairResult.Failure -> pairMessage = result.error.message ?: "pair failed"
                                    }
                                    isPairing = false
                                }
                            }
                        },
                        enabled = manualInput.isNotBlank() && !isPairing,
                    ) {
                        Text(text = L10n.t(zh = "配对", en = "Pair"))
                    }
                } else {
                    Text(
                        text = L10n.t(
                            zh = "数据在进入前台时自动同步一次，也可以手动触发。",
                            en = "Data syncs when the app comes to the foreground; you can also sync manually.",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = { scope.launch { coordinator.syncOnce() } }) {
                            Text(text = L10n.t(zh = "立即同步", en = "Sync Now"))
                        }
                        LumaPill(
                            text = when (val state = syncState) {
                                is SyncState.Ok -> L10n.t(zh = "上次同步成功", en = "Last sync OK")
                                is SyncState.Error -> L10n.t(zh = "同步失败", en = "Sync failed")
                                is SyncState.Unpaired -> L10n.t(zh = "未配对", en = "Not paired")
                                else -> L10n.t(zh = "空闲", en = "Idle")
                            },
                        )
                    }
                    if (syncState is SyncState.Error) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = (syncState as SyncState.Error).reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    SettingToggle(
                        title = L10n.t(zh = "前台自动同步", en = "Auto-sync in foreground"),
                        subtitle = L10n.t(zh = "打开期间每 5 分钟同步一次", en = "Sync every 5 minutes while enabled"),
                        checked = autoSync,
                        onCheckedChange = {
                            autoSync = it
                            settings.autoSyncEnabled = it
                        },
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(onClick = {
                        settings.clearPaired()
                        pairMessage = L10n.t(zh = "已解除配对", en = "Unpaired")
                    }) {
                        Text(text = L10n.t(zh = "解除配对", en = "Unpair"))
                    }
                }

                AnimatedVisibility(
                    visible = pairMessage.isNotEmpty(),
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Text(
                        text = pairMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            }
        }

        item {
            LumaCard {
                LumaSectionTitle(
                    title = L10n.t(zh = "两步验证密钥", en = "Two-factor secrets"),
                    subtitle = L10n.t(zh = "默认不同步，只在本机加密保存", en = "Off by default; stored encrypted on this device"),
                )
                Spacer(modifier = Modifier.height(10.dp))
                SettingToggle(
                    title = L10n.t(zh = "同步两步验证密钥", en = "Sync two-factor secrets"),
                    subtitle = L10n.t(
                        zh = "打开后，密钥会加密传输到已配对的 Mac，可随时关闭。",
                        en = "When enabled, secrets sync to your paired Mac in encrypted form. Can be turned off anytime.",
                    ),
                    checked = syncSecrets,
                    onCheckedChange = {
                        syncSecrets = it
                        twofactorSettings.syncSecretsEnabled = it
                    },
                )
            }
        }

        item {
            Text(
                text = L10n.t(
                    zh = "同步内容：日历事件、股票自选与两步验证账户；行情数据两端各自获取。",
                    en = "Synced: calendar events, stock watchlist, and two-factor accounts. Market data is fetched on each device.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

/** 配对扫码页：CameraX + zxing 解析 luma://pair 载荷，或手动粘贴。
 *  结果原地反馈：成功短暂展示后回调 [onPaired]；失败显示原因并可重扫。 */
@Composable
fun PairingScanScreen(
    settings: SyncSettingsStore,
    onPaired: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var manualMode by remember { mutableStateOf(false) }
    var manualInput by remember { mutableStateOf("") }
    var isPairing by remember { mutableStateOf(false) }
    var resultMessage by remember { mutableStateOf<String?>(null) }
    var resultIsSuccess by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()

    // 相机权限：进入页面即请求；被拒或相机不可用时提供手动粘贴入口。
    var hasCameraPermission by remember {
        mutableStateOf(
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.CAMERA,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted -> hasCameraPermission = granted }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }

    fun pairWith(invite: Pairing.Invite) {
        if (isPairing) return
        isPairing = true
        resultMessage = null
        android.util.Log.i("LumaSync", "pairing attempt → ${invite.host}:${invite.port} (mac=${invite.macDeviceId})")
        scope.launch {
            when (val result = pairWithMac(settings, invite)) {
                is PairResult.Success -> {
                    android.util.Log.i("LumaSync", "pairing OK, token acquired")
                    resultIsSuccess = true
                    resultMessage = L10n.t(zh = "配对成功，正在同步…", en = "Paired. Syncing…")
                    kotlinx.coroutines.delay(1200)
                    onPaired()
                }
                is PairResult.Failure -> {
                    android.util.Log.w("LumaSync", "pairing failed: ${result.error.message}")
                    resultIsSuccess = false
                    resultMessage = result.error.message ?: "pair failed"
                    // 重置扫码会话（attempt 换 key 重建相机与去重闸），允许重扫。
                    attempt++
                }
            }
            isPairing = false
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) {
                Text(text = L10n.t(zh = "返回", en = "Back"))
            }
            Text(
                text = L10n.t(zh = "扫描 Mac 配对码", en = "Scan the Mac pairing code"),
                style = MaterialTheme.typography.titleMedium,
            )
        }

        resultMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = if (resultIsSuccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }

        if (hasCameraPermission && !manualMode) {
            // attempt 变化时整块重建：相机重绑 + 去重闸重置。
            androidx.compose.runtime.key(attempt) {
                QrScanArea(
                    onPayload = { payload ->
                        val invite = Pairing.parse(payload)
                        if (invite == null) {
                            resultIsSuccess = false
                            resultMessage = L10n.t(zh = "二维码不是 Luma 配对码", en = "Not a Luma pairing code")
                            attempt++
                        } else {
                            pairWith(invite)
                        }
                    },
                    onManual = { manualMode = true },
                )
            }
            TextButton(onClick = { manualMode = true }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(text = L10n.t(zh = "相机不可用？手动输入配对信息", en = "No camera? Enter pairing info manually"))
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!hasCameraPermission) {
                    Text(
                        text = L10n.t(
                            zh = "相机权限未授予。可以点击下方按钮重新授权，或直接粘贴 Mac 设置页展示的配对文本。",
                            en = "Camera permission was denied. Retry below, or paste the pairing text shown on your Mac.",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = { permissionLauncher.launch(android.Manifest.permission.CAMERA) }) {
                        Text(text = L10n.t(zh = "重新授权相机", en = "Grant Camera Access"))
                    }
                }

                Text(
                    text = L10n.t(
                        zh = "粘贴 Mac 设置页「手动输入」展示的配对文本（地址与密钥），或完整 luma:// 链接。",
                        en = "Paste the manual pairing text shown on your Mac (address and key), or the full luma:// link.",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = manualInput,
                    onValueChange = { manualInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(text = L10n.t(zh = "配对文本", en = "Pairing text")) },
                    minLines = 3,
                    enabled = !isPairing,
                )
                Button(
                    onClick = {
                        val invite = parseManualPairingText(manualInput)
                        if (invite == null) {
                            resultIsSuccess = false
                            resultMessage = L10n.t(zh = "配对文本无法识别", en = "Unrecognized pairing text")
                        } else {
                            pairWith(invite)
                        }
                    },
                    enabled = manualInput.isNotBlank() && !isPairing,
                ) {
                    Text(text = L10n.t(zh = "配对", en = "Pair"))
                }
            }
        }
    }
}

/**
 * 兼容 Mac「手动输入」文本：首行 host:port、第二行 base64url key，
 * 可选第三行 mac=<deviceId>；或整段 luma:// 链接。
 */
internal fun parseManualPairingText(text: String): Pairing.Invite? {
    val trimmed = text.trim()
    if (trimmed.startsWith("luma://", ignoreCase = true)) {
        return Pairing.parse(trimmed)
    }
    val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.size < 2) return null
    val address = lines[0].split(":")
    if (address.size != 2) return null
    val port = address[1].toIntOrNull() ?: return null
    if (port !in 1..65535) return null
    val key = runCatching {
        Base64.getUrlDecoder().decode(lines[1].replace("=", "")).let { decoded ->
            if (decoded.size == 32) decoded else null
        }
    }.getOrNull() ?: return null
    val mac = lines.firstOrNull { it.startsWith("mac=", ignoreCase = true) }
        ?.substringAfter('=')
        ?: lines.firstOrNull { it.length == 36 && it.count { c -> c == '-' } == 4 }
    val host = address[0]
    if (!Pairing.isLocalHost(host)) return null
    return Pairing.Invite(host = host, port = port, key = key, macDeviceId = mac ?: return null)
}

/** 扫码区：CameraX Preview + zxing QR 解码（与两步验证扫码同模式）。
 *  绑定在「provider 与 PreviewView 都就绪」后进行，避免表面提供者未挂上导致的黑屏。 */
@Composable
private fun QrScanArea(
    onPayload: (String) -> Unit,
    onManual: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var cameraUnavailable by remember { mutableStateOf(false) }
    val delivered = remember { AtomicBoolean(false) }
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    val reader = remember {
        MultiFormatReader().apply {
            setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
        }
    }

    DisposableEffect(Unit) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            runCatching { cameraProvider = future.get() }
                .onFailure { cameraUnavailable = true }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            analyzerExecutor.shutdown()
        }
    }

    // provider 与视图同时就绪才绑定：surfaceProvider 一定已挂上。
    LaunchedEffect(cameraProvider, previewView) {
        val provider = cameraProvider ?: return@LaunchedEffect
        val view = previewView ?: return@LaunchedEffect
        runCatching {
            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(view.surfaceProvider)
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { analyzer ->
                    analyzer.setAnalyzer(analyzerExecutor) { image ->
                        try {
                            val payload = decodeQr(reader, image)
                            if (payload != null && delivered.compareAndSet(false, true)) {
                                onPayload(payload)
                            }
                        } finally {
                            image.close()
                        }
                    }
                }
            provider.unbindAll()
            provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }.onFailure {
            cameraUnavailable = true
        }
    }

    if (cameraUnavailable) {
        LaunchedEffect(Unit) { onManual() }
    }

    Box(modifier = Modifier.fillMaxWidth().height(360.dp)) {
        AndroidView(
            factory = { ctx -> PreviewView(ctx).also { view -> previewView = view } },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/** zxing 解码：Y 平面 → 亮度矩阵（旋转由 zxing 源裁剪兜底）。 */
private fun decodeQr(reader: MultiFormatReader, image: ImageProxy): String? {
    val plane = image.planes[0]
    val width = image.width
    val height = image.height
    val rowStride = plane.rowStride
    val bytes = ByteArray(rowStride * height)
    plane.buffer.get(bytes)
    val source = PlanarYUVLuminanceSource(bytes, rowStride, height, 0, 0, width, height, false)
    return try {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (e: Exception) {
        null
    } finally {
        reader.reset()
    }
}

/** 设置行开关。 */
@Composable
private fun SettingToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * 发起配对：组装「预配对」信息（token 为空，/v1/pair 不需要 token）调
 * `SyncClient.pair`；成功后保存 host/port/mac/key/token。
 */
internal suspend fun pairWithMac(
    settings: SyncSettingsStore,
    invite: Pairing.Invite,
): PairResult {
    val pre = SyncSettingsStore.PairedInfo(
        host = invite.host,
        port = invite.port,
        macDeviceId = invite.macDeviceId,
        key = invite.key,
        token = "",
        myDeviceId = settings.myDeviceId,
        deviceName = settings.deviceName,
    )
    return when (val result = SyncClient(pre).pair(pre.myDeviceId, pre.deviceName, "android")) {
        is PairResult.Success -> {
            settings.savePaired(invite.host, invite.port, invite.macDeviceId, invite.key, result.token)
            PairResult.Success(result.token, result.macDeviceName, result.protocol)
        }
        is PairResult.Failure -> result
    }
}
