package app.luma.android.feature.stocks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 三条数据源的最小样例解析测试（纯函数，String 进 → 模型出）。
 * 样例字段位序对齐 Mac 端各 Service 的解析下标。
 */
class StockApiParseTest {

    private val fetchedAt = 1_700_000_000.0

    private fun requireMalformed(block: () -> Unit) {
        try {
            block()
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.MalformedData, e.error)
        }
    }

    // ---- 腾讯 fqkline（qfqday/day 双形态 + qt 字符串）----

    private fun tencentQt(): List<String> = buildList {
        add("v_sh600519")                 // 0
        add("贵州茅台")                    // 1 名称
        add("600519")                     // 2 代码
        add("1690.00")                    // 3 现价
        add("1670.00")                    // 4 昨收
        add("1685.00")                    // 5 今开
        add("30000")                      // 6 成交量
        repeat(23) { add("0") }           // 7..29
        add("20251210150300")             // 30 时间
        add("20.00")                      // 31 涨跌额
        add("1.20")                       // 32 涨跌幅
        add("1700.00")                    // 33 最高
        add("1670.00")                    // 34 最低
        repeat(11) { add("0") }           // 35..45
        add("Kweichow Moutai")            // 46 长名
    }

    private fun jsonArray(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]", separator = ",") { "\"$it\"" }

    private fun tencentQuoteJson(
        qt: String,
        historyKey: String = "qfqday",
        rows: String = """[["2025-12-08","1680.00","1690.00","1700.00","1670.00","30000"],["2025-12-09","1690.00","1700.00","1710.00","1685.00","28000"]]""",
    ): String =
        """{"code":0,"msg":"","data":{"sh600519":{"$historyKey":$rows,"qt":$qt}}}"""

    private val shSymbol = StockSymbol("600519.SS", "sh600519", "上海", "CNY")

    @Test
    fun tencentQuoteParsesQtArrayAndQfqDay() {
        val json = tencentQuoteJson(qt = jsonArray(tencentQt()))
        val snapshot = StockParsers.parseTencentQuote(json, shSymbol, fetchedAt)

        assertEquals("600519.SS", snapshot.symbol)
        assertEquals("贵州茅台", snapshot.name)
        assertEquals(1690.0, snapshot.price, 1e-9)
        assertEquals(1670.0, snapshot.previousClose, 1e-9)
        assertEquals(1685.0, snapshot.open, 1e-9)
        assertEquals(1700.0, snapshot.high, 1e-9)
        assertEquals(1670.0, snapshot.low, 1e-9)
        assertEquals(20.0, snapshot.change, 1e-9)
        assertEquals(1.20, snapshot.changePercent, 1e-9)
        assertEquals(30000.0, snapshot.volume, 1e-9)
        assertEquals("20251210150300", snapshot.quoteTime)
        assertEquals(2, snapshot.points.size)
        assertEquals("2025-12-08", snapshot.points[0].date)
        assertEquals(1690.0, snapshot.points[0].close, 1e-9)
        assertEquals(1700.0, snapshot.points[1].close, 1e-9)
        assertEquals(fetchedAt, snapshot.fetchedAt, 0.0)
    }

    @Test
    fun tencentQuoteFallsBackToDayKeyWhenQfqDayMissing() {
        val json = tencentQuoteJson(qt = jsonArray(tencentQt()), historyKey = "day")
        val snapshot = StockParsers.parseTencentQuote(json, shSymbol, fetchedAt)
        assertEquals(2, snapshot.points.size)
    }

    @Test
    fun tencentQuoteParsesNestedQtObjectForm() {
        val qt = """{"sh600519":${jsonArray(tencentQt())}}"""
        val snapshot = StockParsers.parseTencentQuote(tencentQuoteJson(qt = qt), shSymbol, fetchedAt)
        assertEquals(1690.0, snapshot.price, 1e-9)
        assertEquals("贵州茅台", snapshot.name)
    }

    @Test
    fun tencentQuoteFallsBackToComputedChangeWhenQtFieldsMissing() {
        val qt = tencentQt().toMutableList()
        qt[31] = ""
        qt[32] = ""
        val snapshot = StockParsers.parseTencentQuote(
            tencentQuoteJson(qt = jsonArray(qt)),
            shSymbol,
            fetchedAt,
        )
        assertEquals(20.0, snapshot.change, 1e-9)
        assertEquals(20.0 / 1670.0 * 100, snapshot.changePercent, 1e-9)
    }

    @Test
    fun tencentQuoteProviderErrorWinsOverParse() {
        val json = """{"code":1,"msg":"param error","data":{"sh600519":{"qt":[]}}}"""
        try {
            StockParsers.parseTencentQuote(json, shSymbol, fetchedAt)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            val error = e.error as StockApiError.Provider
            assertEquals("param error", error.text)
        }
    }

    @Test
    fun tencentQuoteSymbolNotFoundWhenPayloadMissing() {
        val json = """{"code":0,"msg":"","data":{}}"""
        try {
            StockParsers.parseTencentQuote(json, shSymbol, fetchedAt)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.SymbolNotFound, e.error)
        }
    }

    @Test
    fun tencentQuoteMalformedWhenQtTooShort() {
        requireMalformed {
            StockParsers.parseTencentQuote(
                """{"code":0,"msg":"","data":{"sh600519":{"qt":["1","2"]}}}""",
                shSymbol,
                fetchedAt,
            )
        }
    }

    // ---- 东方财富 push2delay ----

    private val eastMoneyQuoteJson = """
        {"rc":0,"data":{"f43":169000,"f44":170000,"f45":167000,"f46":168500,"f47":3000000,
        "f58":"贵州茅台","f59":2,"f60":167000,"f86":1765432100,"f116":2126000000000,
        "f117":2600000000000,"f127":"白酒","f152":2,"f162":3200,"f169":2000,"f170":119.76}}
    """.trimIndent()

    @Test
    fun eastMoneyQuoteAppliesPrecisionDivisor() {
        val snapshot = StockParsers.parseEastMoneyQuote(eastMoneyQuoteJson, shSymbol, fetchedAt)
        assertEquals("600519.SS", snapshot.symbol)
        assertEquals("贵州茅台", snapshot.name)
        assertEquals(1690.0, snapshot.price, 1e-9)
        assertEquals(1700.0, snapshot.high, 1e-9)
        assertEquals(1670.0, snapshot.low, 1e-9)
        assertEquals(1685.0, snapshot.open, 1e-9)
        assertEquals(1670.0, snapshot.previousClose, 1e-9)
        assertEquals(20.0, snapshot.change, 1e-9)
        assertEquals(1.1976, snapshot.changePercent, 1e-9)
        assertEquals(3000000.0, snapshot.volume, 1e-9)
        assertTrue(snapshot.quoteTime.isNotEmpty())
        assertEquals(2.126e12, snapshot.totalMarketValue!!, 1e-6)
        assertEquals(2.6e12, snapshot.circulatingMarketValue!!, 1e-6)
        assertEquals(32.0, snapshot.priceEarningsRatio!!, 1e-9)
        assertEquals("白酒", snapshot.industry)
        assertEquals(fetchedAt, snapshot.fetchedAt, 0.0)
    }

    @Test
    fun eastMoneyQuoteTreatsPlaceholderIndustryAsNull() {
        val json = eastMoneyQuoteJson.replace("\"白酒\"", "\"-\"")
        val snapshot = StockParsers.parseEastMoneyQuote(json, shSymbol, fetchedAt)
        assertNull(snapshot.industry)
    }

    @Test
    fun eastMoneyQuoteSymbolNotFoundOnBadRcOrMissingData() {
        for (json in listOf("""{"rc":1,"data":{"f43":1}}""", """{"rc":0}""")) {
            try {
                StockParsers.parseEastMoneyQuote(json, shSymbol, fetchedAt)
                fail("expect StockApiException")
            } catch (e: StockApiException) {
                assertEquals(StockApiError.SymbolNotFound, e.error)
            }
        }
    }

    @Test
    fun eastMoneyQuoteOrNullReturnsNullForMissingDataButThrowsOnBadRc() {
        assertNull(StockParsers.parseEastMoneyQuoteOrNull("""{"rc":0}""", shSymbol, fetchedAt))
        try {
            StockParsers.parseEastMoneyQuoteOrNull("""{"rc":2}""", shSymbol, fetchedAt)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.InvalidResponse, e.error)
        }
    }

    @Test
    fun eastMoneyFundamentalsDividesPeByPrecision() {
        val json = """{"rc":0,"data":{"f116":100,"f117":50,"f127":"Software","f152":3,"f162":1234}}"""
        val fundamentals = StockParsers.parseEastMoneyFundamentals(json)
        assertEquals(100.0, fundamentals.totalMarketValue!!, 1e-9)
        assertEquals(50.0, fundamentals.circulatingMarketValue!!, 1e-9)
        assertEquals(1.234, fundamentals.priceEarningsRatio!!, 1e-9)
        assertEquals("Software", fundamentals.industry)
    }

    @Test
    fun eastMoneyHistoryKLinesParseCloseSeries() {
        val json = """
            {"data":{"klines":["2025-12-08,1680.00,1690.00,1700.00,1670.00,30000",
            "2025-12-09,1690.00,1700.00,1710.00,1685.00,28000"]}}
        """.trimIndent()
        val points = StockParsers.parseEastMoneyHistoryKLines(json)
        assertEquals(2, points.size)
        assertEquals("2025-12-08", points[0].date)
        assertEquals(1690.0, points[0].close, 1e-9)
        assertEquals(1700.0, points[1].close, 1e-9)
    }

    // ---- 东方财富搜索（AStock/HK/UsStock 分类）----

    @Test
    fun eastMoneySearchClassifiesAndDeduplicates() {
        val json = """
            {"QuotationCodeTable":{"Data":[
            {"Code":"600519","Name":"贵州茅台","Classify":"AStock","QuoteID":"1.600519","SecurityTypeName":"沪A"},
            {"Code":"002594","Name":"比亚迪","Classify":"AStock","QuoteID":"0.002594"},
            {"Code":"00700","Name":"腾讯控股","Classify":"HK","QuoteID":"116.00700"},
            {"Code":"AAPL","Name":"苹果","Classify":"UsStock","QuoteID":"105.AAPL","SecurityTypeName":"美股"},
            {"Code":"600519","Name":"贵州茅台","Classify":"AStock","QuoteID":"1.600519","SecurityTypeName":"沪A"},
            {"Code":"510300","Name":"沪深300ETF","Classify":"Fund","QuoteID":"1.510300"},
            {"Code":"!!!!","Name":"坏代码","Classify":"AStock","QuoteID":"0.!!!!"}
            ]}}
        """.trimIndent()
        val results = StockParsers.parseEastMoneySearch(json)
        assertEquals(
            listOf(
                StockSearchResult("600519.SS", "贵州茅台", "沪A"),
                StockSearchResult("002594.SZ", "比亚迪", "深A"),
                StockSearchResult("00700.HK", "腾讯控股", "港股"),
                StockSearchResult("AAPL", "苹果", "美股"),
            ),
            results,
        )
    }

    @Test
    fun eastMoneySearchToleratesNullData() {
        assertEquals(emptyList<StockSearchResult>(), StockParsers.parseEastMoneySearch("""{"QuotationCodeTable":{"Data":null}}"""))
    }

    // ---- 东方财富 secid 推导 ----

    @Test
    fun eastMoneySecurityIdsPerMarket() {
        assertEquals(listOf("1.600519"), StockParsers.eastMoneySecurityIds(shSymbol))
        assertEquals(listOf("0.002594"), StockParsers.eastMoneySecurityIds(StockSymbol("002594.SZ", "sz002594", "深圳", "CNY")))
        assertEquals(listOf("116.00700"), StockParsers.eastMoneySecurityIds(StockSymbol("00700.HK", "hk00700", "香港", "HKD")))
        assertEquals(
            listOf("105.AAPL", "106.AAPL", "107.AAPL"),
            StockParsers.eastMoneySecurityIds(StockSymbol("AAPL", "usAAPL", "美国", "USD")),
        )
    }

    // ---- K 线：腾讯 minute/day 查询 ----

    @Test
    fun tencentMinuteChartParsesIntradayRows() {
        val json = """
            {"code":0,"data":{"sh600519":{"data":{"date":"20251210",
            "data":["0915 1690.00","0930 1691.50","1500 1700.00"]}}}}
        """.trimIndent()
        val points = StockParsers.parseTencentMinuteChart(json, "sh600519", fiveDays = false)
        assertEquals(3, points.size)
        assertEquals("20251210 0915", points[0].date)
        assertEquals(1690.0, points[0].close, 1e-9)
        assertEquals(1700.0, points[2].close, 1e-9)
    }

    @Test
    fun tencentMinuteChartSortsFiveDayRowsByDate() {
        val json = """
            {"code":0,"data":{"sh600519":{"data":[
            {"date":"20251209","data":["0930 1688.00","1500 1690.00"]},
            {"date":"20251210","data":["0930 1691.00","1500 1700.00"]}
            ]}}}
        """.trimIndent()
        val points = StockParsers.parseTencentMinuteChart(json, "sh600519", fiveDays = true)
        assertEquals(4, points.size)
        assertTrue(points[0].date < points[2].date)
        assertEquals("20251209 0930", points[0].date)
        assertEquals("20251210 1500", points[3].date)
    }

    @Test
    fun tencentMinuteChartRequiresMoreThanOnePoint() {
        val json = """{"code":0,"data":{"sh600519":{"data":{"date":"20251210","data":["0930 1690.00"]}}}}"""
        requireMalformed { StockParsers.parseTencentMinuteChart(json, "sh600519", fiveDays = false) }
    }

    // ---- K 线：腾讯 fqkline 周/月 ----

    @Test
    fun tencentKLineChartParsesWeeklyRows() {
        val json = """
            {"code":0,"data":{"sh600519":{"qfqweek":[
            ["2025-11-28","1680.00","1690.00","1700.00","1670.00","30000"],
            ["2025-12-05","1690.00","1700.00","1710.00","1685.00","28000"]
            ]}}}
        """.trimIndent()
        val points = StockParsers.parseTencentKLineChart(json, "sh600519", StockChartPeriod.WEEKLY)
        assertEquals(2, points.size)
        assertEquals(1690.0, points[0].close, 1e-9)
        assertEquals(1680.0, points[0].open!!, 1e-9)
        assertEquals(1700.0, points[0].high!!, 1e-9)
        assertEquals(1670.0, points[0].low!!, 1e-9)
        assertEquals(30000.0, points[0].volume!!, 1e-9)
        assertTrue(points[0].hasOHLC)
    }

    @Test
    fun tencentKLineChartMonthlyUsesQfqMonthKey() {
        val json = """
            {"code":0,"data":{"sh600519":{"qfqmonth":[
            ["2025-11-28","1600.00","1680.00","1690.00","1590.00","90000"],
            ["2025-12-31","1680.00","1700.00","1710.00","1670.00","80000"]
            ]}}}
        """.trimIndent()
        val points = StockParsers.parseTencentKLineChart(json, "sh600519", StockChartPeriod.MONTHLY)
        assertEquals(2, points.size)
    }

    // ---- K 线：东方财富 trends2 / kline ----

    @Test
    fun eastMoneyTrendsParseCloses() {
        val json = """
            {"data":{"trends":["2025-12-10 09:15,1690.00,1691.00,1692.00",
            "2025-12-10 09:16,1691.00,1692.00,1693.00"]}}
        """.trimIndent()
        val points = StockParsers.parseEastMoneyTrends(json)
        assertEquals(2, points.size)
        assertEquals("2025-12-10 09:15", points[0].date)
        assertEquals(1691.0, points[0].close, 1e-9)
    }

    @Test
    fun eastMoneyKLinesParseOHLCVolume() {
        val json = """
            {"data":{"klines":["2025-12-08,1680.00,1690.00,1700.00,1670.00,30000,other",
            "2025-12-09,1690.00,1700.00,1710.00,1685.00,28000,other"]}}
        """.trimIndent()
        val points = StockParsers.parseEastMoneyKLines(json)
        assertEquals(2, points.size)
        assertEquals(1690.0, points[0].close, 1e-9)
        assertEquals(1680.0, points[0].open!!, 1e-9)
        assertEquals(1700.0, points[0].high!!, 1e-9)
        assertEquals(1670.0, points[0].low!!, 1e-9)
        assertEquals(30000.0, points[0].volume!!, 1e-9)
    }

    @Test
    fun eastMoneyKLinesRequireMoreThanOnePoint() {
        val json = """{"data":{"klines":["2025-12-08,1680.00,1690.00,1700.00,1670.00,30000"]}}"""
        requireMalformed { StockParsers.parseEastMoneyKLines(json) }
    }

    // ---- K 线：新浪 + 周/月聚合 ----

    @Test
    fun sinaKLinesParseStringNumbers() {
        val json = """
            {"result":{"status":{"code":0},"data":[
            {"day":"2025-12-08","open":"1680.000","high":"1700.000","low":"1670.000","close":"1690.000","volume":"30000"},
            {"day":"2025-12-09","open":"1690.000","high":"1710.000","low":"1685.000","close":"1700.000","volume":"28000"}
            ]}}
        """.trimIndent()
        val points = StockParsers.parseSinaKLines(json)
        assertEquals(2, points.size)
        assertEquals(1690.0, points[0].close, 1e-9)
        assertEquals(30000.0, points[0].volume!!, 1e-9)
    }

    @Test
    fun sinaKLinesFailOnNonZeroStatus() {
        val json = """{"result":{"status":{"code":1},"data":[]}}"""
        try {
            StockParsers.parseSinaKLines(json)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.InvalidResponse, e.error)
        }
    }

    @Test
    fun sinaWeeklyAggregationMergesSameIsoWeek() {
        // 2025-12-04（周四）与 2025-12-05（周五）同属一个 ISO 周；2025-12-08 属下一周。
        val points = listOf(
            StockPoint("2025-12-04", close = 100.0, open = 90.0, high = 105.0, low = 88.0, volume = 10.0),
            StockPoint("2025-12-05", close = 110.0, open = 101.0, high = 112.0, low = 99.0, volume = 20.0),
            StockPoint("2025-12-08", close = 115.0, open = 111.0, high = 116.0, low = 110.0, volume = 5.0),
        )
        val weekly = StockParsers.aggregateSinaKLines(points, StockChartPeriod.WEEKLY)
        assertEquals(2, weekly.size)
        val first = weekly[0]
        assertEquals("2025-12-05", first.date)
        assertEquals(90.0, first.open!!, 1e-9)          // 首日开
        assertEquals(110.0, first.close, 1e-9)         // 末日收
        assertEquals(112.0, first.high!!, 1e-9)        // 区间高
        assertEquals(88.0, first.low!!, 1e-9)          // 区间低
        assertEquals(30.0, first.volume!!, 1e-9)       // 量合计
    }

    @Test
    fun sinaMonthlyAggregationMergesSameMonth() {
        val points = listOf(
            StockPoint("2025-11-28", close = 100.0, open = 95.0, high = 102.0, low = 94.0, volume = 10.0),
            StockPoint("2025-12-01", close = 108.0, open = 100.0, high = 110.0, low = 99.0, volume = 8.0),
            StockPoint("2025-12-31", close = 120.0, open = 109.0, high = 121.0, low = 107.0, volume = 12.0),
        )
        val monthly = StockParsers.aggregateSinaKLines(points, StockChartPeriod.MONTHLY)
        assertEquals(2, monthly.size)
        assertEquals("2025-12-31", monthly[1].date)
        assertEquals(100.0, monthly[1].open!!, 1e-9)
        assertEquals(120.0, monthly[1].close, 1e-9)
        assertEquals(121.0, monthly[1].high!!, 1e-9)
        assertEquals(99.0, monthly[1].low!!, 1e-9)
        assertEquals(20.0, monthly[1].volume!!, 1e-9)
    }

    @Test
    fun dailyPeriodSkipsAggregation() {
        val points = listOf(StockPoint("2025-12-04", close = 1.0), StockPoint("2025-12-05", close = 2.0))
        assertEquals(points, StockParsers.aggregateSinaKLines(points, StockChartPeriod.DAILY))
    }

    // ---- 新浪请求码 ----

    @Test
    fun sinaRequestCodePerMarket() {
        assertEquals("sh600519", StockParsers.sinaRequestCode(shSymbol))
        assertEquals("rt_hk00700", StockParsers.sinaRequestCode(StockSymbol("00700.HK", "hk00700", "香港", "HKD")))
        assertEquals("gb_aapl", StockParsers.sinaRequestCode(StockSymbol("AAPL", "usAAPL", "美国", "USD")))
    }
}
