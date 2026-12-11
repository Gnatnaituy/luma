package app.luma.android.feature.stocks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 新浪 hq.sinajs.cn 文本行情解析（A 股/港股/美股三种字段位序）。
 */
class SinaQuoteParseTest {

    private val fetchedAt = 1_700_000_000.0

    private val shSymbol = StockSymbol("600519.SS", "sh600519", "上海", "CNY")
    private val hkSymbol = StockSymbol("00700.HK", "hk00700", "香港", "HKD")
    private val usSymbol = StockSymbol("AAPL", "usAAPL", "美国", "USD")

    /** A 股：名称,今开,昨收,现价,最高,最低,…,成交量(8),…,日期(30),时间(31)。 */
    private fun sinaAShareText(name: String = "贵州茅台"): String {
        val fields = List(32) { "0.00" }.toMutableList()
        fields[0] = name
        fields[1] = "1685.00"
        fields[2] = "1670.00"
        fields[3] = "1690.00"
        fields[4] = "1700.00"
        fields[5] = "1670.00"
        fields[8] = "30000"
        fields[30] = "2025-12-10"
        fields[31] = "15:03:00"
        return "var hq_str_sh600519=\"${fields.joinToString(",")}\";"
    }

    /** 港股：英文名,中文名,今开,昨收,最高,最低,现价,…,成交量(11),…,日期(17),时间(18)。 */
    private val sinaHkText: String by lazy {
        val fields = List(19) { "0.00" }.toMutableList()
        fields[0] = "TENCENT"
        fields[1] = "腾讯控股"
        fields[2] = "410.00"
        fields[3] = "405.00"
        fields[4] = "412.00"
        fields[5] = "408.00"
        fields[6] = "411.00"
        fields[11] = "12000000"
        fields[17] = "2025/12/10"
        fields[18] = "16:08"
        "var hq_str_rt_hk00700=\"${fields.joinToString(",")}\";"
    }

    /** 美股：名称,现价,涨跌,时间,今开,最高,最低,…,成交量(10),…,昨收(26)。 */
    private val sinaUsText: String by lazy {
        val fields = List(27) { "0.00" }.toMutableList()
        fields[0] = "Apple Inc."
        fields[1] = "230.02"
        fields[3] = "2025-12-10 05:00"
        fields[5] = "228.00"
        fields[6] = "231.00"
        fields[7] = "227.50"
        fields[10] = "50000000"
        fields[26] = "229.00"
        "var hq_str_gb_aapl=\"${fields.joinToString(",")}\";"
    }

    @Test
    fun parsesMainlandQuoteFields() {
        val snapshot = StockParsers.parseSinaQuote(sinaAShareText(), shSymbol, fetchedAt)
        assertEquals("600519.SS", snapshot.symbol)
        assertEquals("sh600519", snapshot.providerCode)
        assertEquals("贵州茅台", snapshot.name)
        assertEquals(1690.0, snapshot.price, 1e-9)
        assertEquals(1670.0, snapshot.previousClose, 1e-9)
        assertEquals(1685.0, snapshot.open, 1e-9)
        assertEquals(1700.0, snapshot.high, 1e-9)
        assertEquals(1670.0, snapshot.low, 1e-9)
        assertEquals(30000.0, snapshot.volume, 1e-9)
        assertEquals(20.0, snapshot.change, 1e-9)
        assertEquals(20.0 / 1670.0 * 100, snapshot.changePercent, 1e-9)
        assertEquals("2025-12-10 15:03:00", snapshot.quoteTime)
        assertEquals(fetchedAt, snapshot.fetchedAt, 0.0)
        assertTrue(snapshot.points.isEmpty())
    }

    @Test
    fun parsesHongKongQuoteFields() {
        val snapshot = StockParsers.parseSinaQuote(sinaHkText, hkSymbol, fetchedAt)
        assertEquals("00700.HK", snapshot.symbol)
        assertEquals("腾讯控股", snapshot.name)
        assertEquals(411.00, snapshot.price, 1e-9)
        assertEquals(405.00, snapshot.previousClose, 1e-9)
        assertEquals(410.00, snapshot.open, 1e-9)
        assertEquals(412.00, snapshot.high, 1e-9)
        assertEquals(408.00, snapshot.low, 1e-9)
        assertEquals(12000000.0, snapshot.volume, 1e-9)
        assertEquals(6.00, snapshot.change, 1e-9)
        assertEquals("2025/12/10 16:08", snapshot.quoteTime)
    }

    @Test
    fun parsesUnitedStatesQuoteFields() {
        val snapshot = StockParsers.parseSinaQuote(sinaUsText, usSymbol, fetchedAt)
        assertEquals("AAPL", snapshot.symbol)
        assertEquals("Apple Inc.", snapshot.name)
        assertEquals(230.02, snapshot.price, 1e-9)
        assertEquals(229.00, snapshot.previousClose, 1e-9)
        assertEquals(228.00, snapshot.open, 1e-9)
        assertEquals(231.00, snapshot.high, 1e-9)
        assertEquals(227.50, snapshot.low, 1e-9)
        assertEquals(50000000.0, snapshot.volume, 1e-9)
        assertEquals(1.02, snapshot.change, 1e-9)
        assertEquals("2025-12-10 05:00", snapshot.quoteTime)
    }

    @Test
    fun hongKongQuotePrefersChineseNameOverEnglish() {
        val snapshot = StockParsers.parseSinaQuote(sinaHkText, hkSymbol, fetchedAt)
        assertEquals("腾讯控股", snapshot.name)
    }

    @Test
    fun emptyQuotedPayloadMeansSymbolNotFound() {
        val text = "var hq_str_sh600519=\"\";"
        try {
            StockParsers.parseSinaQuote(text, shSymbol, fetchedAt)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.SymbolNotFound, e.error)
        }
    }

    @Test
    fun unquotedPayloadIsMalformed() {
        for (text in listOf("", "garbage", "var x=\"unclosed")) {
            try {
                StockParsers.parseSinaQuote(text, shSymbol, fetchedAt)
                fail("expect StockApiException for text=$text")
            } catch (e: StockApiException) {
                assertEquals(StockApiError.MalformedData, e.error)
            }
        }
    }

    @Test
    fun tooFewFieldsIsMalformed() {
        val text = "var hq_str_sh600519=\"贵州茅台,1,2,3\";"
        try {
            StockParsers.parseSinaQuote(text, shSymbol, fetchedAt)
            fail("expect StockApiException")
        } catch (e: StockApiException) {
            assertEquals(StockApiError.MalformedData, e.error)
        }
    }
}

/**
 * 新浪 GBK 编码响应的解码测试（GBK 字节样例 → 正确中文；无效字节回退 UTF-8）。
 */
class SinaGbkDecodeTest {

    private val shSymbol = StockSymbol("600519.SS", "sh600519", "上海", "CNY")

    private fun gbkAShareText(name: String): String {
        val fields = List(32) { "0.00" }.toMutableList()
        fields[0] = name
        fields[1] = "1685.00"
        fields[2] = "1670.00"
        fields[3] = "1690.00"
        fields[4] = "1700.00"
        fields[5] = "1670.00"
        fields[8] = "30000"
        fields[30] = "2025-12-10"
        fields[31] = "15:03:00"
        return "var hq_str_sh600519=\"${fields.joinToString(",")}\";"
    }

    @Test
    fun decodesGbkEncodedChineseNames() {
        for (name in listOf("贵州茅台", "腾讯控股", "比亚迪", "招商银行")) {
            val text = gbkAShareText(name)
            val bytes = text.toByteArray(charset("GBK"))
            val decoded = StockParsers.decodeSinaBytes(bytes)
            assertEquals(text, decoded)
            val snapshot = StockParsers.parseSinaQuote(decoded, shSymbol, 1.0)
            assertEquals(name, snapshot.name)
        }
    }

    @Test
    fun gbkBytesReallyDifferFromUtf8() {
        val text = gbkAShareText("贵州茅台")
        val gbk = text.toByteArray(charset("GBK"))
        val utf8 = text.toByteArray(Charsets.UTF_8)
        assertTrue(gbk.size != utf8.size)
        assertEquals(text, StockParsers.decodeSinaBytes(gbk))
    }

    @Test
    fun asciiPayloadDecodesAsIs() {
        val bytes = "var hq_str_gb_aapl=\"Apple Inc.,230.02\";".toByteArray(Charsets.US_ASCII)
        assertEquals("var hq_str_gb_aapl=\"Apple Inc.,230.02\";", StockParsers.decodeSinaBytes(bytes))
    }

    @Test
    fun invalidGbkBytesFallBackToUtf8Replacement() {
        // 0xFF 不是合法 GBK 引导字节：GBK 解码出现替换符后应回退 UTF-8 路径（同样产生替换符而非崩溃）。
        val bytes = byteArrayOf(0xFF.toByte())
        val decoded = StockParsers.decodeSinaBytes(bytes)
        assertEquals("\uFFFD", decoded)
    }
}
