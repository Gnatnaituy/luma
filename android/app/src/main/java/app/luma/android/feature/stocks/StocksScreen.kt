package app.luma.android.feature.stocks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.luma.android.R
import app.luma.android.core.l10n.Language
import app.luma.android.core.l10n.L10n
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material.icons.filled.Star
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import app.luma.android.core.ui.LumaCard
import app.luma.android.core.ui.LumaEmptyState
import app.luma.android.core.ui.LumaGroupCard
import app.luma.android.core.ui.LumaLetterTile
import app.luma.android.core.ui.LumaPalette
import app.luma.android.core.ui.LumaSearchField
import app.luma.android.core.ui.LumaSectionHeader
import app.luma.android.core.ui.LumaTopAction
import kotlin.math.absoluteValue

/**
 * 股票功能 UI 状态编排（快照/图表缓存只进内存，不进同步、不进 watchlist 文件）。
 * 逻辑对齐 Mac 端 `StockStore`：自动模式下自动补基本面、刷新并发 4、
 * 图表缓存按 数据源:代码 维度失效。
 */
internal class StocksModel(
    private val store: StockStore,
    private val colorThemeStore: StockColorThemeStore,
    private val dataSourceStore: StockDataSourceStore,
    private val api: StockApi = StockApi(),
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {

    private val snapshots = LinkedHashMap<String, StockSnapshot>()
    private val chartCache = HashMap<String, MutableMap<StockChartPeriod, List<StockPoint>>>()
    private var chartRequestId = 0

    var records by mutableStateOf<List<StockSnapshot>>(emptyList())
        private set
    var selectedSymbol by mutableStateOf<String?>(null)
    var isLoading by mutableStateOf(false)
        private set
    var isRefreshingAll by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf("")
    var refreshSummary by mutableStateOf<Pair<Int, Int>?>(null)
    var colorTheme by mutableStateOf(colorThemeStore.value)
        private set
    var dataSource by mutableStateOf(dataSourceStore.value)
        private set
    var chartPoints by mutableStateOf<List<StockPoint>>(emptyList())
        private set
    var chartPeriod by mutableStateOf(StockChartPeriod.DEFAULT_SELECTION)
        private set
    var isLoadingChart by mutableStateOf(false)
        private set
    var chartErrorMessage by mutableStateOf("")

    val isBusy: Boolean get() = isLoading || isRefreshingAll

    val selected: StockSnapshot?
        get() = records.firstOrNull { it.symbol == selectedSymbol } ?: records.firstOrNull()

    init {
        store.onWatchlistChange = { publish() }
        colorThemeStore.onValueChange = { theme -> colorTheme = theme }
        dataSourceStore.onValueChange = { source ->
            dataSource = source
            invalidateAllCharts()
        }
        publish()
    }

    fun select(symbol: String) {
        if (records.none { it.symbol == symbol }) return
        selectedSymbol = symbol
        chartPoints = emptyList()
        chartErrorMessage = ""
    }

    /** 输入代码（或搜索建议的 symbol）→ 拉行情 → 入列。 */
    suspend fun query(input: String) {
        if (isBusy) return
        val symbol = try {
            StockSymbolParser.parse(input)
        } catch (e: StockSymbolException) {
            errorMessage = e.message ?: ""
            return
        }
        isLoading = true
        errorMessage = ""
        refreshSummary = null
        try {
            val snapshot = api.fetchQuote(symbol, dataSource, nowSeconds())
            applySnapshot(snapshot)
            fillFundamentals(snapshot)
        } catch (e: Exception) {
            errorMessage = e.message ?: ""
        } finally {
            isLoading = false
        }
    }

    suspend fun refreshSelected() {
        val current = selected ?: return
        invalidateChart(current.symbol)
        query(current.symbol)
    }

    /** 全部刷新：并发 4 拉取，已有标的保留基本面，失败计数进 refreshSummary。 */
    suspend fun refreshAll() {
        if (isBusy || records.isEmpty()) return
        val symbols = records.map { it.symbol }
        val source = dataSource
        isRefreshingAll = true
        errorMessage = ""
        refreshSummary = null
        var failures = 0
        try {
            val results = coroutineScope {
                val semaphore = Semaphore(REFRESH_CONCURRENCY)
                symbols.map { symbolValue ->
                    async {
                        val symbol = StockSymbolParser.parseOrNull(symbolValue) ?: return@async null
                        semaphore.withPermit {
                            try {
                                api.fetchQuote(symbol, source, nowSeconds())
                            } catch (e: Exception) {
                                null
                            }
                        }
                    }
                }.map { it.await() }
            }
            for (snapshot in results) {
                if (snapshot == null) {
                    failures++
                    continue
                }
                applySnapshot(snapshot, selectAfter = false)
                fillFundamentals(snapshot)
            }
        } finally {
            isRefreshingAll = false
        }
        if (failures > 0) refreshSummary = symbols.size to failures
    }

    fun remove(symbol: String) {
        snapshots.remove(symbol)
        store.remove(symbol)
        invalidateChart(symbol)
        if (selectedSymbol == symbol) {
            selectedSymbol = store.entries().firstOrNull()?.symbol
            chartPoints = emptyList()
        }
        publish()
    }

    /** 写入配色偏好（StockColorThemeStore 持久化 + 同步写戳）。 */
    fun updateColorTheme(theme: StockColorTheme) {
        colorThemeStore.setValue(theme)
    }

    /** 写入数据源偏好（StockDataSourceStore 持久化 + 同步写戳；图表缓存随 onValueChange 失效）。 */
    fun updateDataSource(source: StockDataSource) {
        dataSourceStore.setValue(source)
    }

    /** 详情页走势数据：当前周期缓存 → 日K 回退到快照自带近 30 根 → 空。 */
    fun pointsFor(period: StockChartPeriod, snapshot: StockSnapshot): List<StockPoint> {
        if (chartPeriod == period && chartPoints.isNotEmpty()) return chartPoints
        return if (period == StockChartPeriod.DAILY) snapshot.points else emptyList()
    }

    suspend fun loadChart(snapshot: StockSnapshot, period: StockChartPeriod, force: Boolean = false) {
        if (chartPeriod != period) chartPoints = emptyList()
        chartPeriod = period
        chartErrorMessage = ""
        val source = dataSource
        val cacheKey = "${source.raw}:${snapshot.symbol}"
        if (!force) {
            chartCache[cacheKey]?.get(period)?.let {
                chartPoints = it
                return
            }
        }

        val requestId = ++chartRequestId
        isLoadingChart = true
        try {
            val symbol = StockSymbolParser.parse(snapshot.symbol)
            val points = api.fetchChartPoints(symbol, period, source)
            chartCache.getOrPut(cacheKey) { mutableMapOf() }[period] = points
            if (chartRequestId == requestId && selectedSymbol == snapshot.symbol && chartPeriod == period) {
                chartPoints = points
            }
        } catch (e: Exception) {
            if (chartRequestId == requestId) {
                chartPoints = emptyList()
                chartErrorMessage = e.message ?: ""
            }
        } finally {
            if (chartRequestId == requestId) isLoadingChart = false
        }
    }

    suspend fun search(query: String): List<StockSearchResult> = try {
        api.search(query)
    } catch (e: Exception) {
        emptyList()
    }

    private suspend fun applySnapshot(snapshot: StockSnapshot, selectAfter: Boolean = true) {
        val merged = preserveFundamentals(snapshot)
        snapshots[merged.symbol] = merged
        store.upsert(
            StockWatchlistEntry(
                symbol = merged.symbol,
                providerCode = merged.providerCode,
                name = merged.name,
                marketName = merged.marketName,
                currency = merged.currency,
            )
        )
        invalidateChart(merged.symbol)
        if (selectAfter) selectedSymbol = merged.symbol
        publish()
    }

    /** 非 eastMoney 源拉到的快照缺基本面时，自动补一次东方财富基本面。 */
    private suspend fun fillFundamentals(snapshot: StockSnapshot) {
        if (dataSource == StockDataSource.EAST_MONEY) return
        if (snapshot.totalMarketValue != null || snapshot.circulatingMarketValue != null ||
            snapshot.priceEarningsRatio != null || snapshot.industry != null
        ) {
            return
        }
        val symbol = StockSymbolParser.parseOrNull(snapshot.symbol) ?: return
        val fetched = try {
            api.fetchFundamentals(symbol)
        } catch (e: Exception) {
            null
        } ?: return
        val existing = snapshots[snapshot.symbol] ?: return
        snapshots[snapshot.symbol] = existing.copy(
            totalMarketValue = fetched.totalMarketValue ?: existing.totalMarketValue,
            circulatingMarketValue = fetched.circulatingMarketValue ?: existing.circulatingMarketValue,
            priceEarningsRatio = fetched.priceEarningsRatio ?: existing.priceEarningsRatio,
            industry = fetched.industry ?: existing.industry,
        )
        publish()
    }

    private fun preserveFundamentals(snapshot: StockSnapshot): StockSnapshot {
        val existing = snapshots[snapshot.symbol] ?: return snapshot
        return snapshot.copy(
            totalMarketValue = snapshot.totalMarketValue ?: existing.totalMarketValue,
            circulatingMarketValue = snapshot.circulatingMarketValue ?: existing.circulatingMarketValue,
            priceEarningsRatio = snapshot.priceEarningsRatio ?: existing.priceEarningsRatio,
            industry = snapshot.industry ?: existing.industry,
        )
    }

    private fun publish() {
        records = store.entries().map { snapshots[it.symbol] ?: it.placeholderSnapshot() }
        val alive = records.map { it.symbol }.toSet()
        if (selectedSymbol == null || selectedSymbol !in alive) {
            selectedSymbol = records.firstOrNull()?.symbol
            if (chartPoints.isNotEmpty()) chartPoints = emptyList()
        }
    }

    private fun invalidateChart(symbol: String) {
        chartCache.keys.filter { it.endsWith(":$symbol") }.forEach { chartCache.remove(it) }
        if (selectedSymbol == symbol) chartPoints = emptyList()
    }

    private fun invalidateAllCharts() {
        chartCache.clear()
        chartPoints = emptyList()
        chartErrorMessage = ""
    }

    private companion object {
        const val REFRESH_CONCURRENCY = 4
    }
}

/**
 * 股票功能入口：自选列表 → 详情 → 添加/删除。
 *
 * 整合层接线示例：
 * ```
 * StocksScreen(
 *     store = StockStore(context),
 *     colorThemeStore = StockColorThemeStore(context),
 *     dataSourceStore = StockDataSourceStore(context),
 * )
 * ```
 */
// ---------------------------------------------------------------- 列表页

@Composable
fun StocksScreen(
    store: StockStore,
    colorThemeStore: StockColorThemeStore,
    dataSourceStore: StockDataSourceStore,
    modifier: Modifier = Modifier,
    onNestedPageChange: (Boolean) -> Unit = {},
) {
    val model = remember(store, colorThemeStore, dataSourceStore) {
        StocksModel(store, colorThemeStore, dataSourceStore, StockApi())
    }
    var detailOpen by remember { mutableStateOf(false) }

    // 进入页面自动拉一次行情（同步只带元数据，快照各端自取）。
    LaunchedEffect(Unit) { model.refreshAll() }

    LaunchedEffect(detailOpen) { onNestedPageChange(detailOpen) }

    val selected = model.selected
    BackHandler(enabled = detailOpen) { detailOpen = false }
    if (detailOpen && selected != null) {
        StockDetailScreen(model = model, snapshot = selected, onBack = { detailOpen = false })
        return
    }

    val quoted = model.records.filter { it.fetchedAt > 0.0 }
    val rising = quoted.count { it.isRising }
    val falling = quoted.size - rising
    val latestUpdate = quoted.mapNotNull { it.fetchedAt.takeIf { at -> at > 0.0 } }.maxOrNull()

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item { StockToolbar(model = model) }

        if (model.records.isEmpty()) {
            item {
                LumaCard(contentPadding = 4.dp) {
                    LumaEmptyState(
                        icon = Icons.Filled.Star,
                        iconColor = LumaPalette.Amber,
                        title = stringResource(R.string.stocks_empty_title),
                        message = stringResource(R.string.stocks_empty_hint),
                    )
                }
            }
        } else {
            item {
                StockPulseRow(
                    count = model.records.size,
                    hasQuotes = quoted.isNotEmpty(),
                    rising = rising,
                    falling = falling,
                    risingColor = StockStyle.risingColor(model.colorTheme),
                    fallingColor = StockStyle.fallingColor(model.colorTheme),
                    latestUpdate = latestUpdate,
                    colorTheme = model.colorTheme,
                )
            }
            item {
                LumaSectionHeader(
                    title = stringResource(R.string.stocks_watchlist_title),
                    action = {
                        Text(
                            text = L10n.t(
                                zh = "${model.records.size} 只",
                                en = "${model.records.size}",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }
            item {
                LumaGroupCard {
                    model.records.forEachIndexed { index, stock ->
                        StockListRow(
                            stock = stock,
                            colorTheme = model.colorTheme,
                            showDivider = index != model.records.lastIndex,
                            onClick = {
                                model.select(stock.symbol)
                                detailOpen = true
                            },
                        )
                    }
                }
            }
            item {
                Text(
                    text = stringResource(R.string.stocks_data_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}

/** 搜索框 + 刷新/偏好按钮 + 搜索建议。 */
@Composable
private fun StockToolbar(model: StocksModel) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var suggestions by remember { mutableStateOf<List<StockSearchResult>>(emptyList()) }
    var pickerOpen by remember { mutableStateOf(false) }

    LaunchedEffect(query) {
        val value = query.trim()
        if (value.isEmpty()) {
            suggestions = emptyList()
            return@LaunchedEffect
        }
        delay(SUGGESTION_DEBOUNCE_MILLIS)
        suggestions = model.search(value)
    }

    fun performAdd(target: String) {
        scope.launch {
            model.query(target)
            if (model.errorMessage.isEmpty()) {
                query = ""
                suggestions = emptyList()
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LumaSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.stocks_symbol_or_name),
                modifier = Modifier.weight(1f),
                trailing = {
                    if (model.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        IconButton(
                            onClick = {
                                performAdd(suggestions.firstOrNull()?.symbol ?: query)
                            },
                            enabled = query.isNotBlank() && !model.isBusy,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = stringResource(R.string.stocks_action_add),
                                tint = if (query.isNotBlank() && !model.isBusy) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                },
                            )
                        }
                    }
                },
            )
            LumaTopAction(
                icon = Icons.Filled.Refresh,
                contentDescription = stringResource(R.string.stocks_action_refresh_all),
                onClick = { scope.launch { model.refreshAll() } },
                enabled = !model.isBusy,
            )
            Box {
                LumaTopAction(
                    icon = Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.stocks_theme_title),
                    onClick = { pickerOpen = true },
                )
                StockPreferenceMenu(
                    expanded = pickerOpen,
                    onDismiss = { pickerOpen = false },
                    colorTheme = model.colorTheme,
                    dataSource = model.dataSource,
                    onColorTheme = { theme ->
                        model.updateColorTheme(theme)
                        pickerOpen = false
                    },
                    onDataSource = { source ->
                        model.updateDataSource(source)
                        pickerOpen = false
                    },
                )
            }
        }

        if (model.errorMessage.isNotEmpty()) {
            Text(
                text = model.errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
        model.refreshSummary?.let { (total, failures) ->
            Text(
                text = stringResource(R.string.stocks_refresh_partial, total, total - failures, failures),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        if (suggestions.isNotEmpty()) {
            LumaGroupCard {
                val shown = suggestions.take(SUGGESTION_DISPLAY_LIMIT)
                shown.forEachIndexed { index, suggestion ->
                    SuggestionRow(
                        suggestion = suggestion,
                        showDivider = index != shown.lastIndex,
                        onClick = { performAdd(suggestion.symbol) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SuggestionRow(
    suggestion: StockSearchResult,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LumaLetterTile(
                letter = suggestion.name.take(1).ifBlank { suggestion.symbol.take(1) },
                container = tileColorFor(suggestion.symbol),
                size = 40.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = suggestion.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${suggestion.symbol} · ${localizedMarket(suggestion.market)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 72.dp, end = 18.dp)
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

/** 两张并排统计卡：自选数量 + 今日涨跌。 */
@Composable
private fun StockPulseRow(
    count: Int,
    hasQuotes: Boolean,
    rising: Int,
    falling: Int,
    risingColor: Color,
    fallingColor: Color,
    latestUpdate: Double?,
    colorTheme: StockColorTheme,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(138.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LumaCard(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            contentPadding = 16.dp,
        ) {
            Text(
                text = stringResource(R.string.stocks_watchlist_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.stocks_unit_share),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 7.dp),
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = if (latestUpdate != null) {
                    stringResource(R.string.stocks_updated_at, formatFetchedAt(latestUpdate))
                } else {
                    stringResource(R.string.stocks_pending)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        LumaCard(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            contentPadding = 16.dp,
        ) {
            Text(
                text = stringResource(R.string.stocks_pulse_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                Column {
                    Text(
                        text = if (hasQuotes) rising.toString() else "0",
                        fontSize = 28.sp,
                        lineHeight = 34.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = if (hasQuotes) {
                            risingColor
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Text(
                        text = stringResource(R.string.stocks_rise_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column {
                    Text(
                        text = if (hasQuotes) falling.toString() else "0",
                        fontSize = 28.sp,
                        lineHeight = 34.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = if (hasQuotes) {
                            fallingColor
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Text(
                        text = stringResource(R.string.stocks_fall_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = stringResource(
                    if (colorTheme == StockColorTheme.GREEN_UP_RED_DOWN) {
                        R.string.stocks_theme_green_up
                    } else {
                        R.string.stocks_theme_red_up
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 自选行：彩块首字 + 名称/代码 + 现价/涨跌胶囊。 */
@Composable
private fun StockListRow(
    stock: StockSnapshot,
    colorTheme: StockColorTheme,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    val priceColor = if (stock.fetchedAt > 0) {
        StockStyle.color(colorTheme, stock.isRising)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LumaLetterTile(
                letter = stock.name.take(1).ifBlank { stock.symbol.take(1) },
                container = tileColorFor(stock.symbol),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stock.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "${stock.symbol} · ${localizedMarket(stock.marketName)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = if (stock.fetchedAt > 0) {
                        StockFormat.price(stock.price)
                    } else {
                        "—"
                    },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = priceColor,
                    maxLines = 1,
                )
                if (stock.fetchedAt > 0) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(priceColor.copy(alpha = 0.10f))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = StockFormat.signedPercent(stock.changePercent),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = priceColor,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 76.dp, end = 18.dp)
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

/** 代码 → 稳定色块颜色（不随刷新跳变）。 */
private fun tileColorFor(key: String): Color {
    val palette = listOf(
        LumaPalette.Accent,
        LumaPalette.Purple,
        LumaPalette.Orange,
        LumaPalette.Green,
        LumaPalette.Cyan,
        LumaPalette.Pink,
        LumaPalette.Brown,
    )
    return palette[(key.hashCode().toLong().absoluteValue % palette.size).toInt()]
}

// ---------------------------------------------------------------- 详情页

/** 详情页：价格主卡 + 走势卡 + 指标卡。 */
@Composable
private fun StockDetailScreen(
    model: StocksModel,
    snapshot: StockSnapshot,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var selectedPeriod by remember(snapshot.symbol) {
        mutableStateOf(StockChartPeriod.DEFAULT_SELECTION)
    }

    LaunchedEffect(snapshot.symbol, selectedPeriod, model.dataSource) {
        model.loadChart(snapshot, selectedPeriod)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LumaTopAction(
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.stocks_action_back),
                    onClick = onBack,
                )
                Spacer(modifier = Modifier.weight(1f))
                LumaTopAction(
                    icon = Icons.Filled.Refresh,
                    contentDescription = stringResource(R.string.stocks_action_refresh),
                    enabled = !model.isBusy && !model.isLoadingChart,
                    onClick = {
                        scope.launch {
                            model.refreshSelected()
                            model.selected?.let {
                                model.loadChart(it, selectedPeriod, force = true)
                            }
                        }
                    },
                )
                LumaTopAction(
                    icon = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.stocks_action_remove),
                    tint = MaterialTheme.colorScheme.error,
                    onClick = {
                        model.remove(snapshot.symbol)
                        onBack()
                    },
                )
            }
        }

        item { StockPriceCard(snapshot = snapshot, colorTheme = model.colorTheme) }
        item {
            StockChartCard(
                model = model,
                snapshot = snapshot,
                selectedPeriod = selectedPeriod,
                onPeriodSelect = { selectedPeriod = it },
            )
        }
        item {
            StockMetricsCard(
                snapshot = snapshot,
                periodChangePercent = periodChangePercentFor(model, snapshot, selectedPeriod),
            )
        }
        item { StockDetailFooter(dataSource = model.dataSource) }
    }
}

/** 行情时间戳（yyyyMMddHHmmss）→ 12-11 16:14:24；非标准格式原样返回。 */
private fun formatQuoteTime(raw: String): String {
    if (raw.length != 14 || raw.any { !it.isDigit() }) return raw
    return raw.substring(4, 6) + "-" + raw.substring(6, 8) + " " +
        raw.substring(8, 10) + ":" + raw.substring(10, 12) + ":" + raw.substring(12, 14)
}

private fun periodChangePercentFor(
    model: StocksModel,
    snapshot: StockSnapshot,
    period: StockChartPeriod,
): Double? {
    val points = model.pointsFor(period, snapshot)
    val first = points.firstOrNull()?.close ?: return null
    val last = points.lastOrNull()?.close ?: return null
    if (first == 0.0) return null
    return (last - first) / first * 100
}

/** 价格主卡：名称、现价、涨跌胶囊、日内区间与刷新年月。 */
@Composable
private fun StockPriceCard(snapshot: StockSnapshot, colorTheme: StockColorTheme) {
    val tint = if (snapshot.fetchedAt > 0) {
        StockStyle.color(colorTheme, snapshot.isRising)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    LumaCard(contentPadding = 20.dp) {
        Row(verticalAlignment = Alignment.Top) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = snapshot.name,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "${snapshot.symbol} · ${localizedMarket(snapshot.marketName)} · ${snapshot.currency}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(tint.copy(alpha = 0.10f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = StockFormat.signedChangeAndPercent(snapshot.change, snapshot.changePercent),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = tint,
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = StockFormat.price(snapshot.price),
            fontSize = 42.sp,
            lineHeight = 48.sp,
            fontWeight = FontWeight.ExtraBold,
            color = tint,
        )
        Spacer(modifier = Modifier.height(18.dp))
        DayRangeBar(snapshot = snapshot, color = tint)
        Spacer(modifier = Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.stocks_day_range_low, StockFormat.price(snapshot.low)),
                fontSize = 10.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = stringResource(R.string.stocks_day_range_current, StockFormat.price(snapshot.price)),
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = stringResource(R.string.stocks_day_range_high, StockFormat.price(snapshot.high)),
                fontSize = 10.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = if (snapshot.quoteTime.isEmpty()) {
                    stringResource(R.string.stocks_quote_time_empty)
                } else {
                    stringResource(R.string.stocks_quote_time, formatQuoteTime(snapshot.quoteTime))
                },
                fontSize = 10.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (snapshot.fetchedAt > 0) {
                Text(
                    text = stringResource(R.string.stocks_updated_at, formatFetchedAt(snapshot.fetchedAt)),
                    fontSize = 10.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DayRangeBar(snapshot: StockSnapshot, color: Color) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp),
    ) {
        val position = (snapshot.dayPosition ?: 0.5).toFloat()
        val width = maxWidth
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .align(Alignment.CenterStart)
                .background(
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f),
                    shape = RoundedCornerShape(50),
                ),
        )
        Box(
            modifier = Modifier
                .width(width * position)
                .height(8.dp)
                .align(Alignment.CenterStart)
                .background(color = color.copy(alpha = 0.55f), shape = RoundedCornerShape(50)),
        )
        Box(
            modifier = Modifier
                .size(10.dp)
                .align(Alignment.CenterStart)
                .offset(x = (width * position - 5.dp).coerceIn(0.dp, width - 10.dp))
                .background(color = color, shape = CircleShape),
        )
    }
}

/** 走势卡：周期切换 + 折线/蜡烛图 + 轴标。 */
@Composable
private fun StockChartCard(
    model: StocksModel,
    snapshot: StockSnapshot,
    selectedPeriod: StockChartPeriod,
    onPeriodSelect: (StockChartPeriod) -> Unit,
) {
    val points = model.pointsFor(selectedPeriod, snapshot)
    val periodChange = periodChangePercentFor(model, snapshot, selectedPeriod)
    val periodHigh = points.mapNotNull { it.high ?: it.close }.maxOrNull()
    val periodLow = points.mapNotNull { it.high ?: it.close }.minOrNull()

    LumaCard(contentPadding = 18.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.stocks_chart_title, periodTitle(selectedPeriod)),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.stocks_chart_points, points.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (periodChange != null) {
                Text(
                    text = stringResource(
                        R.string.stocks_chart_period_change,
                        StockFormat.signedPercent(periodChange),
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = StockStyle.color(model.colorTheme, periodChange >= 0),
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        StockPeriodSelector(selected = selectedPeriod, onSelect = onPeriodSelect)
        Spacer(modifier = Modifier.height(14.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(CHART_HEIGHT),
            contentAlignment = Alignment.Center,
        ) {
            StockChart(
                points = points,
                period = selectedPeriod,
                rising = (periodChange ?: snapshot.changePercent) >= 0,
                colorTheme = model.colorTheme,
                modifier = Modifier.fillMaxSize(),
            )
            if (model.isLoadingChart) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            }
        }
        if (model.chartErrorMessage.isNotEmpty()) {
            Text(
                text = model.chartErrorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 6.dp),
            )
        } else if (selectedPeriod == StockChartPeriod.INTRADAY && points.isNotEmpty()) {
            Row(modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)) {
                Text("09:15", style = timeLabelStyle())
                Spacer(modifier = Modifier.weight(1f))
                Text("11:30 / 13:00", style = timeLabelStyle())
                Spacer(modifier = Modifier.weight(1f))
                Text("15:30", style = timeLabelStyle())
            }
        } else if (points.size >= 2) {
            Row(modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)) {
                Text(chartDateLabel(selectedPeriod, points.first().date), style = timeLabelStyle())
                Spacer(modifier = Modifier.weight(1f))
                if (periodLow != null && periodHigh != null) {
                    Text(
                        text = stringResource(
                            R.string.stocks_chart_low_high,
                            StockFormat.price(periodLow),
                            StockFormat.price(periodHigh),
                        ),
                        style = timeLabelStyle(),
                    )
                    Spacer(modifier = Modifier.weight(1f))
                }
                Text(chartDateLabel(selectedPeriod, points.last().date), style = timeLabelStyle())
            }
        }
    }
}

@Composable
private fun timeLabelStyle() = MaterialTheme.typography.labelSmall.copy(
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun StockPeriodSelector(
    selected: StockChartPeriod,
    onSelect: (StockChartPeriod) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(14.dp),
            )
            .padding(3.dp),
    ) {
        for (period in StockChartPeriod.entries) {
            val isSelected = period == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    )
                    .clickable { onSelect(period) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = periodTitle(period),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun periodTitle(period: StockChartPeriod): String = stringResource(
    when (period) {
        StockChartPeriod.INTRADAY -> R.string.stocks_period_intraday
        StockChartPeriod.FIVE_DAY -> R.string.stocks_period_five_day
        StockChartPeriod.DAILY -> R.string.stocks_period_daily
        StockChartPeriod.WEEKLY -> R.string.stocks_period_weekly
        StockChartPeriod.MONTHLY -> R.string.stocks_period_monthly
    },
)

private fun chartDateLabel(period: StockChartPeriod, value: String): String = when (period) {
    StockChartPeriod.INTRADAY -> value.takeLast(4)
    StockChartPeriod.FIVE_DAY -> value.take(8)
    else -> value.take(10)
}

/** 指标卡：三列网格，只留文字层级，不再堆灰色小方块。 */
@Composable
private fun StockMetricsCard(snapshot: StockSnapshot, periodChangePercent: Double?) {
    val metrics = listOf(
        Metric(stringResource(R.string.stocks_metric_open), StockFormat.price(snapshot.open)),
        Metric(stringResource(R.string.stocks_metric_high), StockFormat.price(snapshot.high)),
        Metric(stringResource(R.string.stocks_metric_low), StockFormat.price(snapshot.low)),
        Metric(stringResource(R.string.stocks_metric_prev_close), StockFormat.price(snapshot.previousClose)),
        Metric(stringResource(R.string.stocks_metric_volume), StockFormat.compactVolume(snapshot.volume)),
        Metric(stringResource(R.string.stocks_metric_amplitude), StockFormat.percent(snapshot.amplitudePercent)),
        Metric(
            stringResource(R.string.stocks_metric_open_change),
            StockFormat.signedPercent(snapshot.openChangePercent),
        ),
        Metric(
            stringResource(R.string.stocks_metric_period_change),
            periodChangePercent?.let { StockFormat.signedPercent(it) } ?: "—",
        ),
        Metric(
            stringResource(R.string.stocks_metric_market_cap),
            StockFormat.marketValue(snapshot.totalMarketValue, snapshot.currency),
        ),
        Metric(
            stringResource(R.string.stocks_metric_float_cap),
            StockFormat.marketValue(snapshot.circulatingMarketValue, snapshot.currency),
        ),
        Metric(
            stringResource(R.string.stocks_metric_pe),
            snapshot.priceEarningsRatio?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
        ),
        Metric(stringResource(R.string.stocks_metric_industry), snapshot.industry ?: "—"),
    )

    LumaCard(contentPadding = 18.dp) {
        Text(
            text = stringResource(R.string.stocks_metrics_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(14.dp))
        metrics.chunked(METRIC_COLUMNS).forEachIndexed { index, row ->
            if (index > 0) Spacer(modifier = Modifier.height(14.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                row.forEach { metric ->
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = metric.title,
                            fontSize = 10.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = metric.value,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                repeat(METRIC_COLUMNS - row.size) { Spacer(modifier = Modifier.weight(1f)) }
            }
        }
    }
}

private data class Metric(val title: String, val value: String)

@Composable
private fun StockDetailFooter(dataSource: StockDataSource) {
    Column(
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        Text(
            text = stringResource(R.string.stocks_source_label, dataSourceTitle(dataSource)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.stocks_data_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun dataSourceTitle(source: StockDataSource): String = stringResource(
    when (source) {
        StockDataSource.AUTOMATIC -> R.string.stocks_source_automatic
        StockDataSource.TENCENT -> R.string.stocks_source_tencent
        StockDataSource.EAST_MONEY -> R.string.stocks_source_eastmoney
        StockDataSource.SINA -> R.string.stocks_source_sina
    },
)

/** 涨跌配色 + 行情数据源偏好菜单（单例数据集，改动即写戳同步）。 */
@Composable
private fun StockPreferenceMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    colorTheme: StockColorTheme,
    dataSource: StockDataSource,
    onColorTheme: (StockColorTheme) -> Unit,
    onDataSource: (StockDataSource) -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        Text(
            text = stringResource(R.string.stocks_theme_title),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        )
        for (theme in StockColorTheme.entries) {
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(
                            if (theme == StockColorTheme.GREEN_UP_RED_DOWN) {
                                R.string.stocks_theme_green_up
                            } else {
                                R.string.stocks_theme_red_up
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                trailingIcon = {
                    RadioButton(selected = theme == colorTheme, onClick = { onColorTheme(theme) })
                },
                onClick = { onColorTheme(theme) },
            )
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        Text(
            text = stringResource(R.string.stocks_source_title),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        )
        for (source in StockDataSource.entries) {
            DropdownMenuItem(
                text = {
                    Column {
                        Text(
                            text = dataSourceTitle(source),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(
                                when (source) {
                                    StockDataSource.AUTOMATIC -> R.string.stocks_source_automatic_hint
                                    StockDataSource.TENCENT -> R.string.stocks_source_tencent_hint
                                    StockDataSource.EAST_MONEY -> R.string.stocks_source_eastmoney_hint
                                    StockDataSource.SINA -> R.string.stocks_source_sina_hint
                                },
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                trailingIcon = {
                    RadioButton(selected = source == dataSource, onClick = { onDataSource(source) })
                },
                onClick = { onDataSource(source) },
            )
        }
    }
}

/** 市场名的英文映射（数据值为中文常量；与 Mac localizedStockMarket 一致）。 */
internal fun localizedMarket(value: String): String {
    if (L10n.language != Language.EN) return value
    return when (value) {
        "上海" -> "Shanghai"
        "深圳" -> "Shenzhen"
        "香港", "港股" -> "Hong Kong"
        "美国", "美股" -> "U.S."
        "沪A" -> "Shanghai A"
        "深A" -> "Shenzhen A"
        else -> value
    }
}

private fun formatFetchedAt(epochSeconds: Double): String = try {
    val formatter = DateTimeFormatter.ofPattern("HH:mm")
    formatter.format(Instant.ofEpochSecond(epochSeconds.toLong()).atZone(ZoneId.systemDefault()))
} catch (e: Exception) {
    ""
}

private val CHART_HEIGHT = 165.dp
private const val METRIC_COLUMNS = 3
private const val SUGGESTION_DEBOUNCE_MILLIS = 100L
private const val SUGGESTION_DISPLAY_LIMIT = 8
