package app.luma.android.feature.stocks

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
@Composable
fun StocksScreen(
    store: StockStore,
    colorThemeStore: StockColorThemeStore,
    dataSourceStore: StockDataSourceStore,
    modifier: Modifier = Modifier,
) {
    val model = remember(store, colorThemeStore, dataSourceStore) {
        StocksModel(store, colorThemeStore, dataSourceStore, StockApi())
    }
    var detailOpen by remember { mutableStateOf(false) }

    // 进入页面自动拉一次行情（同步只带元数据，快照各端自取）。
    LaunchedEffect(Unit) { model.refreshAll() }

    val selected = model.selected
    if (detailOpen && selected != null) {
        StockDetailScreen(model = model, snapshot = selected, onBack = { detailOpen = false })
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        StockAddBar(model = model)
        if (model.records.isEmpty()) {
            StockListEmptyState(modifier = Modifier.fillMaxSize())
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 10.dp, end = 10.dp, top = 2.dp, bottom = 16.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(model.records, key = { it.symbol }) { stock ->
                    androidx.compose.foundation.layout.Box(modifier = Modifier.animateItem()) {
                        StockListRow(
                        stock = stock,
                        colorTheme = model.colorTheme,
                        selected = model.selectedSymbol == stock.symbol,
                        onClick = {
                            model.select(stock.symbol)
                            detailOpen = true
                        },
                        onRemove = { model.remove(stock.symbol) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StockAddBar(model: StocksModel) {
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

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.stocks_symbol_or_name)) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(4.dp))
            if (model.records.isNotEmpty()) {
                IconButton(
                    onClick = { scope.launch { model.refreshAll() } },
                    enabled = !model.isBusy,
                    modifier = Modifier.size(40.dp),
                ) {
                    if (model.isRefreshingAll) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.stocks_action_refresh_all),
                        )
                    }
                }
            }
            Box {
                IconButton(
                    onClick = { pickerOpen = true },
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = stringResource(R.string.stocks_theme_title),
                    )
                }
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
            IconButton(
                onClick = {
                    val target = suggestions.firstOrNull()?.symbol ?: query
                    performAdd(target)
                },
                enabled = !model.isBusy && query.isNotBlank(),
            ) {
                if (model.isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = stringResource(R.string.stocks_action_add),
                    )
                }
            }
        }

        if (model.errorMessage.isNotEmpty()) {
            NoticeText(text = model.errorMessage, modifier = Modifier.padding(horizontal = 16.dp))
        }
        model.refreshSummary?.let { (total, failures) ->
            NoticeText(
                text = stringResource(R.string.stocks_refresh_partial, total, total - failures, failures),
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        if (suggestions.isNotEmpty()) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column {
                    for (suggestion in suggestions.take(SUGGESTION_DISPLAY_LIMIT)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { performAdd(suggestion.symbol) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = suggestion.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${suggestion.symbol} · ${localizedMarket(suggestion.market)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeText(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = modifier.padding(vertical = 2.dp),
    )
}

@Composable
private fun StockListEmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.stocks_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.stocks_empty_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StockListRow(
    stock: StockSnapshot,
    colorTheme: StockColorTheme,
    selected: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val risingColor = StockStyle.color(colorTheme, stock.isRising)
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stock.symbol,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    text = stock.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = StockFormat.price(stock.price),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = risingColor,
                    maxLines = 1,
                )
                Text(
                    text = StockFormat.signedPercent(stock.changePercent),
                    style = MaterialTheme.typography.labelSmall,
                    color = risingColor,
                    maxLines = 1,
                )
            }
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.stocks_action_remove),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 详情页：当前价、涨跌、开高低量、振幅等指标、多周期走势、刷新/删除。 */
@Composable
private fun StockDetailScreen(model: StocksModel, snapshot: StockSnapshot, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var selectedPeriod by remember(snapshot.symbol) {
        mutableStateOf(StockChartPeriod.DEFAULT_SELECTION)
    }

    LaunchedEffect(snapshot.symbol, selectedPeriod, model.dataSource) {
        model.loadChart(snapshot, selectedPeriod)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 顶栏：返回 / 代码 / 刷新 / 移除
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.stocks_action_back),
                )
            }
            Text(
                text = snapshot.symbol,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.weight(1f))
            IconButton(
                onClick = {
                    scope.launch {
                        model.refreshSelected()
                        model.selected?.let { model.loadChart(it, selectedPeriod, force = true) }
                    }
                },
                enabled = !model.isBusy && !model.isLoadingChart,
            ) {
                if (model.isBusy || model.isLoadingChart) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.stocks_action_refresh),
                    )
                }
            }
            IconButton(onClick = { model.remove(snapshot.symbol); onBack() }) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.stocks_action_remove),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
        ) {
            StockDetailHeader(snapshot = snapshot, colorTheme = model.colorTheme)
            Spacer(modifier = Modifier.height(12.dp))
            StockChartSection(
                model = model,
                snapshot = snapshot,
                selectedPeriod = selectedPeriod,
                onPeriodSelect = { selectedPeriod = it },
            )
            Spacer(modifier = Modifier.height(12.dp))
            StockDayRange(snapshot = snapshot, colorTheme = model.colorTheme)
            Spacer(modifier = Modifier.height(12.dp))
            StockMetrics(snapshot = snapshot, periodChangePercent = periodChangePercentFor(model, snapshot, selectedPeriod))
            Spacer(modifier = Modifier.height(12.dp))
            StockDetailFooter(model = model, snapshot = snapshot)
        }
    }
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

@Composable
private fun StockDetailHeader(snapshot: StockSnapshot, colorTheme: StockColorTheme) {
    val risingColor = StockStyle.color(colorTheme, snapshot.isRising)
    Row(verticalAlignment = Alignment.Top) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = snapshot.name,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "${snapshot.symbol} · ${localizedMarket(snapshot.marketName)} · ${snapshot.currency}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = StockFormat.price(snapshot.price),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
                fontSize = 30.sp,
                lineHeight = 34.sp,
                color = risingColor,
            )
            Text(
                text = StockFormat.signedChangeAndPercent(snapshot.change, snapshot.changePercent),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = risingColor,
            )
        }
    }
}

@Composable
private fun StockChartSection(
    model: StocksModel,
    snapshot: StockSnapshot,
    selectedPeriod: StockChartPeriod,
    onPeriodSelect: (StockChartPeriod) -> Unit,
) {
    val points = model.pointsFor(selectedPeriod, snapshot)
    val periodChange = periodChangePercentFor(model, snapshot, selectedPeriod)
    val periodHigh = points.mapNotNull { it.high ?: it.close }.maxOrNull()
    val periodLow = points.mapNotNull { it.low ?: it.close }.minOrNull()

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.stocks_chart_title, periodTitle(selectedPeriod)),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.stocks_chart_points, points.size),
                    style = MaterialTheme.typography.labelSmall,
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
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = StockStyle.color(model.colorTheme, periodChange >= 0),
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))

            StockPeriodSelector(selected = selectedPeriod, onSelect = onPeriodSelect)
            Spacer(modifier = Modifier.height(6.dp))

            Box(modifier = Modifier.fillMaxWidth().height(CHART_HEIGHT), contentAlignment = Alignment.Center) {
                StockChart(
                    points = points,
                    period = selectedPeriod,
                    rising = (periodChange ?: snapshot.changePercent) >= 0,
                    colorTheme = model.colorTheme,
                    modifier = Modifier.fillMaxSize(),
                )
                if (model.isLoadingChart) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }

            if (model.chartErrorMessage.isNotEmpty()) {
                Text(
                    text = model.chartErrorMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (selectedPeriod == StockChartPeriod.INTRADAY && points.isNotEmpty()) {
                Row {
                    Text("09:15", style = timeLabelStyle())
                    Spacer(modifier = Modifier.weight(1f))
                    Text("11:30 / 13:00", style = timeLabelStyle())
                    Spacer(modifier = Modifier.weight(1f))
                    Text("15:30", style = timeLabelStyle())
                }
            } else if (points.size >= 2) {
                Row {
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
}

@Composable
private fun timeLabelStyle() = MaterialTheme.typography.labelSmall.copy(
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun StockPeriodSelector(selected: StockChartPeriod, onSelect: (StockChartPeriod) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(9.dp),
            )
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (period in StockChartPeriod.entries) {
            val isSelected = period == selected
            Text(
                text = periodTitle(period),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                modifier = Modifier
                    .weight(1f)
                    .background(
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                        } else {
                            androidx.compose.ui.graphics.Color.Transparent
                        },
                        shape = RoundedCornerShape(7.dp),
                    )
                    .clickable { onSelect(period) }
                    .padding(vertical = 6.dp)
                    .fillMaxWidth(),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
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

@Composable
private fun StockDayRange(snapshot: StockSnapshot, colorTheme: StockColorTheme) {
    val barColor = StockStyle.color(colorTheme, snapshot.isRising)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row {
                Text(
                    text = stringResource(R.string.stocks_day_range_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = snapshot.dayPosition?.let { String.format(Locale.US, "%.0f%%", it * 100) } ?: "—",
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = barColor,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(10.dp)) {
                val position = (snapshot.dayPosition ?: 0.5).toFloat()
                val width = maxWidth
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .background(
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                            shape = RoundedCornerShape(5.dp),
                        ),
                )
                Box(
                    modifier = Modifier
                        .width(width * position)
                        .height(10.dp)
                        .background(
                            color = barColor.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(5.dp),
                        ),
                )
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .offset(x = (width * position - 5.dp).coerceIn(0.dp, width - 10.dp))
                        .background(color = barColor, shape = CircleShape),
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row {
                Text(
                    text = stringResource(R.string.stocks_day_range_low, StockFormat.price(snapshot.low)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = stringResource(R.string.stocks_day_range_current, StockFormat.price(snapshot.price)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = stringResource(R.string.stocks_day_range_high, StockFormat.price(snapshot.high)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StockMetrics(snapshot: StockSnapshot, periodChangePercent: Double?) {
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in metrics.chunked(METRIC_COLUMNS)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (metric in row) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .background(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                shape = RoundedCornerShape(8.dp),
                            )
                            .padding(9.dp),
                    ) {
                        Text(
                            text = metric.title,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = metric.value,
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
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
private fun StockDetailFooter(model: StocksModel, snapshot: StockSnapshot) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (snapshot.quoteTime.isEmpty()) {
                    stringResource(R.string.stocks_quote_time_empty)
                } else {
                    stringResource(R.string.stocks_quote_time, snapshot.quoteTime)
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (snapshot.fetchedAt > 0) {
                Text(
                    text = "  ·  " + stringResource(R.string.stocks_updated_at, formatFetchedAt(snapshot.fetchedAt)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = dataSourceTitle(model.dataSource),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(R.string.stocks_data_note),
            style = MaterialTheme.typography.labelSmall,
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
