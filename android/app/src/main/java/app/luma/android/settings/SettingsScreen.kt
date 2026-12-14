package app.luma.android.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Share
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import app.luma.android.BuildConfig
import app.luma.android.core.ui.LumaIconTile
import app.luma.android.core.ui.LumaLetterTile
import app.luma.android.core.ui.LumaPalette
import app.luma.android.core.ui.LumaSectionTitle
import app.luma.android.core.ui.LumaTopAction
import app.luma.android.core.ui.LumaCard
import app.luma.android.core.ui.LumaPill
import app.luma.android.core.ui.LumaTextField
import app.luma.android.sync.LanDiscovery
import app.luma.android.sync.LanEndpointResolver
import app.luma.android.sync.LanLog
import app.luma.android.sync.Pairing
import app.luma.android.sync.PairResult
import app.luma.android.sync.SyncClient
import app.luma.android.sync.SyncCoordinator
import app.luma.android.sync.SyncSettingsStore
import app.luma.android.sync.SyncState
import app.luma.android.sync.resolvePairingCandidates
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 设置页：局域网同步（协议 §7 的客户端入口）。
 *
 * - 未配对：扫 Mac 设置页的二维码（或手动粘贴配对文本）→ POST /v1/pair；
 * - 已配对：显示连接状态与手动同步按钮、自动同步开关、
 *   「同步两步验证密钥」开关（默认关闭，协议 §5）、解除配对。
 *
 * 视觉：ColorOS 设置页结构——返回圆钮 + 超大标题，白色大圆角分组卡，
 * 开关行标题左、开关右，版本等只读信息用浅灰值收尾。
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
    endpointResolver: LanEndpointResolver? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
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
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (onBack != null) {
                    LumaTopAction(
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = L10n.t(zh = "返回", en = "Back"),
                        onClick = onBack,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = L10n.t(zh = "设置", en = "Settings"),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = L10n.t(zh = "局域网同步与安全", en = "LAN sync and security"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            LumaCard(contentPadding = 16.dp) {
                if (!paired) {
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
                                text = L10n.t(zh = "尚未与 Mac 配对", en = "Not paired with a Mac yet"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = L10n.t(
                                    zh = "手机与 Mac 需连接同一 Wi-Fi",
                                    en = "Phone and Mac must share the same Wi-Fi",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = L10n.t(
                            zh = "在 Mac 端打开「设置 → 局域网同步」，扫描屏幕上的二维码即可完成配对。",
                            en = "Open Settings → LAN Sync on your Mac and scan the QR code shown there.",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onScanPairing, enabled = !isPairing) {
                            Text(text = L10n.t(zh = "扫码配对", en = "Scan to Pair"))
                        }
                        if (isPairing) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    LumaTextField(
                        value = manualInput,
                        onValueChange = { manualInput = it },
                        label = L10n.t(
                            zh = "或粘贴 Mac 设置页的配对文本",
                            en = "Or paste the pairing text from your Mac",
                        ),
                        minLines = 3,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            val invite = parseManualPairingText(manualInput)
                            if (invite == null) {
                                pairMessage = L10n.t(
                                    zh = "配对文本无法识别：需要 luma:// 链接，或「地址:端口」首行 + 密钥第二行 + mac=<设备ID>（或 36 位 UUID）行。",
                                    en = "Unrecognized: expected a luma:// link, or \"address:port\" + key + a \"mac=<device id>\" (or 36-char UUID) line.",
                                )
                            } else {
                                isPairing = true
                                pairMessage = ""
                                scope.launch {
                                    when (val result = pairWithMac(settings, invite, endpointResolver)) {
                                        is PairResult.Success -> {
                                            pairMessage = L10n.t(
                                                zh = "配对成功，正在同步…",
                                                en = "Paired. Syncing…",
                                            )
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        LumaLetterTile(
                            letter = "M",
                            container = LumaPalette.Accent,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = L10n.t(zh = "已配对 Mac", en = "Mac paired"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = settings.paired?.host.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val stateColors = when (syncState) {
                            is SyncState.Ok -> MaterialTheme.colorScheme.secondaryContainer to
                                MaterialTheme.colorScheme.onSecondaryContainer
                            is SyncState.Error -> MaterialTheme.colorScheme.errorContainer to
                                MaterialTheme.colorScheme.onErrorContainer
                            else -> MaterialTheme.colorScheme.surfaceVariant to
                                MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        LumaPill(
                            text = when (val state = syncState) {
                                is SyncState.Ok -> L10n.t(zh = "已同步", en = "Synced")
                                is SyncState.Error -> L10n.t(zh = "同步失败", en = "Failed")
                                is SyncState.Unpaired -> L10n.t(zh = "未配对", en = "Unpaired")
                                else -> L10n.t(zh = "空闲", en = "Idle")
                            },
                            container = stateColors.first,
                            contentColor = stateColors.second,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { scope.launch { coordinator.syncOnce() } },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(text = L10n.t(zh = "立即同步", en = "Sync Now"))
                        }
                        OutlinedButton(
                            onClick = {
                                settings.clearPaired()
                                pairMessage = L10n.t(zh = "已解除配对", en = "Unpaired")
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = L10n.t(zh = "解除配对", en = "Unpair"),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                    SettingToggle(
                        title = L10n.t(zh = "前台自动同步", en = "Auto-sync in foreground"),
                        subtitle = L10n.t(
                            zh = "打开期间每 5 分钟同步一次",
                            en = "Sync every 5 minutes while enabled",
                        ),
                        checked = autoSync,
                        onCheckedChange = {
                            autoSync = it
                            settings.autoSyncEnabled = it
                        },
                    )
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
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }

        item {
            ConnectionDiagnosticsCard(
                paired = settings.paired,
                syncState = syncState,
                onRetry = { scope.launch { coordinator.syncOnce() } },
                onOpenAppSettings = { openAppSettings(context) },
            )
        }

        item {
            LumaCard(contentPadding = 16.dp) {
                Text(
                    text = L10n.t(zh = "同步与安全", en = "Sync and security"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(4.dp))
                SettingToggle(
                    title = L10n.t(zh = "同步两步验证密钥", en = "Sync two-factor secrets"),
                    subtitle = L10n.t(
                        zh = "默认不同步，只在本机加密保存；打开后密钥会加密传输到已配对的 Mac。",
                        en = "Off by default and stored encrypted on this device. When on, secrets sync to your paired Mac encrypted.",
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
            LumaCard(contentPadding = 16.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = L10n.t(zh = "版本号", en = "Version"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Luma for Android",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = BuildConfig.VERSION_NAME,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant),
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = L10n.t(
                        zh = "同步内容：日历事件、股票自选与两步验证账户；行情数据两端各自获取。",
                        en = "Synced: calendar events, stock watchlist, and two-factor accounts. Market data is fetched on each device.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            Text(
                text = L10n.t(
                    zh = "所有同步流量仅在你的局域网内传输，并使用配对时协商的密钥加密。",
                    en = "All sync traffic stays on your LAN and is encrypted with the key agreed during pairing.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

/**
 * 连接诊断卡：最近成功端点 / 配对初始地址 / 上次同步 / 同步错误与重试 /
 * 厂商联网权限与 macOS 本地网络提示。
 *
 * - 端点来自 [SyncSettingsStore.paired]（同步/传输成功后自动刷新 last-known-good）；
 * - 错误来自协调器 [SyncState.Error]，重试直接调用 `syncOnce()`（单飞保护，与前台同步不重复请求）；
 * - 「打开应用设置」跳系统应用详情页，方便在 OEM 的联网权限里放行 Luma。
 */
@Composable
private fun ConnectionDiagnosticsCard(
    paired: SyncSettingsStore.PairedInfo?,
    syncState: SyncState,
    onRetry: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    LumaCard(contentPadding = 16.dp) {
        Text(
            text = L10n.t(zh = "连接诊断", en = "Connection diagnostics"),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(8.dp))
        if (paired != null) {
            DiagnosticRow(
                label = L10n.t(zh = "最近成功端点", en = "Last known endpoint"),
                value = "${paired.host}:${paired.port}",
            )
            DiagnosticRow(
                label = L10n.t(zh = "配对初始地址", en = "Pairing seed"),
                value = "${paired.seedHost}:${paired.seedPort}",
            )
            DiagnosticRow(
                label = L10n.t(zh = "上次同步", en = "Last sync"),
                value = when (val state = syncState) {
                    is SyncState.Ok -> formatSyncTime(state.at)
                    SyncState.Running -> L10n.t(zh = "同步中…", en = "Syncing…")
                    is SyncState.Error -> L10n.t(zh = "同步失败", en = "Failed")
                    SyncState.Unpaired -> L10n.t(zh = "未配对", en = "Unpaired")
                    SyncState.Idle -> L10n.t(zh = "尚未同步", en = "Not synced yet")
                },
            )
        } else {
            Text(
                text = L10n.t(
                    zh = "配对后这里会显示最近成功端点与配对初始地址，便于排查连接问题。",
                    en = "Once paired, this shows the last known endpoint and the pairing seed for troubleshooting.",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val error = syncState as? SyncState.Error
        if (error != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = error.reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = L10n.t(zh = "重试同步", en = "Retry sync"))
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = L10n.t(
                zh = "连不上 Mac 时依次检查：手机与 Mac 连接同一 Wi-Fi（非访客/AP 隔离网络）、关闭 VPN、Mac 端已开启局域网同步。" +
                    "OPPO / 一加 / vivo 等机型可能默认禁止「未知来源应用」联网，请在系统「应用管理 → Luma → 联网权限 / 无线数据」中放行；" +
                    "其他厂商可在「应用联网控制」中允许 Luma 使用 WLAN。macOS 首次连接时请允许「本地网络」访问。",
                en = "If you can't reach your Mac: put both devices on the same Wi-Fi (not a guest/isolated network), " +
                    "turn VPN off, and enable LAN Sync in Luma for Mac. Some OEMs (OPPO/OnePlus/vivo and others) block " +
                    "network access for sideloaded apps by default — allow Luma to use Wi-Fi in system app/network settings " +
                    "(“App management → Luma → Network access / Wi-Fi data”). On macOS, allow Local Network access the first time.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = onOpenAppSettings,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = L10n.t(zh = "打开应用设置", en = "Open app settings"))
        }
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun formatSyncTime(atSeconds: Double): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date((atSeconds * 1000).toLong()))

/** 打开系统「应用详情」页（OPPO/一加/vivo 等的联网权限入口通常在此）。 */
private fun openAppSettings(context: Context) {
    val intent = Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}

/** 配对扫码页：CameraX + zxing 解析 luma://pair 载荷，或手动粘贴。
 *  结果原地反馈：成功短暂展示后回调 [onPaired]；失败显示原因并可重扫。 */
@Composable
fun PairingScanScreen(
    settings: SyncSettingsStore,
    onPaired: () -> Unit,
    onBack: () -> Unit,
    endpointResolver: LanEndpointResolver? = null,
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
            when (val result = pairWithMac(settings, invite, endpointResolver)) {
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
                .padding(start = 18.dp, end = 14.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LumaTopAction(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = L10n.t(zh = "返回", en = "Back"),
                onClick = onBack,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = L10n.t(zh = "扫描配对码", en = "Scan Pairing Code"),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    text = L10n.t(zh = "对准 Mac 设置页的二维码", en = "Point at the QR code on your Mac"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        resultMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = if (resultIsSuccess) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }

        if (hasCameraPermission && !manualMode) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                androidx.compose.runtime.key(attempt) {
                    QrScanArea(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(28.dp)),
                        onPayload = { payload ->
                            val invite = Pairing.parse(payload)
                            if (invite == null) {
                                resultIsSuccess = false
                                resultMessage = L10n.t(
                                    zh = "二维码不是 Luma 配对码",
                                    en = "Not a Luma pairing code",
                                )
                                attempt++
                            } else {
                                pairWith(invite)
                            }
                        },
                        onManual = { manualMode = true },
                    )
                }
                OutlinedButton(
                    onClick = { manualMode = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = L10n.t(
                            zh = "相机不可用？手动输入配对信息",
                            en = "No camera? Enter pairing info manually",
                        ),
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LumaCard(contentPadding = 14.dp) {
                    if (!hasCameraPermission) {
                        Text(
                            text = L10n.t(
                                zh = "相机权限未授予。可以重新授权，或直接粘贴 Mac 设置页展示的配对文本。",
                                en = "Camera permission was denied. Grant it again, or paste the pairing text shown on your Mac.",
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = {
                                permissionLauncher.launch(android.Manifest.permission.CAMERA)
                            },
                        ) {
                            Text(text = L10n.t(zh = "重新授权相机", en = "Grant Camera Access"))
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                    }
                    Text(
                        text = L10n.t(
                            zh = "粘贴 Mac 设置页「手动输入」展示的配对文本（地址与密钥），或完整 luma:// 链接。",
                            en = "Paste the manual pairing text (address and key) or the full luma:// link.",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    LumaTextField(
                        value = manualInput,
                        onValueChange = { manualInput = it },
                        label = L10n.t(zh = "配对文本", en = "Pairing text"),
                        minLines = 3,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = {
                            val invite = parseManualPairingText(manualInput)
                            if (invite == null) {
                                resultIsSuccess = false
                                resultMessage = L10n.t(
                                    zh = "配对文本无法识别",
                                    en = "Unrecognized pairing text",
                                )
                            } else {
                                pairWith(invite)
                            }
                        },
                        enabled = manualInput.isNotBlank() && !isPairing,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = L10n.t(zh = "配对", en = "Pair"))
                    }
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
    modifier: Modifier = Modifier,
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

    Box(modifier = modifier) {
        AndroidView(
            factory = { ctx -> PreviewView(ctx).also { view -> previewView = view } },
            modifier = Modifier.fillMaxSize(),
        )
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 18.dp),
            shape = RoundedCornerShape(50),
            color = Color(0xCC000000),
        ) {
            Text(
                text = L10n.t(zh = "将二维码放入取景框", en = "Place the QR code in view"),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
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

/** ColorOS 设置行开关：标题/说明左，开关右。 */
@Composable
private fun SettingToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

/**
 * 发起配对（QR / 手动文本格式不变）：
 *
 * - 候选顺序：按 `invite.macDeviceId` 发现（NSD）→ invite 里的初始地址；
 * - 仅网络错误（SyncException.Network）换候选；403 / 协议不兼容 / 其它协议错误不重试；
 * - 成功后 `host/port` = 实际成功的端点（last-known-good），`seed` = invite 原始地址；
 * - 全部候选网络失败时返回可操作文案（同 Wi-Fi / 关 VPN / OEM 联网权限）。
 */
internal suspend fun pairWithMac(
    settings: SyncSettingsStore,
    invite: Pairing.Invite,
    endpointResolver: LanEndpointResolver? = null,
): PairResult {
    val candidates = resolvePairingCandidates(invite, endpointResolver)
    if (candidates.isEmpty()) {
        return PairResult.Failure(LanDiscovery.noCandidateFailure())
    }
    for ((index, endpoint) in candidates.withIndex()) {
        // 预配对信息（token 为空，/v1/pair 不需要 token）；host/port 为本次尝试的端点。
        val pre = SyncSettingsStore.PairedInfo(
            host = endpoint.host,
            port = endpoint.port,
            macDeviceId = invite.macDeviceId,
            key = invite.key,
            token = "",
            myDeviceId = settings.myDeviceId,
            deviceName = settings.deviceName,
            seedHost = invite.host,
            seedPort = invite.port,
        )
        when (val result = SyncClient(pre, endpoint).pair(pre.myDeviceId, pre.deviceName, "android")) {
            is PairResult.Success -> {
                // last-known-good 用实际成功端点；seed 保留二维码/手动文本里的初始地址。
                settings.savePaired(
                    host = endpoint.host,
                    port = endpoint.port,
                    macDeviceId = invite.macDeviceId,
                    key = invite.key,
                    token = result.token,
                    seedHost = invite.host,
                    seedPort = invite.port,
                )
                LanLog.i("配对成功：${endpoint.host}:${endpoint.port}（mac=${invite.macDeviceId.take(8)}）")
                return PairResult.Success(result.token, result.macDeviceName, result.protocol)
            }
            is PairResult.Failure -> {
                val error = result.error
                if (LanDiscovery.shouldRetryNextCandidate(error)) {
                    if (index < candidates.lastIndex) {
                        LanLog.w(
                            "配对候选 ${endpoint.host}:${endpoint.port} 网络失败（${error.message}），尝试下一个"
                        )
                        continue
                    }
                    // 全部候选网络失败：给可操作文案（candidate cause 仍保留在异常与 logcat 中）。
                    return PairResult.Failure(LanDiscovery.allCandidatesFailed(candidates.size, error))
                }
                // 403 / 协议不兼容 / 其它协议错误：不换地址重试，直接返回原因。
                return result
            }
        }
    }
    return PairResult.Failure(LanDiscovery.allCandidatesFailed(candidates.size, null))
}
