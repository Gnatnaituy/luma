package app.luma.android.feature.stocks

import app.luma.android.core.l10n.L10n
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 代码解析器全分支（对齐 Mac 端 StockSymbolParserTest 的用例集）：
 * 6 位数字前缀规则、SS/SH/SZ/HK 后缀（HK 补零）、US 正则与错误文案。
 */
class StockSymbolParserTest {

    // ---- 6 位纯数字：前缀 5/6/9 → 沪，否则深 ----

    @Test
    fun sixDigitShanghaiPrefixes() {
        for (code in listOf("600519", "510300", "900901")) {
            val symbol = StockSymbolParser.parse(code)
            assertEquals("$code.SS", symbol.canonical)
            assertEquals("sh$code", symbol.providerCode)
            assertEquals("上海", symbol.marketName)
            assertEquals("CNY", symbol.currency)
        }
    }

    @Test
    fun sixDigitShenzhenFallback() {
        for (code in listOf("000001", "002594", "300750")) {
            val symbol = StockSymbolParser.parse(code)
            assertEquals("$code.SZ", symbol.canonical)
            assertEquals("sz$code", symbol.providerCode)
            assertEquals("深圳", symbol.marketName)
            assertEquals("CNY", symbol.currency)
        }
    }

    @Test
    fun trimsAndUppercasesInput() {
        val symbol = StockSymbolParser.parse("  600519 ")
        assertEquals("600519.SS", symbol.canonical)
    }

    // ---- 带后缀 ----

    @Test
    fun ssSuffixNormalizesShToSs() {
        for (input in listOf("600115.SS", "600115.SH")) {
            val symbol = StockSymbolParser.parse(input)
            assertEquals("600115.SS", symbol.canonical)
            assertEquals("sh600115", symbol.providerCode)
            assertEquals("上海", symbol.marketName)
            assertEquals("CNY", symbol.currency)
        }
    }

    @Test
    fun szSuffix() {
        val symbol = StockSymbolParser.parse("002594.SZ")
        assertEquals("002594.SZ", symbol.canonical)
        assertEquals("sz002594", symbol.providerCode)
        assertEquals("深圳", symbol.marketName)
        assertEquals("CNY", symbol.currency)
    }

    @Test
    fun hkSuffixPadsShortCodesToFiveDigits() {
        val symbol = StockSymbolParser.parse("0700.HK")
        assertEquals("00700.HK", symbol.canonical)
        assertEquals("hk00700", symbol.providerCode)
        assertEquals("香港", symbol.marketName)
        assertEquals("HKD", symbol.currency)
    }

    @Test
    fun hkSingleDigitPadsTo00007() {
        val symbol = StockSymbolParser.parse("7.HK")
        assertEquals("00007.HK", symbol.canonical)
        assertEquals("hk00007", symbol.providerCode)
        assertEquals("香港", symbol.marketName)
        assertEquals("HKD", symbol.currency)
    }

    @Test
    fun hkFiveDigitStaysUnchanged() {
        val symbol = StockSymbolParser.parse("00700.hk")
        assertEquals("00700.HK", symbol.canonical)
        assertEquals("hk00700", symbol.providerCode)
    }

    // ---- US ----

    @Test
    fun usLetterSymbol() {
        val symbol = StockSymbolParser.parse("aapl")
        assertEquals("AAPL", symbol.canonical)
        assertEquals("usAAPL", symbol.providerCode)
        assertEquals("美国", symbol.marketName)
        assertEquals("USD", symbol.currency)
    }

    @Test
    fun usDotSymbolKeepsSuffixInProviderCode() {
        val symbol = StockSymbolParser.parse("BRK.B")
        assertEquals("BRK.B", symbol.canonical)
        assertEquals("usBRK.B", symbol.providerCode)
        assertEquals("美国", symbol.marketName)
        assertEquals("USD", symbol.currency)
    }

    @Test
    fun usSuffixIsStripped() {
        val symbol = StockSymbolParser.parse("AAPL.US")
        assertEquals("AAPL", symbol.canonical)
        assertEquals("usAAPL", symbol.providerCode)
    }

    @Test
    fun usAcceptsUpToTwelveCharacters() {
        assertEquals("ABCDEFGHIJKL", StockSymbolParser.parse("ABCDEFGHIJKL").canonical)
        assertNull(StockSymbolParser.parseOrNull("ABCDEFGHIJKLM"))
    }

    @Test
    fun parseOrNullReturnsNullOnBadInput() {
        assertNull(StockSymbolParser.parseOrNull("600115.SS.X"))
        assertNotNull(StockSymbolParser.parseOrNull("600519"))
    }

    // ---- 错误分支与文案（与 Mac 端逐字一致）----

    @Test
    fun emptyInputThrowsEmptyWithExactMessage() {
        try {
            StockSymbolParser.parse("   ")
            fail("expect StockSymbolException")
        } catch (e: StockSymbolException) {
            assertEquals(StockSymbolError.Empty, e.error)
            assertEquals(L10n.t(zh = "请输入股票代码", en = "Enter a stock symbol"), e.message)
        }
    }

    @Test
    fun unknownInputThrowsUnsupportedWithUppercasedEcho() {
        try {
            StockSymbolParser.parse("abc!!")
            fail("expect StockSymbolException")
        } catch (e: StockSymbolException) {
            val error = e.error as StockSymbolError.Unsupported
            assertEquals("ABC!!", error.value)
            assertEquals(
                L10n.t(
                    zh = "无法识别“ABC!!”，示例：AAPL、600115.SS、002594.SZ、0700.HK",
                    en = "Cannot recognize “ABC!!”. Examples: AAPL, 600115.SS, 002594.SZ, 0700.HK",
                ),
                e.message,
            )
            assertTrue(e.message!!.contains("ABC!!"))
        }
    }

    @Test
    fun badSuffixesAndLengthsAreUnsupported() {
        for (input in listOf(
            "60011.SS",      // 5 位数字 + SS
            "1234567.HK",    // 7 位数字 + HK
            "600115.XX",     // 未知后缀
            "600115.US",     // 数字主干的未知后缀（Mac 同样报错）
            "600115.",       // 尾部孤立点号（Kotlin split 保留空段，须走兜底）
            ".HK",           // 前导孤立点号
            "12345",         // 5 位数字无后缀
            "-AAPL",         // 首字符非字母
            "A B",           // 含空格
            "ABCDEFGHIJKLM", // 13 位超长 US
        )) {
            try {
                StockSymbolParser.parse(input)
                fail("expect failure for $input")
            } catch (e: StockSymbolException) {
                assertTrue("input=$input", e.error is StockSymbolError.Unsupported)
            }
        }
    }
}
