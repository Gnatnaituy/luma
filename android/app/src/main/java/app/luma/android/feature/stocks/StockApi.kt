package app.luma.android.feature.stocks

import app.luma.android.core.l10n.L10n
import app.luma.android.core.json.JsonCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.LocalDate
import java.time.temporal.WeekFields
import kotlin.math.pow

/**
 * 行情服务错误（对齐 Mac 端 `StockServiceError` 的分支与文案）。
 */
sealed interface StockApiError {
    val message: String

    data object InvalidResponse : StockApiError {
        override val message: String = L10n.t(zh = "行情服务响应异常", en = "Unexpected market data response")
    }

    data class Provider(val text: String) : StockApiError {
        override val message: String = L10n.t(zh = "行情服务错误：$text", en = "Market data error: $text")
    }

    data object SymbolNotFound : StockApiError {
        override val message: String = L10n.t(zh = "未找到该股票代码", en = "Stock symbol not found")
    }

    data object MalformedData : StockApiError {
        override val message: String = L10n.t(zh = "行情数据格式无法解析", en = "Unable to parse market data")
    }
}

/** 行情链路异常；[error] 保留分支信息，message 已本地化。 */
class StockApiException(val error: StockApiError) : Exception(error.message)

/**
 * 纯解析层（String 进 → 模型出，无 IO，JVM 单测直接覆盖）。
 *
 * 三条链路 + 搜索 + 多周期 K 线，规则逐条对齐 Mac 端
 * `StockService.swift` / `StockChartService.swift`。
 */
object StockParsers {

    // ---- 共享 JSON 访问 ----

    private fun root(text: String): JsonObject = try {
        JsonCodec.json.parseToJsonElement(text) as? JsonObject
            ?: throw StockApiException(StockApiError.MalformedData)
    } catch (e: StockApiException) {
        throw e
    } catch (e: Exception) {
        throw StockApiException(StockApiError.MalformedData)
    }

    private fun JsonObject.childObject(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.childArray(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.intAt(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull

    private fun JsonObject.doubleAt(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull

    private fun JsonObject.contentAt(key: String): String? {
        val primitive = this[key]?.jsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.contentOrNull
    }

    private fun JsonArray.strAt(index: Int): String? {
        val primitive = getOrNull(index)?.jsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.contentOrNull
    }

    private fun JsonArray.doubleAt(index: Int): Double? = getOrNull(index)?.jsonPrimitive?.doubleOrNull

    private fun List<String>.doubleValueAt(index: Int): Double =
        getOrNull(index)?.toDoubleOrNull() ?: 0.0

    private fun String.nilIfPlaceholder(): String? = if (isEmpty() || this == "-") null else this

    private fun malformed() = StockApiException(StockApiError.MalformedData)

    // ---- 腾讯行情（web.ifzq.gtimg.cn fqkline；qfqday/day 双形态 + qt 字符串）----

    fun parseTencentQuote(json: String, symbol: StockSymbol, fetchedAt: Double): StockSnapshot {
        val obj = root(json)
        val code = obj.intAt("code") ?: throw malformed()
        if (code != 0) throw StockApiException(StockApiError.Provider(obj.contentAt("msg") ?: ""))
        val payload = obj.childObject("data")?.childObject(symbol.providerCode)
            ?: throw StockApiException(StockApiError.SymbolNotFound)

        // qt 两种形态：直接字符串数组，或 {providerCode: [...]} 嵌套。
        val quote = when (val qtElement = payload["qt"]) {
            is JsonArray -> qtElement
            is JsonObject -> qtElement.values.filterIsInstance<JsonArray>()
                .firstOrNull { it.size > 34 } ?: throw malformed()
            else -> throw malformed()
        }
        if (quote.size <= 34) throw malformed()
        val price = quote.doubleAt(3) ?: throw malformed()
        val previousClose = quote.doubleAt(4) ?: throw malformed()
        val open = quote.doubleAt(5) ?: throw malformed()
        val high = quote.doubleAt(33) ?: throw malformed()
        val low = quote.doubleAt(34) ?: throw malformed()

        val shortName = quote.strAt(1)?.trim()
        val longName = quote.strAt(46)?.trim()
        val preferredName =
            if (symbol.marketName == StockSymbolParser.MARKET_UNITED_STATES && !longName.isNullOrEmpty()) longName
            else shortName
        val name = preferredName ?: symbol.canonical
        val change = quote.doubleAt(31) ?: (price - previousClose)
        val percent = quote.doubleAt(32)
            ?: (if (previousClose == 0.0) 0.0 else change / previousClose * 100)
        val volume = quote.doubleAt(6) ?: 0.0
        val rows = payload.childArray("qfqday") ?: payload.childArray("day") ?: JsonArray(emptyList())
        val points = rows.mapNotNull { row ->
            if (row !is JsonArray || row.size < 3) return@mapNotNull null
            val date = row.strAt(0) ?: return@mapNotNull null
            val close = row.doubleAt(2) ?: return@mapNotNull null
            StockPoint(date = date, close = close)
        }

        return StockSnapshot(
            symbol = symbol.canonical,
            providerCode = symbol.providerCode,
            name = name,
            marketName = symbol.marketName,
            currency = symbol.currency,
            price = price,
            change = change,
            changePercent = percent,
            previousClose = previousClose,
            open = open,
            high = high,
            low = low,
            volume = volume,
            quoteTime = quote.strAt(30) ?: "",
            points = points,
            fetchedAt = fetchedAt,
        )
    }

    // ---- 东方财富行情（push2delay /api/qt/stock/get）----

    /** Mac 端 `EastMoneyStockService.parse` 语义：rc!=0 或 data 缺失 → symbolNotFound。 */
    fun parseEastMoneyQuote(json: String, symbol: StockSymbol, fetchedAt: Double): StockSnapshot {
        val obj = root(json)
        val rc = obj.intAt("rc") ?: throw malformed()
        if (rc != 0) throw StockApiException(StockApiError.SymbolNotFound)
        val data = obj.childObject("data") ?: throw StockApiException(StockApiError.SymbolNotFound)
        return snapshotFromQuote(data, symbol, fetchedAt)
    }

    /** Mac 端 `fetchQuote` 循环语义：rc!=0 → invalidResponse；data 缺失 → null（换下一个 secid）。 */
    internal fun parseEastMoneyQuoteOrNull(json: String, symbol: StockSymbol, fetchedAt: Double): StockSnapshot? {
        val obj = root(json)
        val rc = obj.intAt("rc") ?: throw malformed()
        if (rc != 0) throw StockApiException(StockApiError.InvalidResponse)
        val data = obj.childObject("data") ?: return null
        return snapshotFromQuote(data, symbol, fetchedAt)
    }

    private fun snapshotFromQuote(quote: JsonObject, symbol: StockSymbol, fetchedAt: Double): StockSnapshot {
        val precision = quote.intAt("f59") ?: 2
        val divisor = 10.0.pow(precision.toDouble())
        val f43 = quote.doubleAt("f43") ?: throw malformed()
        val f44 = quote.doubleAt("f44") ?: throw malformed()
        val f45 = quote.doubleAt("f45") ?: throw malformed()
        val f46 = quote.doubleAt("f46") ?: throw malformed()
        val f47 = quote.doubleAt("f47") ?: throw malformed()
        val f58 = quote.contentAt("f58") ?: throw malformed()
        val f60 = quote.doubleAt("f60") ?: throw malformed()
        val f169 = quote.doubleAt("f169") ?: throw malformed()
        val f170 = quote.doubleAt("f170") ?: throw malformed()
        val timestamp = quote.doubleAt("f86")

        return StockSnapshot(
            symbol = symbol.canonical,
            providerCode = symbol.providerCode,
            name = f58,
            marketName = symbol.marketName,
            currency = symbol.currency,
            price = f43 / divisor,
            change = f169 / divisor,
            changePercent = f170 / 100.0,
            previousClose = f60 / divisor,
            open = f46 / divisor,
            high = f44 / divisor,
            low = f45 / divisor,
            volume = f47,
            quoteTime = timestamp?.let { StockFormat.quoteTime(it) } ?: "",
            points = emptyList(),
            fetchedAt = fetchedAt,
            totalMarketValue = quote.doubleAt("f116"),
            circulatingMarketValue = quote.doubleAt("f117"),
            priceEarningsRatio = quote.doubleAt("f162")?.let { value ->
                value / 10.0.pow((quote.intAt("f152") ?: 2).toDouble())
            },
            industry = quote.contentAt("f127")?.trim()?.nilIfPlaceholder(),
        )
    }

    /** Mac 端 `parseFundamentals` 语义：rc!=0 或 data 缺失 → symbolNotFound。 */
    fun parseEastMoneyFundamentals(json: String): StockFundamentals {
        val obj = root(json)
        val rc = obj.intAt("rc") ?: throw malformed()
        if (rc != 0) throw StockApiException(StockApiError.SymbolNotFound)
        val data = obj.childObject("data") ?: throw StockApiException(StockApiError.SymbolNotFound)
        return fundamentalsFromQuote(data)
    }

    /** `fetchFundamentals` 循环语义：rc!=0 或 data 缺失 → null（换下一个 secid）。 */
    internal fun parseEastMoneyFundamentalsOrNull(json: String): StockFundamentals? {
        val obj = root(json)
        val rc = obj.intAt("rc") ?: throw malformed()
        if (rc != 0) return null
        val data = obj.childObject("data") ?: return null
        return fundamentalsFromQuote(data)
    }

    private fun fundamentalsFromQuote(quote: JsonObject): StockFundamentals = StockFundamentals(
        totalMarketValue = quote.doubleAt("f116"),
        circulatingMarketValue = quote.doubleAt("f117"),
        priceEarningsRatio = quote.doubleAt("f162")?.let { value ->
            value / 10.0.pow((quote.intAt("f152") ?: 2).toDouble())
        },
        industry = quote.contentAt("f127")?.trim()?.nilIfPlaceholder(),
    )

    /** push2his kline/get 的 30 根收盘序列（行情快照附带走势，尽力而为）。 */
    fun parseEastMoneyHistoryKLines(json: String): List<StockPoint> {
        val klines = root(json).childObject("data")?.childArray("klines") ?: return emptyList()
        return klines.mapNotNull { row ->
            val fields = (row as? JsonPrimitive)?.contentOrNull?.split(",") ?: return@mapNotNull null
            if (fields.size <= 2) return@mapNotNull null
            val close = fields[2].toDoubleOrNull() ?: return@mapNotNull null
            StockPoint(date = fields[0], close = close)
        }
    }

    // ---- 新浪行情（hq.sinajs.cn，GBK 编码文本）----

    fun parseSinaQuote(text: String, symbol: StockSymbol, fetchedAt: Double): StockSnapshot {
        val opening = text.indexOf('"')
        val closing = text.lastIndexOf('"')
        if (opening < 0 || closing <= opening) throw malformed()
        val values = text.substring(opening + 1, closing).split(",")
        if (values.isEmpty() || values[0].isEmpty()) throw StockApiException(StockApiError.SymbolNotFound)

        val name: String
        val price: Double
        val previousClose: Double
        val open: Double
        val high: Double
        val low: Double
        val volume: Double
        val quoteTime: String
        when (symbol.marketName) {
            StockSymbolParser.MARKET_SHANGHAI, StockSymbolParser.MARKET_SHENZHEN -> {
                if (values.size <= 31) throw malformed()
                name = values[0]
                price = values.doubleValueAt(3)
                previousClose = values.doubleValueAt(2)
                open = values.doubleValueAt(1)
                high = values.doubleValueAt(4)
                low = values.doubleValueAt(5)
                volume = values.doubleValueAt(8)
                quoteTime = "${values[30]} ${values[31]}"
            }
            StockSymbolParser.MARKET_HONGKONG -> {
                if (values.size <= 18) throw malformed()
                name = if (values[1].isEmpty()) values[0] else values[1]
                price = values.doubleValueAt(6)
                previousClose = values.doubleValueAt(3)
                open = values.doubleValueAt(2)
                high = values.doubleValueAt(4)
                low = values.doubleValueAt(5)
                volume = values.doubleValueAt(11)
                quoteTime = "${values[17]} ${values[18]}"
            }
            else -> {
                if (values.size <= 26) throw malformed()
                name = values[0]
                price = values.doubleValueAt(1)
                previousClose = values.doubleValueAt(26)
                open = values.doubleValueAt(5)
                high = values.doubleValueAt(6)
                low = values.doubleValueAt(7)
                volume = values.doubleValueAt(10)
                quoteTime = values[3]
            }
        }
        val change = price - previousClose
        return StockSnapshot(
            symbol = symbol.canonical,
            providerCode = symbol.providerCode,
            name = name,
            marketName = symbol.marketName,
            currency = symbol.currency,
            price = price,
            change = change,
            changePercent = if (previousClose == 0.0) 0.0 else change / previousClose * 100,
            previousClose = previousClose,
            open = open,
            high = high,
            low = low,
            volume = volume,
            quoteTime = quoteTime,
            points = emptyList(),
            fetchedAt = fetchedAt,
        )
    }

    /** 新浪响应为 GBK 编码字节；GBK 解码失败/出现替换符时回退 UTF-8（对齐 Mac 的 `?? .utf8`）。 */
    fun decodeSinaBytes(bytes: ByteArray): String {
        val gbkText = try {
            String(bytes, charset("GBK"))
        } catch (e: Exception) {
            return String(bytes, Charsets.UTF_8)
        }
        if (gbkText.contains('\uFFFD')) return String(bytes, Charsets.UTF_8)
        return gbkText
    }

    /** 新浪请求码：港股 rt_hkXXXXX；美股 gb_小写；A 股 providerCode 原样。 */
    fun sinaRequestCode(symbol: StockSymbol): String = when (symbol.marketName) {
        StockSymbolParser.MARKET_HONGKONG -> "rt_${symbol.providerCode}"
        StockSymbolParser.MARKET_UNITED_STATES -> "gb_${symbol.canonical.lowercase()}"
        else -> symbol.providerCode
    }

    // ---- 东方财富搜索（searchapi suggest；AStock/HK/UsStock 分类）----

    fun parseEastMoneySearch(json: String): List<StockSearchResult> {
        val table = root(json).childObject("QuotationCodeTable") ?: throw malformed()
        val items = table.childArray("Data") ?: return emptyList()
        val seen = mutableSetOf<String>()
        val results = mutableListOf<StockSearchResult>()
        for (item in items.filterIsInstance<JsonObject>()) {
            val code = item.contentAt("Code") ?: continue
            val name = item.contentAt("Name") ?: continue
            val classify = item.contentAt("Classify") ?: continue
            val quoteId = item.contentAt("QuoteID") ?: continue
            val securityTypeName = item.contentAt("SecurityTypeName")
            val symbol: String
            val market: String
            when (classify) {
                "AStock" -> {
                    symbol = if (quoteId.startsWith("1.")) "$code.SS" else "$code.SZ"
                    market = securityTypeName ?: (if (quoteId.startsWith("1.")) "沪A" else "深A")
                }
                "HK" -> {
                    symbol = "$code.HK"
                    market = securityTypeName ?: "港股"
                }
                "UsStock" -> {
                    symbol = code.uppercase()
                    market = securityTypeName ?: "美股"
                }
                else -> continue
            }
            if (StockSymbolParser.parseOrNull(symbol) == null) continue
            if (!seen.add(symbol)) continue
            results += StockSearchResult(symbol = symbol, name = name, market = market)
        }
        return results
    }

    // ---- 东方财富 secid 推导 ----

    fun eastMoneySecurityIds(symbol: StockSymbol): List<String> = when {
        symbol.providerCode.startsWith("sh") -> listOf("1.${symbol.providerCode.drop(2)}")
        symbol.providerCode.startsWith("sz") -> listOf("0.${symbol.providerCode.drop(2)}")
        symbol.providerCode.startsWith("hk") -> listOf("116.${symbol.providerCode.drop(2)}")
        else -> listOf(
            "105.${symbol.canonical}",
            "106.${symbol.canonical}",
            "107.${symbol.canonical}",
        )
    }

    // ---- 多周期 K 线（腾讯 minute/day 查询 + fqkline；东方财富 trends2/kline；新浪 K 线）----

    /** 腾讯分时/五日：data 为单日对象（intraday）或多日数组（fiveDays）。 */
    fun parseTencentMinuteChart(json: String, providerCode: String, fiveDays: Boolean): List<StockPoint> {
        val payload = root(json).childObject("data")?.childObject(providerCode) ?: throw malformed()
        val points = mutableListOf<StockPoint>()
        when (val dataElement = payload["data"]) {
            is JsonArray -> {
                if (!fiveDays) throw malformed()
                for (day in dataElement.filterIsInstance<JsonObject>()) {
                    val date = day.contentAt("date") ?: ""
                    points += parseMinuteRows(day.childArray("data") ?: JsonArray(emptyList()), date)
                }
                points.sortBy { it.date }
            }
            is JsonObject -> {
                if (fiveDays) throw malformed()
                val date = dataElement.contentAt("date") ?: ""
                points += parseMinuteRows(dataElement.childArray("data") ?: JsonArray(emptyList()), date)
            }
            else -> throw malformed()
        }
        if (points.size <= 1) throw malformed()
        return points
    }

    private fun parseMinuteRows(rows: JsonArray, date: String): List<StockPoint> = rows.mapNotNull { row ->
        val fields = (row as? JsonPrimitive)?.contentOrNull
            ?.split(" ")?.filter { it.isNotEmpty() } ?: return@mapNotNull null
        if (fields.size <= 1) return@mapNotNull null
        val price = fields[1].toDoubleOrNull() ?: return@mapNotNull null
        val label = if (date.isEmpty()) fields[0] else "$date ${fields[0]}"
        StockPoint(date = label, close = price)
    }

    /** 腾讯日/周/月 K：qfqday / qfqweek / qfqmonth，行 = [date, open, close, high, low, volume?]。 */
    fun parseTencentKLineChart(json: String, providerCode: String, period: StockChartPeriod): List<StockPoint> {
        val payload = root(json).childObject("data")?.childObject(providerCode) ?: throw malformed()
        val key = when (period) {
            StockChartPeriod.DAILY -> "qfqday"
            StockChartPeriod.WEEKLY -> "qfqweek"
            StockChartPeriod.MONTHLY -> "qfqmonth"
            else -> throw malformed()
        }
        val rows = payload.childArray(key) ?: JsonArray(emptyList())
        val points = rows.mapNotNull(::parseOHLCRow)
        if (points.size <= 1) throw malformed()
        return points
    }

    private fun parseOHLCRow(row: kotlinx.serialization.json.JsonElement): StockPoint? {
        if (row !is JsonArray || row.size <= 4) return null
        val date = row.strAt(0) ?: return null
        val open = row.doubleAt(1) ?: return null
        val close = row.doubleAt(2) ?: return null
        val high = row.doubleAt(3) ?: return null
        val low = row.doubleAt(4) ?: return null
        val volume = if (row.size > 5) row.doubleAt(5) else null
        return StockPoint(date = date, close = close, open = open, high = high, low = low, volume = volume)
    }

    /** 东方财富 trends2：行 = "2025-12-10 09:15,open,close,..."，收盘取 fields[2]。 */
    fun parseEastMoneyTrends(json: String): List<StockPoint> {
        val trends = root(json).childObject("data")?.childArray("trends") ?: JsonArray(emptyList())
        val points = trends.mapNotNull { row ->
            val fields = (row as? JsonPrimitive)?.contentOrNull?.split(",") ?: return@mapNotNull null
            if (fields.size <= 2) return@mapNotNull null
            val close = fields[2].toDoubleOrNull() ?: return@mapNotNull null
            StockPoint(date = fields[0], close = close)
        }
        if (points.size <= 1) throw malformed()
        return points
    }

    /** 东方财富 kline：行 = "date,open,close,high,low,volume,..."。 */
    fun parseEastMoneyKLines(json: String): List<StockPoint> {
        val klines = root(json).childObject("data")?.childArray("klines") ?: JsonArray(emptyList())
        val points = klines.mapNotNull { row ->
            val fields = (row as? JsonPrimitive)?.contentOrNull?.split(",") ?: return@mapNotNull null
            if (fields.size <= 5) return@mapNotNull null
            val open = fields[1].toDoubleOrNull() ?: return@mapNotNull null
            val close = fields[2].toDoubleOrNull() ?: return@mapNotNull null
            val high = fields[3].toDoubleOrNull() ?: return@mapNotNull null
            val low = fields[4].toDoubleOrNull() ?: return@mapNotNull null
            StockPoint(
                date = fields[0],
                close = close,
                open = open,
                high = high,
                low = low,
                volume = fields[5].toDoubleOrNull(),
            )
        }
        if (points.size <= 1) throw malformed()
        return points
    }

    /** 新浪 K 线（result.status.code == 0 才有效；行字段为字符串数字）。 */
    fun parseSinaKLines(json: String): List<StockPoint> {
        val result = root(json).childObject("result") ?: throw malformed()
        if (result.childObject("status")?.intAt("code") != 0) {
            throw StockApiException(StockApiError.InvalidResponse)
        }
        val rows = result.childArray("data") ?: JsonArray(emptyList())
        return rows.mapNotNull { row ->
            if (row !is JsonObject) return@mapNotNull null
            val day = row.contentAt("day") ?: return@mapNotNull null
            val close = row.doubleAt("close") ?: return@mapNotNull null
            val open = row.doubleAt("open") ?: return@mapNotNull null
            val high = row.doubleAt("high") ?: return@mapNotNull null
            val low = row.doubleAt("low") ?: return@mapNotNull null
            StockPoint(
                date = day,
                close = close,
                open = open,
                high = high,
                low = low,
                volume = row.doubleAt("volume"),
            )
        }
    }

    /** 新浪周/月聚合：按 ISO 周（weekBasedYear-week）或月（year-month）合并，取首开末收、高低极值、量合计。 */
    fun aggregateSinaKLines(points: List<StockPoint>, period: StockChartPeriod): List<StockPoint> {
        if (period != StockChartPeriod.WEEKLY && period != StockChartPeriod.MONTHLY) return points
        val grouped = LinkedHashMap<String, MutableList<StockPoint>>()
        for (point in points) {
            val date = try {
                LocalDate.parse(point.date.take(10))
            } catch (e: Exception) {
                continue
            }
            val key = if (period == StockChartPeriod.MONTHLY) {
                "${date.year}-${date.monthValue}"
            } else {
                "${date.get(WeekFields.ISO.weekBasedYear())}-${date.get(WeekFields.ISO.weekOfWeekBasedYear())}"
            }
            grouped.getOrPut(key) { mutableListOf() }.add(point)
        }
        return grouped.values.mapNotNull { rows ->
            val first = rows.firstOrNull() ?: return@mapNotNull null
            val last = rows.lastOrNull() ?: return@mapNotNull null
            StockPoint(
                date = last.date.take(10),
                close = last.close,
                open = first.open,
                high = rows.mapNotNull { it.high }.maxOrNull(),
                low = rows.mapNotNull { it.low }.minOrNull(),
                volume = rows.mapNotNull { it.volume }.sum(),
            )
        }
    }
}

/**
 * 薄 IO 层：OkHttp GET（可注入），解析全部委托 [StockParsers]。
 *
 * - 自动模式照抄 Mac `fetchSnapshot`：腾讯 → 东方财富 → 新浪，逐个失败顺延；
 * - 东方财富 secid 候选序与重试节奏与 Mac 一致（行情 3 次、基本面/走势 1 次）；
 * - K 线链路照抄 `StockChartService.fetch`：非腾讯数据源失败后回退腾讯。
 */
class StockApi(
    private val httpGet: suspend (url: String, headers: Map<String, String>) -> ByteArray = ::defaultHttpGet,
    private val nowSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {

    // ---- 行情 ----

    suspend fun fetchQuote(
        symbol: StockSymbol,
        source: StockDataSource,
        fetchedAt: Double = nowSeconds(),
    ): StockSnapshot {
        return when (source) {
            StockDataSource.AUTOMATIC -> {
                // 自动模式照抄 Mac fetchSnapshot：腾讯 → 东方财富 → 新浪，失败顺延。
                var lastError: Exception? = null
                for (candidate in listOf(
                    StockDataSource.TENCENT,
                    StockDataSource.EAST_MONEY,
                    StockDataSource.SINA,
                )) {
                    try {
                        return fetchQuote(symbol, candidate, fetchedAt)
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                throw lastError ?: StockApiException(StockApiError.InvalidResponse)
            }
            StockDataSource.TENCENT -> fetchTencentQuote(symbol, fetchedAt)
            StockDataSource.EAST_MONEY -> fetchEastMoneyQuote(symbol, fetchedAt)
            StockDataSource.SINA -> fetchSinaQuote(symbol, fetchedAt)
        }
    }

    private suspend fun fetchTencentQuote(symbol: StockSymbol, fetchedAt: Double): StockSnapshot {
        val url = tencentFqKLineUrl(symbol.providerCode, type = "day", limit = 30)
        val json = String(request(url, headers = emptyMap(), attempts = 1), Charsets.UTF_8)
        return StockParsers.parseTencentQuote(json, symbol, fetchedAt)
    }

    private suspend fun fetchEastMoneyQuote(symbol: StockSymbol, fetchedAt: Double): StockSnapshot {
        for (securityId in StockParsers.eastMoneySecurityIds(symbol)) {
            val json = String(request(eastMoneyQuoteUrl(securityId), eastMoneyHeaders, attempts = 3), Charsets.UTF_8)
            val snapshot = StockParsers.parseEastMoneyQuoteOrNull(json, symbol, fetchedAt) ?: continue
            val points = try {
                fetchEastMoneyHistoryPoints(securityId)
            } catch (e: Exception) {
                emptyList()
            }
            return snapshot.copy(points = points)
        }
        throw StockApiException(StockApiError.SymbolNotFound)
    }

    private suspend fun fetchEastMoneyHistoryPoints(securityId: String): List<StockPoint> {
        val json = String(request(eastMoneyHistoryKLineUrl(securityId), eastMoneyHeaders, attempts = 1), Charsets.UTF_8)
        return StockParsers.parseEastMoneyHistoryKLines(json)
    }

    suspend fun fetchFundamentals(symbol: StockSymbol): StockFundamentals {
        for (securityId in StockParsers.eastMoneySecurityIds(symbol)) {
            val json = String(
                request(eastMoneyFundamentalsUrl(securityId), eastMoneyHeaders, attempts = 1),
                Charsets.UTF_8,
            )
            StockParsers.parseEastMoneyFundamentalsOrNull(json)?.let { return it }
        }
        throw StockApiException(StockApiError.SymbolNotFound)
    }

    private suspend fun fetchSinaQuote(symbol: StockSymbol, fetchedAt: Double): StockSnapshot {
        val url = url(
            "https://hq.sinajs.cn/",
            mapOf("list" to StockParsers.sinaRequestCode(symbol)),
        )
        val bytes = request(url, sinaHeaders, attempts = 1)
        return StockParsers.parseSinaQuote(StockParsers.decodeSinaBytes(bytes), symbol, fetchedAt)
    }

    // ---- 搜索 ----

    suspend fun search(query: String, count: Int = 8): List<StockSearchResult> {
        val value = query.trim()
        if (value.isEmpty()) return emptyList()
        val url = url(
            "https://searchapi.eastmoney.com/api/suggest/get",
            mapOf(
                "input" to value,
                "type" to "14",
                "count" to minOf(maxOf(count, 1), 20).toString(),
            ),
        )
        val json = String(request(url, eastMoneyHeaders, attempts = 1), Charsets.UTF_8)
        return StockParsers.parseEastMoneySearch(json)
    }

    // ---- 多周期 K 线 ----

    suspend fun fetchChartPoints(
        symbol: StockSymbol,
        period: StockChartPeriod,
        source: StockDataSource,
    ): List<StockPoint> {
        try {
            val points = when (source) {
                StockDataSource.AUTOMATIC, StockDataSource.TENCENT -> fetchTencentChart(symbol, period)
                StockDataSource.EAST_MONEY -> fetchEastMoneyChart(symbol, period)
                StockDataSource.SINA -> fetchSinaChart(symbol, period)
            }
            if (points.size <= 1) throw StockApiException(StockApiError.MalformedData)
            return points
        } catch (e: Exception) {
            if (source == StockDataSource.TENCENT) throw e
            return fetchTencentChart(symbol, period)
        }
    }

    private suspend fun fetchTencentChart(symbol: StockSymbol, period: StockChartPeriod): List<StockPoint> =
        when (period) {
            StockChartPeriod.INTRADAY -> fetchTencentMinutes(symbol, fiveDays = false)
            StockChartPeriod.FIVE_DAY -> fetchTencentMinutes(symbol, fiveDays = true)
            StockChartPeriod.DAILY, StockChartPeriod.WEEKLY, StockChartPeriod.MONTHLY ->
                fetchTencentKLine(symbol, period)
        }

    private suspend fun fetchTencentMinutes(symbol: StockSymbol, fiveDays: Boolean): List<StockPoint> {
        val endpoint = if (fiveDays) "day" else "minute"
        val json = String(
            request(
                url("https://web.ifzq.gtimg.cn/appstock/app/$endpoint/query", mapOf("code" to symbol.providerCode)),
                headers = emptyMap(),
                attempts = 1,
            ),
            Charsets.UTF_8,
        )
        return StockParsers.parseTencentMinuteChart(json, symbol.providerCode, fiveDays)
    }

    private suspend fun fetchTencentKLine(symbol: StockSymbol, period: StockChartPeriod): List<StockPoint> {
        val type = when (period) {
            StockChartPeriod.DAILY -> "day"
            StockChartPeriod.WEEKLY -> "week"
            StockChartPeriod.MONTHLY -> "month"
            else -> throw StockApiException(StockApiError.MalformedData)
        }
        val json = String(
            request(tencentFqKLineUrl(symbol.providerCode, type, 60), headers = emptyMap(), attempts = 1),
            Charsets.UTF_8,
        )
        return StockParsers.parseTencentKLineChart(json, symbol.providerCode, period)
    }

    private suspend fun fetchEastMoneyChart(symbol: StockSymbol, period: StockChartPeriod): List<StockPoint> {
        var lastError: Exception = StockApiException(StockApiError.SymbolNotFound)
        for (securityId in StockParsers.eastMoneySecurityIds(symbol)) {
            try {
                return if (period == StockChartPeriod.INTRADAY || period == StockChartPeriod.FIVE_DAY) {
                    val json = String(
                        request(
                            eastMoneyTrendsUrl(securityId, if (period == StockChartPeriod.INTRADAY) 1 else 5),
                            eastMoneyHeaders,
                            attempts = 1,
                        ),
                        Charsets.UTF_8,
                    )
                    StockParsers.parseEastMoneyTrends(json)
                } else {
                    val json = String(
                        request(eastMoneyChartKLineUrl(securityId, period), eastMoneyHeaders, attempts = 1),
                        Charsets.UTF_8,
                    )
                    StockParsers.parseEastMoneyKLines(json)
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError
    }

    private suspend fun fetchSinaChart(symbol: StockSymbol, period: StockChartPeriod): List<StockPoint> {
        if (symbol.marketName != StockSymbolParser.MARKET_SHANGHAI &&
            symbol.marketName != StockSymbolParser.MARKET_SHENZHEN
        ) {
            throw StockApiException(StockApiError.SymbolNotFound)
        }
        val scale: Int
        val length: Int
        when (period) {
            StockChartPeriod.INTRADAY -> {
                scale = 1; length = 242
            }
            StockChartPeriod.FIVE_DAY -> {
                scale = 5; length = 300
            }
            StockChartPeriod.DAILY -> {
                scale = 240; length = 360
            }
            StockChartPeriod.WEEKLY -> {
                scale = 240; length = 360
            }
            StockChartPeriod.MONTHLY -> {
                scale = 240; length = 1000
            }
        }
        val json = String(
            request(
                url(
                    "https://quotes.sina.cn/cn/api/openapi.php/CN_MarketDataService.getKLineData",
                    mapOf(
                        "symbol" to symbol.providerCode,
                        "scale" to scale.toString(),
                        "ma" to "no",
                        "datalen" to length.toString(),
                    ),
                ),
                sinaHeaders,
                attempts = 1,
            ),
            Charsets.UTF_8,
        )
        var points = StockParsers.parseSinaKLines(json)
        if (period == StockChartPeriod.WEEKLY || period == StockChartPeriod.MONTHLY) {
            points = StockParsers.aggregateSinaKLines(points, period)
        }
        if (points.size <= 1) throw StockApiException(StockApiError.MalformedData)
        return points
    }

    // ---- 请求与 URL 构造 ----

    private val eastMoneyHeaders = mapOf("Referer" to "https://quote.eastmoney.com/")
    private val sinaHeaders = mapOf("Referer" to "https://finance.sina.com.cn/")

    private suspend fun request(
        url: String,
        headers: Map<String, String>,
        attempts: Int,
    ): ByteArray {
        var lastError: Exception = StockApiException(StockApiError.InvalidResponse)
        for (attempt in 0 until attempts) {
            try {
                return httpGet(url, headers)
            } catch (e: Exception) {
                lastError = e
                if (attempt >= attempts - 1) break
                delay(350L + attempt * 450L)
            }
        }
        throw lastError
    }

    private fun tencentFqKLineUrl(providerCode: String, type: String, limit: Int): String = url(
        "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get",
        mapOf("param" to "$providerCode,$type,,,$limit,qfq"),
    )

    private fun eastMoneyQuoteUrl(securityId: String): String = url(
        "https://push2delay.eastmoney.com/api/qt/stock/get",
        mapOf(
            "secid" to securityId,
            "fields" to "f43,f44,f45,f46,f47,f57,f58,f59,f60,f86,f116,f117,f127,f152,f162,f169,f170",
        ),
    )

    private fun eastMoneyFundamentalsUrl(securityId: String): String = url(
        "https://push2delay.eastmoney.com/api/qt/stock/get",
        mapOf("secid" to securityId, "fields" to "f116,f117,f127,f152,f162"),
    )

    private fun eastMoneyHistoryKLineUrl(securityId: String): String = url(
        "https://push2his.eastmoney.com/api/qt/stock/kline/get",
        mapOf(
            "secid" to securityId,
            "fields1" to "f1,f2,f3,f4,f5,f6",
            "fields2" to "f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61",
            "klt" to "101",
            "fqt" to "1",
            "end" to "20500101",
            "lmt" to "30",
        ),
    )

    private fun eastMoneyTrendsUrl(securityId: String, days: Int): String = url(
        "https://push2his.eastmoney.com/api/qt/stock/trends2/get",
        mapOf(
            "secid" to securityId,
            "fields1" to "f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13",
            "fields2" to "f51,f52,f53,f54,f55,f56,f57,f58",
            "ndays" to days.toString(),
        ),
    )

    private fun eastMoneyChartKLineUrl(securityId: String, period: StockChartPeriod): String {
        val klt = when (period) {
            StockChartPeriod.DAILY -> "101"
            StockChartPeriod.WEEKLY -> "102"
            StockChartPeriod.MONTHLY -> "103"
            else -> throw StockApiException(StockApiError.MalformedData)
        }
        return url(
            "https://push2his.eastmoney.com/api/qt/stock/kline/get",
            mapOf(
                "secid" to securityId,
                "fields1" to "f1,f2,f3,f4,f5,f6",
                "fields2" to "f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61",
                "klt" to klt,
                "fqt" to "1",
                "end" to "20500101",
                "lmt" to "60",
            ),
        )
    }

    private fun url(base: String, query: Map<String, String>): String {
        val builder = base.toHttpUrl().newBuilder()
        for ((key, value) in query) builder.addQueryParameter(key, value)
        return builder.build().toString()
    }
}

/** 共享 OkHttp 客户端（连接池复用；无缓存目录，配合 FORCE_NETWORK 等价于 Mac 的 reloadIgnoringLocalCacheData）。 */
private val sharedHttpClient: OkHttpClient by lazy { OkHttpClient() }

/** 默认 IO 实现：OkHttp 同步调用挪到 IO 线程，非 2xx 视为响应异常。 */
private suspend fun defaultHttpGet(url: String, headers: Map<String, String>): ByteArray =
    withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .apply { for ((key, value) in headers) header(key, value) }
            .header("User-Agent", "Luma/1.1 (Android; native Kotlin)")
            .build()
        sharedHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw StockApiException(StockApiError.InvalidResponse)
            response.body?.bytes() ?: throw StockApiException(StockApiError.InvalidResponse)
        }
    }
