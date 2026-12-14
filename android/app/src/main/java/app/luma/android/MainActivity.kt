package app.luma.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.luma.android.core.json.JsonCodec
import app.luma.android.core.l10n.L10n
import app.luma.android.core.ui.LumaBackground
import app.luma.android.core.ui.LumaPageHeader
import app.luma.android.core.ui.LumaTheme
import app.luma.android.core.ui.LumaTopAction
import app.luma.android.feature.calendar.CalendarScreen
import app.luma.android.feature.stocks.StocksScreen
import app.luma.android.feature.transfer.PendingShare
import app.luma.android.feature.transfer.ShareIntentReader
import app.luma.android.feature.twofactor.TwoFactorScreen
import app.luma.android.settings.PairingScanScreen
import app.luma.android.settings.SettingsScreen
import kotlinx.coroutines.launch

/**
 * 单 Activity 入口（契约 §5 整合层）。
 *
 * - 底部导航四页（日历 / 股票 / 两步验证 / 传输）+ 设置与配对扫码页；
 * - 页面切换使用滑动 + 淡入淡出，设置/扫码以整页转场；
 * - 收到文件的通知可带上 `EXTRA_OPEN_TRANSFER`，点击后直接切到传输页；
 * - 系统分享（ACTION_SEND / ACTION_SEND_MULTIPLE）进入后切到传输页，经现有 TransferScreen
 *   发送流程发到已配对 Mac；未配对时分享内容保留在待发送队列，配对后自动发送；
 * - 快捷设置磁贴未配对的点击可带 `EXTRA_OPEN_SETTINGS` 直达设置页；
 * - 进入前台（ON_START）自动同步一次（协议 §7），失败静默、状态在设置页可见；
 * - 前台自动同步循环按设置页开关启停。
 */
class MainActivity : ComponentActivity() {

    private var openTransferSignal by mutableStateOf(0)
    private var openSettingsSignal by mutableStateOf(0)
    private val pendingShares = mutableStateListOf<PendingShare>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            // 重建（旋转/进程回收）时恢复未发送的分享，不重新解析原 Intent，避免重复发送。
            restorePendingShares(savedInstanceState)
        } else {
            val share = ShareIntentReader.read(intent)
            if (share != null) {
                pendingShares.add(share)
                openTransferSignal = 1
            } else if (intent?.getBooleanExtra(EXTRA_OPEN_TRANSFER, false) == true) {
                openTransferSignal = 1
            }
            if (intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true) {
                openSettingsSignal = 1
            }
        }
        // Edge-to-edge：状态栏透明、图标深浅随系统暗色模式。
        // targetSdk 36 在 Android 15+ 本就强制铺到系统栏底下，这里补齐 API 26–34
        // 的一致行为，并让状态栏图标颜色与 LumaTheme 的深浅色判断保持同一来源。
        enableEdgeToEdge()
        val graph = (application as LumaApp).graph
        setContent {
            LumaTheme {
                LumaAppContent(
                    graph = graph,
                    openTransferSignal = openTransferSignal,
                    openSettingsSignal = openSettingsSignal,
                    pendingShares = pendingShares,
                    onShareConsumed = { id -> pendingShares.removeAll { it.id == id } },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val share = ShareIntentReader.read(intent)
        if (share != null) {
            pendingShares.add(share)
            openTransferSignal += 1
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_TRANSFER, false)) {
            openTransferSignal += 1
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) {
            openSettingsSignal += 1
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (pendingShares.isNotEmpty()) {
            outState.putStringArrayList(
                KEY_PENDING_SHARES,
                ArrayList(
                    pendingShares.map { JsonCodec.json.encodeToString(PendingShare.serializer(), it) },
                ),
            )
        }
    }

    private fun restorePendingShares(state: Bundle) {
        val encoded = state.getStringArrayList(KEY_PENDING_SHARES) ?: return
        for (item in encoded) {
            runCatching { JsonCodec.json.decodeFromString(PendingShare.serializer(), item) }
                .getOrNull()
                ?.let { pendingShares.add(it) }
        }
        if (pendingShares.isNotEmpty()) openTransferSignal = 1
    }

    companion object {
        /** 传输完成通知点击后打开传输页的 extra。 */
        const val EXTRA_OPEN_TRANSFER = "app.luma.android.OPEN_TRANSFER"

        /** 快捷设置磁贴未配对时打开设置页的 extra。 */
        const val EXTRA_OPEN_SETTINGS = "app.luma.android.OPEN_SETTINGS"

        private const val KEY_PENDING_SHARES = "app.luma.android.PENDING_SHARES"
    }
}

private enum class LumaScreen { Main, Settings, Scan }

/** 应用主结构：底部导航 + 设置/扫码整页转场。 */
@Composable
private fun LumaAppContent(
    graph: AppGraph,
    openTransferSignal: Int,
    openSettingsSignal: Int,
    pendingShares: List<PendingShare>,
    onShareConsumed: (String) -> Unit,
) {
    var tab by remember { mutableStateOf(HomeTab.Calendar) }
    var screen by remember { mutableStateOf(LumaScreen.Main) }
    // 详情/编辑等二级页自行绘制头部，此时隐藏大标题，避免双层标题占掉一整屏。
    var nestedPage by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // 从文件接收通知进入：直接切到传输页。
    LaunchedEffect(openTransferSignal) {
        if (openTransferSignal > 0) {
            screen = LumaScreen.Main
            tab = HomeTab.Transfer
        }
    }

    // 快捷设置磁贴未配对：直接切到设置页。
    LaunchedEffect(openSettingsSignal) {
        if (openSettingsSignal > 0) {
            screen = LumaScreen.Settings
        }
    }

    // 返回键/手势：扫码 → 设置 → 主界面。
    BackHandler(enabled = screen != LumaScreen.Main) {
        screen = if (screen == LumaScreen.Scan) LumaScreen.Settings else LumaScreen.Main
    }

    // 配对成功链路：起传输服务 → 立即同步一次（信封带上 transferPort，Mac 即刻可见）。
    fun handlePaired() {
        graph.transferServer.start()
        scope.launch { graph.syncCoordinator.syncOnce() }
    }

    // 进入前台自动同步（协议 §7）：按开关启停循环，并单次触发。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, graph) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) {
                graph.syncCoordinator.enableAutoForeground(graph.settings.autoSyncEnabled)
                scope.launch { graph.syncCoordinator.syncOnce() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LumaBackground(modifier = Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = screen,
            transitionSpec = {
                val forward = targetState.ordinal > initialState.ordinal
                (
                    slideInHorizontally(
                        animationSpec = tween(280, easing = FastOutSlowInEasing),
                    ) { fullWidth -> if (forward) fullWidth / 6 else -fullWidth / 6 } +
                        fadeIn(tween(220))
                    ) togetherWith (
                    slideOutHorizontally(
                        animationSpec = tween(220, easing = FastOutSlowInEasing),
                    ) { fullWidth -> if (forward) -fullWidth / 8 else fullWidth / 8 } +
                        fadeOut(tween(160))
                    )
            },
            label = "screen",
        ) { target ->
            when (target) {
                LumaScreen.Main -> MainTabs(
                    graph = graph,
                    tab = tab,
                    nestedPage = nestedPage,
                    onNestedPageChange = { nestedPage = it },
                    onSelectTab = {
                        tab = it
                        nestedPage = false
                    },
                    onOpenSettings = { screen = LumaScreen.Settings },
                    pendingShares = pendingShares,
                    onShareConsumed = onShareConsumed,
                )

                LumaScreen.Settings -> SettingsScreen(
                    coordinator = graph.syncCoordinator,
                    settings = graph.settings,
                    twofactorSettings = graph.twofactorSettings,
                    onScanPairing = { screen = LumaScreen.Scan },
                    modifier = Modifier.fillMaxSize(),
                    onBack = { screen = LumaScreen.Main },
                    onPaired = { handlePaired() },
                    endpointResolver = graph.lanEndpointResolver,
                )

                LumaScreen.Scan -> PairingScanScreen(
                    settings = graph.settings,
                    onPaired = {
                        screen = LumaScreen.Settings
                        handlePaired()
                    },
                    onBack = { screen = LumaScreen.Settings },
                    endpointResolver = graph.lanEndpointResolver,
                )
            }
        }
    }
}

/** 底部导航主界面：大标题头部 + 四页 + 悬浮胶囊导航。 */
@Composable
private fun MainTabs(
    graph: AppGraph,
    tab: HomeTab,
    onSelectTab: (HomeTab) -> Unit,
    onOpenSettings: () -> Unit,
    nestedPage: Boolean = false,
    onNestedPageChange: (Boolean) -> Unit = {},
    pendingShares: List<PendingShare> = emptyList(),
    onShareConsumed: (String) -> Unit = {},
) {
    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            if (!nestedPage) {
                LumaPageHeader(
                    title = tab.title(),
                    subtitle = tab.subtitle(),
                    modifier = Modifier.statusBarsPadding(),
                    actions = {
                        LumaTopAction(
                            icon = Icons.Filled.Settings,
                            contentDescription = L10n.t(zh = "设置", en = "Settings"),
                            onClick = onOpenSettings,
                        )
                    },
                )
            }
        },
        bottomBar = {
            if (!nestedPage) {
                LumaBottomBar(tab = tab, onSelectTab = onSelectTab)
            }
        },
    ) { padding ->
        AnimatedContent(
            targetState = tab,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            transitionSpec = {
                val forward = targetState.ordinal > initialState.ordinal
                (
                    slideInHorizontally(
                        animationSpec = tween(300, easing = FastOutSlowInEasing),
                    ) { fullWidth -> if (forward) fullWidth / 7 else -fullWidth / 7 } +
                        fadeIn(tween(240))
                    ) togetherWith (
                    slideOutHorizontally(
                        animationSpec = tween(220, easing = FastOutSlowInEasing),
                    ) { fullWidth -> if (forward) -fullWidth / 9 else fullWidth / 9 } +
                        fadeOut(tween(150))
                    )
            },
            label = "tab",
        ) { target ->
            when (target) {
                HomeTab.Calendar -> CalendarScreen(
                    store = graph.calendarStore,
                    onNestedPageChange = onNestedPageChange,
                )
                HomeTab.Stocks -> StocksScreen(
                    store = graph.stocksStore,
                    colorThemeStore = graph.stocksColorThemeStore,
                    dataSourceStore = graph.stocksDataSourceStore,
                    onNestedPageChange = onNestedPageChange,
                )
                HomeTab.TwoFactor -> TwoFactorScreen(
                    store = graph.twofactorStore,
                    prefs = graph.twofactorPrefs,
                    onNestedPageChange = onNestedPageChange,
                )
                HomeTab.Transfer -> app.luma.android.feature.transfer.TransferScreen(
                    settings = graph.settings,
                    server = graph.transferServer,
                    store = graph.transferStore,
                    endpointResolver = graph.lanEndpointResolver,
                    pendingShares = pendingShares,
                    onShareConsumed = onShareConsumed,
                    onOpenSettings = onOpenSettings,
                )
            }
        }
    }
}

/**
 * 悬浮胶囊导航（ColorOS 文件管理底部同款）：
 * 白底大圆角、无描边、选中项纯黑、未选中浅灰，图标随选中轻微放大。
 */
@Composable
private fun LumaBottomBar(tab: HomeTab, onSelectTab: (HomeTab) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 10.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                HomeTab.entries.forEach { item ->
                    val selected = item == tab
                    val tint by animateColorAsState(
                        targetValue = if (selected) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                        },
                        animationSpec = tween(220),
                        label = "navTint",
                    )
                    val iconScale by animateFloatAsState(
                        targetValue = if (selected) 1.08f else 1f,
                        animationSpec = tween(220, easing = FastOutSlowInEasing),
                        label = "navScale",
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 2.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .clickable { onSelectTab(item) }
                            .padding(vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.title(),
                            modifier = Modifier
                                .size(22.dp)
                                .scale(iconScale),
                            tint = tint,
                        )
                        Text(
                            text = item.title(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = tint,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** 底部导航页。文案在组合内取值，跟随系统语言。 */
private enum class HomeTab(val icon: ImageVector) {
    Calendar(Icons.Filled.DateRange),
    Stocks(Icons.Filled.Star),
    TwoFactor(Icons.Filled.Lock),
    Transfer(Icons.Filled.Share),
}

private fun HomeTab.title(): String = when (this) {
    HomeTab.Calendar -> L10n.t(zh = "日历", en = "Calendar")
    HomeTab.Stocks -> L10n.t(zh = "股票", en = "Stocks")
    HomeTab.TwoFactor -> L10n.t(zh = "验证", en = "2FA")
    HomeTab.Transfer -> L10n.t(zh = "传输", en = "Files")
}

private fun HomeTab.subtitle(): String = when (this) {
    HomeTab.Calendar -> L10n.t(zh = "本地事件与提醒", en = "Local events and reminders")
    HomeTab.Stocks -> L10n.t(zh = "自选行情与走势", en = "Watchlist quotes and charts")
    HomeTab.TwoFactor -> L10n.t(zh = "TOTP 动态口令", en = "TOTP codes")
    HomeTab.Transfer -> L10n.t(zh = "与已配对 Mac 互传文件", en = "Files with your paired Mac")
}
