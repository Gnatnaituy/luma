package app.luma.android.feature.stocks

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 行情链路测试（注入假 IO 层，不触网）：
 * 自动模式候选序与失败顺延、东方财富 secid 顺延、图表回退腾讯、搜索与基本面端点。
 */
class StockApiChainTest {

    private val shSymbol = StockSymbol("600519.SS", "sh600519", "上海", "CNY")
    private val usSymbol = StockSymbol("AAPL", "usAAPL", "美国", "USD")
    private val fetchedAt = 1_700_000_000.0

    // ---- 样例响应 ----

    private val sinaAShareText: String by lazy {
        val fields = List(32) { "0.00" }.toMutableList()
        fields[0] = "贵州茅台"
        fields[1] = "1685.00"
        fields[2] = "1670.00"
        fields[3] = "1690.00"
        fields[4] = "1700.00"
        fields[5] = "1670.00"
        fields[8] = "30000"
        fields[30] = "2025-12-10"
        fields[31] = "15:03:00"
        "var hq_str_sh600519=\"${fields.joinToString(",")}\";"
    }

    /** 真实新浪响应为 GBK 编码；链路测试统一用 GBK 字节喂给假 IO 层。 */
    private val sinaAShareGbkBytes: ByteArray by lazy { sinaAShareText.toByteArray(charset("GBK")) }

    private val eastMoneyQuoteJson = """
        {"rc":0,"data":{"f43":169000,"f44":170000,"f45":167000,"f46":168500,"f47":3000000,
        "f58":"贵州茅台","f59":2,"f60":167000,"f169":2000,"f170":119.76}}
    """.trimIndent()

    private fun tencentQuoteBody(): String {
        val qt = List(47) { "0" }.toMutableList()
        qt[1] = "贵州茅台"
        qt[3] = "1690.00"
        qt[4] = "1670.00"
        qt[5] = "1685.00"
        qt[6] = "30000"
        qt[30] = "20251210150300"
        qt[31] = "20.00"
        qt[32] = "1.20"
        qt[33] = "1700.00"
        qt[34] = "1670.00"
        qt[46] = "Kweichow Moutai"
        val qtJson = qt.joinToString(prefix = "[", postfix = "]", separator = ",") { "\"$it\"" }
        val history = """[["2025-12-08","1680.00","1690.00","1700.00","1670.00","30000"]]"""
        return """{"code":0,"msg":"","data":{"sh600519":{"qfqday":$history,"qt":$qtJson}}}"""
    }

    private fun tencentKLineBody(providerCode: String, key: String = "qfqday"): String =
        """{"code":0,"data":{"$providerCode":{"$key":[
        ["2025-12-08","1680.00","1690.00","1700.00","1670.00","30000"],
        ["2025-12-09","1690.00","1700.00","1710.00","1685.00","28000"]
        ]}}}"""

    private val tencentMinuteBody = """
        {"code":0,"data":{"sh600519":{"data":{"date":"20251210",
        "data":["0915 1690.00","0930 1691.50","1500 1700.00"]}}}}
    """.trimIndent()

    private val sinaKLineBody = """
        {"result":{"status":{"code":0},"data":[
        {"day":"2025-12-08","open":"1680.000","high":"1700.000","low":"1670.000","close":"1690.000","volume":"30000"},
        {"day":"2025-12-09","open":"1690.000","high":"1710.000","low":"1685.000","close":"1700.000","volume":"28000"}
        ]}}
    """.trimIndent()

    private val searchBody = """
        {"QuotationCodeTable":{"Data":[
        {"Code":"600519","Name":"贵州茅台","Classify":"AStock","QuoteID":"1.600519","SecurityTypeName":"沪A"}
        ]}}
    """.trimIndent()

    // ---- 行情自动模式 ----

    @Test
    fun automaticQuoteTriesTencentThenEastMoneyThenSina() = runBlocking {
        val calls = mutableListOf<String>()
        val api = StockApi(
            httpGet = { url, _ ->
                calls += url
                when {
                    url.startsWith("https://web.ifzq.gtimg.cn") ->
                        throw StockApiException(StockApiError.InvalidResponse)
                    url.startsWith("https://push2delay.eastmoney.com") -> """{"rc":0}""".toByteArray()
                    url.startsWith("https://hq.sinajs.cn") -> sinaAShareGbkBytes
                    else -> throw AssertionError("unexpected url: $url")
                }
            },
        )

        val snapshot = api.fetchQuote(shSymbol, StockDataSource.AUTOMATIC, fetchedAt)

        assertEquals("贵州茅台", snapshot.name)
        assertEquals(1690.0, snapshot.price, 1e-9)
        assertEquals(20.0, snapshot.change, 1e-9)
        assertEquals(3, calls.size)
        assertTrue(calls[0].contains("fqkline/get"))
        assertTrue(calls[1].contains("api/qt/stock/get"))
        assertTrue(calls[2].contains("hq.sinajs.cn"))
        assertTrue(calls[2].contains("list=sh600519"))
    }

    @Test
    fun automaticQuoteThrowsLastErrorWhenAllSourcesFail(): Unit = runBlocking {
        val api = StockApi(
            httpGet = { _, _ -> throw StockApiException(StockApiError.InvalidResponse) },
        )
        try {
            api.fetchQuote(shSymbol, StockDataSource.AUTOMATIC, fetchedAt)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.InvalidResponse, e.error)
        }
    }

    @Test
    fun tencentQuoteFlowParsesFetchedBody() = runBlocking {
        val api = StockApi(
            httpGet = { url, _ ->
                assertTrue(url.startsWith("https://web.ifzq.gtimg.cn/appstock/app/fqkline/get"))
                assertTrue(url.contains("param=sh600519%2Cday%2C%2C%2C30%2Cqfq"))
                tencentQuoteBody().toByteArray(Charsets.UTF_8)
            },
        )
        val snapshot = api.fetchQuote(shSymbol, StockDataSource.TENCENT, fetchedAt)
        assertEquals(1690.0, snapshot.price, 1e-9)
        assertEquals(1, snapshot.points.size)
    }

    @Test
    fun eastMoneyQuoteWalksUsSecidCandidates(): Unit = runBlocking {
        val secids = mutableListOf<String>()
        val api = StockApi(
            httpGet = { url, _ ->
                if (url.contains("secid=")) secids += url.substringAfter("secid=").substringBefore("&")
                """{"rc":0}""".toByteArray()
            },
        )
        try {
            api.fetchQuote(usSymbol, StockDataSource.EAST_MONEY, fetchedAt)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.SymbolNotFound, e.error)
            assertEquals(listOf("105.AAPL", "106.AAPL", "107.AAPL"), secids)
        }
    }

    @Test
    fun eastMoneyQuoteAttachesHistoryBestEffort() = runBlocking {
        val api = StockApi(
            httpGet = { url, _ ->
                when {
                    url.contains("kline/get") ->
                        """{"data":{"klines":["2025-12-08,1680.00,1690.00,1700.00,1670.00,30000"]}}"""
                            .toByteArray(Charsets.UTF_8)
                    url.contains("api/qt/stock/get") -> eastMoneyQuoteJson.toByteArray(Charsets.UTF_8)
                    else -> throw AssertionError("unexpected url: $url")
                }
            },
        )
        val snapshot = api.fetchQuote(shSymbol, StockDataSource.EAST_MONEY, fetchedAt)
        assertEquals(1690.0, snapshot.price, 1e-9)
        assertEquals(1, snapshot.points.size)
        assertEquals(1690.0, snapshot.points[0].close, 1e-9)
    }

    @Test
    fun eastMoneyHistoryFailureDegradesToEmptyPoints() = runBlocking {
        val api = StockApi(
            httpGet = { url, _ ->
                when {
                    url.contains("kline/get") -> throw StockApiException(StockApiError.InvalidResponse)
                    url.contains("api/qt/stock/get") -> eastMoneyQuoteJson.toByteArray(Charsets.UTF_8)
                    else -> throw AssertionError("unexpected url: $url")
                }
            },
        )
        val snapshot = api.fetchQuote(shSymbol, StockDataSource.EAST_MONEY, fetchedAt)
        assertEquals(1690.0, snapshot.price, 1e-9)
        assertTrue(snapshot.points.isEmpty())
    }

    @Test
    fun fundamentalsParsesDedicatedEndpoint() = runBlocking {
        val api = StockApi(
            httpGet = { url, _ ->
                assertTrue(url.contains("api/qt/stock/get"))
                assertTrue(
                    url.contains("fields=f116%2Cf117%2Cf127%2Cf152%2Cf162") ||
                        url.contains("fields=f116,f117,f127,f152,f162"),
                )
                """{"rc":0,"data":{"f116":100,"f117":50,"f127":"Software","f152":3,"f162":1234}}"""
                    .toByteArray(Charsets.UTF_8)
            },
        )
        val fundamentals = api.fetchFundamentals(shSymbol)
        assertEquals(100.0, fundamentals.totalMarketValue!!, 1e-9)
        assertEquals(1.234, fundamentals.priceEarningsRatio!!, 1e-9)
    }

    // ---- K 线链路 ----

    @Test
    fun chartSinaFallsBackToTencentKLine() = runBlocking {
        val calls = mutableListOf<String>()
        val api = StockApi(
            httpGet = { url, _ ->
                calls += url
                tencentKLineBody("usAAPL").toByteArray(Charsets.UTF_8)
            },
        )
        // 美股标的走 SINA 源：新浪图表守卫直接抛 symbolNotFound → 回退腾讯 kline。
        val points = api.fetchChartPoints(usSymbol, StockChartPeriod.DAILY, StockDataSource.SINA)
        assertEquals(2, points.size)
        assertEquals(1, calls.size)
        assertTrue(calls[0].contains("fqkline/get"))
        assertTrue(calls[0].contains("param=usAAPL%2Cday%2C%2C%2C60%2Cqfq"))
    }

    @Test
    fun chartTencentErrorsPropagateWithoutFallback(): Unit = runBlocking {
        val api = StockApi(
            httpGet = { _, _ -> throw StockApiException(StockApiError.InvalidResponse) },
        )
        try {
            api.fetchChartPoints(shSymbol, StockChartPeriod.DAILY, StockDataSource.TENCENT)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.InvalidResponse, e.error)
        }
    }

    @Test
    fun chartAutomaticPrefersTencent() = runBlocking {
        val calls = mutableListOf<String>()
        val api = StockApi(
            httpGet = { url, _ ->
                calls += url
                tencentKLineBody("sh600519", key = "qfqweek").toByteArray(Charsets.UTF_8)
            },
        )
        val points = api.fetchChartPoints(shSymbol, StockChartPeriod.WEEKLY, StockDataSource.AUTOMATIC)
        assertEquals(2, points.size)
        assertEquals(1, calls.size)
        assertTrue(calls[0].contains("param=sh600519%2Cweek%2C%2C%2C60%2Cqfq"))
    }

    @Test
    fun chartSinaAshareDailyParsesKLineData() = runBlocking {
        val api = StockApi(
            httpGet = { url, _ ->
                assertTrue(url.contains("getKLineData"))
                assertTrue(url.contains("scale=240"))
                assertTrue(url.contains("datalen=360"))
                assertTrue(url.contains("symbol=sh600519"))
                sinaKLineBody.toByteArray(Charsets.UTF_8)
            },
        )
        val points = api.fetchChartPoints(shSymbol, StockChartPeriod.DAILY, StockDataSource.SINA)
        assertEquals(2, points.size)
        assertEquals(1690.0, points[0].close, 1e-9)
    }

    @Test
    fun chartEastMoneyTrendsUseNdaysAndParse() = runBlocking {
        val api = StockApi(
            httpGet = { url, _ ->
                assertTrue(url.contains("trends2/get"))
                assertTrue(url.contains("ndays=5"))
                """
                    {"data":{"trends":["2025-12-10 09:15,1690.00,1691.00,1692.00",
                    "2025-12-10 09:16,1691.00,1692.00,1693.00"]}}
                """.trimIndent().toByteArray(Charsets.UTF_8)
            },
        )
        val points = api.fetchChartPoints(shSymbol, StockChartPeriod.FIVE_DAY, StockDataSource.EAST_MONEY)
        assertEquals(2, points.size)
    }

    @Test
    fun chartSinglePointResultFallsBackToTencent() = runBlocking {
        // eastmoney 源返回仅 1 个点 → malformed → 回退腾讯分时。
        val calls = mutableListOf<String>()
        val api = StockApi(
            httpGet = { url, _ ->
                calls += url
                if (url.contains("trends2/get")) {
                    """{"data":{"trends":["2025-12-10 09:15,1690.00,1691.00,1692.00"]}}"""
                        .toByteArray(Charsets.UTF_8)
                } else {
                    tencentMinuteBody.toByteArray(Charsets.UTF_8)
                }
            },
        )
        val points = api.fetchChartPoints(shSymbol, StockChartPeriod.INTRADAY, StockDataSource.EAST_MONEY)
        assertEquals(3, points.size)
        assertEquals(2, calls.size)
        assertTrue(calls[0].contains("trends2/get"))
        assertTrue(calls[1].contains("minute/query"))
    }

    // ---- 搜索 ----

    @Test
    fun searchHitsSuggestEndpointAndParses() = runBlocking {
        val api = StockApi(
            httpGet = { url, _ ->
                assertTrue(url.contains("searchapi.eastmoney.com/api/suggest/get"))
                assertTrue(url.contains("type=14"))
                assertTrue(url.contains("count=8"))
                searchBody.toByteArray(Charsets.UTF_8)
            },
        )
        val results = api.search("茅台")
        assertEquals(listOf(StockSearchResult("600519.SS", "贵州茅台", "沪A")), results)
    }

    @Test
    fun searchEmptyQueryReturnsNoNetworkCall(): Unit = runBlocking {
        var calls = 0
        val api = StockApi(httpGet = { _, _ -> calls++; ByteArray(0) })
        assertEquals(emptyList<StockSearchResult>(), api.search("   "))
        assertEquals(0, calls)
    }
}
